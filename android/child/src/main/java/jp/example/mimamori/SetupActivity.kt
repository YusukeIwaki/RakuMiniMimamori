package jp.example.mimamori

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import jp.example.mimamori.push.Wakeup
import jp.example.mimamori.shared.Ui
import jp.example.mimamori.shared.Ui.button
import jp.example.mimamori.shared.Ui.centeredLabel
import jp.example.mimamori.shared.Ui.input
import jp.example.mimamori.shared.Ui.label
import jp.example.mimamori.shared.Ui.spacer
import jp.example.mimamori.shared.Ui.status
import jp.example.mimamori.shared.Ui.title
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ペアリング用 QR を表示する (設計書 6章)。QR には端末ID・一時コード・公開鍵の指紋が入る。
 * エミュレータ検証ではカメラが使えないため、同じコードと指紋を文字でも表示する。
 * すでにペアリング済みなら見守り画面へ直接進む (再起動時は必ず見守りから始める)。
 */
class SetupActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pollJob: Job? = null
    private lateinit var statusViewRef: TextView
    private lateinit var qrImageRef: ImageView
    private lateinit var codeViewRef: TextView
    private lateinit var fpViewRef: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = MimamoriApp.sessionOf(this)
        requestRuntimePermissions()
        if (session.isPaired) {
            session.syncAfterPairingOrBoot()
            startForegroundAndKiosk()
            return
        }
        setContentView(Ui.scrollRoot(this) {
            title("ペアリング")
            label("保護者アプリでこの QR を読み取ってください。")
            val nameInput = input("子どもの名前 (例: たろう)").apply { setText(session.deviceName()) }
            val statusView: TextView = status("準備中…")
            statusViewRef = statusView
            val qrImage = ImageView(this@SetupActivity).apply {
                contentDescription = "ペアリングQR"
                val size = Ui.dp(this@SetupActivity, 260)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    topMargin = Ui.dp(this@SetupActivity, 16)
                }
            }
            addView(qrImage)
            qrImageRef = qrImage
            val codeView = centeredLabel("", 30f); codeViewRef = codeView
            val fpView = centeredLabel("", 14f); fpViewRef = fpView
            button("QRを表示") {
                session.setDeviceName(nameInput.text.toString().ifBlank { "こどものたんまつ" })
                startPairing(statusView, qrImage, codeView, fpView)
            }
            spacer(20)
        })
        startPairingFromViews()
    }

    private fun startPairingFromViews() {
        // 画面を開いたら自動で QR を出す (設計書 10章の手順6)
        startPairing(statusViewRef, qrImageRef, codeViewRef, fpViewRef)
    }

    private fun startPairing(status: TextView, qrImage: ImageView, codeView: TextView, fpView: TextView) {
        val session = MimamoriApp.sessionOf(this)
        pollJob?.cancel()
        scope.launch {
            try {
                status.text = "サーバーに接続中… (${BuildConfig.SERVER_BASE})"
                val res = kotlinx.coroutines.withContext(Dispatchers.Default) {
                    session.api.pairingStart(session.deviceId, session.deviceName(), session.identity)
                }
                val code = res.getString("code")
                val fingerprint = session.identity.fingerprint()
                val payload = "mimamori://pair?code=$code&deviceId=${session.deviceId}&fp=$fingerprint" +
                    "&name=${java.net.URLEncoder.encode(session.deviceName(), "UTF-8")}"
                qrImage.setImageBitmap(qrBitmap(payload, 640))
                codeView.text = code
                codeView.contentDescription = "ペアリングコード $code"
                fpView.text = "指紋: ${fingerprint.take(16)}…"
                status.text = "保護者アプリでの読み取りを待っています…"
                pollJob = scope.launch { pollPairing(code, status) }
            } catch (e: Exception) {
                status.text = "接続できません: ${e.message}\nサーバー (${BuildConfig.SERVER_BASE}) を確認してください"
            }
        }
    }

    private suspend fun pollPairing(code: String, status: TextView) {
        val session = MimamoriApp.sessionOf(this)
        repeat(200) {
            delay(3_000)
            val res = runCatching {
                kotlinx.coroutines.withContext(Dispatchers.Default) { session.api.pairingStatus(code, session.deviceId) }
            }.getOrNull() ?: return@repeat
            when (res.optString("status")) {
                "claimed" -> {
                    if (session.completePairing(code, res) == null) {
                        status.text = "鍵の確認に失敗しました。もう一度 QR を表示してください"
                        return
                    }
                    status.text = "ペアリングできました"
                    session.syncAfterPairingOrBoot()
                    startForegroundAndKiosk()
                    return
                }
                "expired", "not_found" -> {
                    status.text = "有効期限が切れました。QRを表示し直してください"
                    return
                }
            }
        }
    }

    private fun startForegroundAndKiosk() {
        Wakeup.start(this)
        ContextCompat.startForegroundService(this, Intent(this, GuardianService::class.java))
        if (MimamoriApp.sessionOf(this).mode() == Mode.NONE) {
            MimamoriApp.sessionOf(this).setMode(Mode.KIOSK)
        }
        startActivity(Intent(this, KioskActivity::class.java))
        finish()
    }

    private fun requestRuntimePermissions() {
        val needed = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS,
        ).filter { ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) {
            bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }
        return bitmap
    }

}

package io.github.yusukeiwaki.rakuminimimamori.parent

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.label
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Base64

internal class GuardianDeviceLinkActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val session = ParentApp.sessionOf(this)
        val enrollment = !session.isLoggedIn
        if (!enrollment && !session.installationPending) {
            finish()
            return
        }
        val root = ParentUi.screenWithBack(this, "追加用の QR") { finish() }
        var response: android.widget.TextView? = null
        val qr = ImageView(this).apply {
            contentDescription = "保護者端末の追加用 QR"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(280)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val content = ParentUi.scrollRoot(this) {
            label("登録済みの保護者端末の「端末を追加」で、この QR を読み取ってください。")
            addView(qr)
            response = status("準備中…")
        }
        val statusView = checkNotNull(response)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(ParentUi.insetContent(root))
        lifecycleScope.launch {
            try {
                val code = if (enrollment) {
                    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
                } else session.api.startGuardianDeviceLink()
                val qrUri = Uri.Builder().scheme("mimamori").authority("guardian-device")
                    .appendQueryParameter("code", code).appendQueryParameter("encPub", session.identity.encPubB64)
                if (enrollment) qrUri.appendQueryParameter("installationId", session.installationId)
                    .appendQueryParameter("signPub", session.identity.signPubB64).appendQueryParameter("label", Build.MODEL)
                val payload = qrUri.build().toString()
                qr.setImageBitmap(withContext(Dispatchers.Default) {
                    val size = 640
                    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
                    val pixels = IntArray(size * size) { index ->
                        if (matrix[index % size, index / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                    }
                    Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
                })
                statusView.text = "承認を待っています…"
                val approved = withTimeoutOrNull(5 * 60_000L) {
                    suspend fun pending(): String? = if (enrollment) {
                        session.api.guardianDeviceEnrollment(session.installationId, code, session.identity).let {
                            if (it.isNull("sealed")) null else it.getString("sealed")
                        }
                    } else session.api.pendingGuardianDeviceLink()
                    var sealed = pending()
                    while (sealed == null) {
                        delay(2_000)
                        sealed = pending()
                    }
                    sealed
                }
                if (approved == null) {
                    statusView.text = "QR の有効期限が切れました。画面を開き直してください。"
                } else {
                    session.completeInstallationLink(code, approved, enrollment)
                    finish()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                statusView.text = "端末を追加できませんでした。画面を開き直してください。"
            }
        }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}

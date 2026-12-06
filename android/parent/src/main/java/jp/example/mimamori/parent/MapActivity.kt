package jp.example.mimamori.parent

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import jp.example.mimamori.shared.LocationFix
import jp.example.mimamori.shared.Ui
import jp.example.mimamori.shared.Ui.button
import jp.example.mimamori.shared.Ui.status
import jp.example.mimamori.shared.Ui.title
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/**
 * 現在地の地図。開いたらまず預けてある最新の位置を「○分前」付きで出し、
 * 署名付きの位置共有要求で端末を起こして数秒ごとに更新する。
 * 閉じればリースが切れて端末の測位が止まる (設計書 7章)。
 */
class MapActivity : AppCompatActivity() {
    private lateinit var map: MapView
    private lateinit var infoView: TextView
    private lateinit var deviceId: String
    private var marker: Marker? = null
    private var accuracyCircle: Polygon? = null
    private var lastFixAt: Long = 0
    private var follow = true
    private var zoomApplied = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = ParentApp.sessionOf(this)
        deviceId = intent.getStringExtra(EXTRA_DEVICE_ID) ?: session.trusted.devices().firstOrNull()?.id ?: ""

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = Ui.dp(this@MapActivity, 12)
            setPadding(pad, pad, pad, pad)
        }
        with(Ui) {
            root.title("いまいる場所")
            infoView = root.status("最新位置を取得中…")
            root.button("もう一度要求する") { startLocate() }
        }
        map = MapView(this).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            controller.setZoom(16.0)
            contentDescription = "地図"
        }
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        session.locateFixListener = { fix -> handler.post { showFix(fix, live = true) } }
        scope.launch {
            // まず預けてある最新位置をすぐ出す
            val history = runCatching { withContext(Dispatchers.Default) { session.fetchLocations(deviceId) } }.getOrNull()
            history?.firstOrNull()?.let { showFix(it, live = false) }
            // 過去の定時測位も薄く並べる (最新以外のマーカー)
            history?.drop(1)?.take(24)?.reversed()?.forEach { addHistoryMarker(it) }
            startLocate()
        }
        scope.launch { watchdog() }
    }

    private fun startLocate() {
        val session = ParentApp.sessionOf(this)
        scope.launch {
            runCatching { withContext(Dispatchers.Default) { session.startLocate(deviceId) } }
                .onSuccess { infoView.text = "端末に現在地を聞いています…" }
                .onFailure { infoView.text = "要求できません: ${it.message}" }
        }
    }

    private suspend fun watchdog() {
        while (!isFinishing && !isDestroyed) {
            delay(10_000)
            if (lastFixAt > 0 && System.currentTimeMillis() - lastFixAt > 60_000) {
                handler.post { infoView.text = "更新が止まりました。「もう一度要求する」で再開できます。" }
            }
        }
    }

    private fun showFix(fix: LocationFix, live: Boolean) {
        lastFixAt = System.currentTimeMillis()
        val point = GeoPoint(fix.lat, fix.lng)
        val currentMarker = marker ?: Marker(map).also { marker = it; map.overlays.add(it) }
        currentMarker.position = point
        currentMarker.title = "子ども端末"
        accuracyCircle?.let { map.overlays.remove(it) }
        if (fix.accuracy > 0 && fix.accuracy < 5_000) {
            val circle = Polygon().apply {
                points = (0..36).map { i ->
                    val angle = Math.toRadians(i * 10.0)
                    val dLat = fix.accuracy * sin(angle) / 111_320.0
                    val dLng = fix.accuracy * cos(angle) / (111_320.0 * cos(Math.toRadians(fix.lat)))
                    GeoPoint(fix.lat + dLat, fix.lng + dLng)
                }
            }
            accuracyCircle = circle
            map.overlays.add(0, circle)
        }
        if (follow) {
            if (!zoomApplied) { map.controller.setZoom(16.5); zoomApplied = true }
            map.controller.setCenter(point)
        }
        val ageMin = (System.currentTimeMillis() - fix.measuredAt) / 60_000
        val time = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date(fix.measuredAt))
        infoView.text = "${if (live) "ライブ" else "最新"} $time (${ageMin}分前) 精度 ${fix.accuracy.toInt()}m\n" +
            "緯度 ${"%.6f".format(fix.lat)} 経度 ${"%.6f".format(fix.lng)}"
        infoView.contentDescription = infoView.text
        map.invalidate()
    }

    private fun addHistoryMarker(fix: LocationFix) {
        val point = GeoPoint(fix.lat, fix.lng)
        map.overlays.add(Marker(map).apply {
            position = point
            alpha = 0.45f
            title = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN).format(Date(fix.measuredAt))
        })
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
    }

    override fun onPause() {
        map.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        val session = ParentApp.sessionOf(this)
        session.locateFixListener = null
        // 地図を閉じたら終了を送る。届かなくてもリース切れで端末側が止まる。
        session.stopLocate()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DEVICE_ID = "device_id"
    }
}

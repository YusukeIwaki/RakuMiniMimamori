package io.github.yusukeiwaki.rakuminimimamori.parent

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationFix
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationRetention
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.Marker

class MapActivity : AppCompatActivity() {
    private lateinit var session: ParentSession
    private lateinit var map: MapView
    private lateinit var timeBubble: MapFixTimeBubble
    private lateinit var refresh: MenuItem
    private lateinit var deviceId: String
    private lateinit var deviceName: String
    private var visible: Any? = null
    private var latest: LocationFix? = null
    private var history = emptyList<LocationFix>()
    private val markers = mutableListOf<Marker>()
    private var follow = true
    private var zoomApplied = false
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { drawLocations() }
    private val locateListener: (LocationFix) -> Unit = { fix ->
        runOnUiThread { if (visible != null) showFix(fix) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()
        session = ParentApp.sessionOf(this)
        deviceId = intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty()
        val device = session.devices().firstOrNull { it.id == deviceId }
        if (device == null) {
            finish()
            return
        }
        deviceName = device.name
        val chrome = ParentUi.screenWithBack(this, deviceName) { finish() }
        val toolbar = chrome.findViewById<MaterialToolbar>(R.id.screen_toolbar)
        toolbar.setBackgroundColor(Color.TRANSPARENT)
        chrome.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xD9F7F9FE.toInt(), 0xAFF7F9FE.toInt()))
        refresh = toolbar.menu.add("更新").apply {
            setIcon(R.drawable.ic_map_refresh)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                follow = true
                latest?.let { map.controller.setCenter(GeoPoint(it.lat, it.lng)) }
                requestLocation()
                true
            }
        }
        val attribution = CopyrightOverlay(this)
        map = MapView(this).apply {
            val source = TileSourceFactory.MAPNIK
            setTileSource(source)
            setMultiTouchControls(true)
            controller.setZoom(16.0)
            contentDescription = "地図"
            overlays.add(attribution)
            @Suppress("ClickableViewAccessibility")
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_MOVE) follow = false
                false
            }
        }
        timeBubble = MapFixTimeBubble(map)
        val navigationScrim = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, 0xBBF7F9FE.toInt()))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val root = FrameLayout(this).apply {
            addView(map, FrameLayout.LayoutParams(-1, -1))
            addView(chrome, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(navigationScrim, FrameLayout.LayoutParams(-1, 0, Gravity.BOTTOM))
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                val bars = insets.getInsetsIgnoringVisibility(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                )
                chrome.setPadding(bars.left, bars.top, bars.right, 0)
                val scrimLayout = navigationScrim.layoutParams
                if (scrimLayout.height != bars.bottom) {
                    scrimLayout.height = bars.bottom
                    navigationScrim.layoutParams = scrimLayout
                }
                attribution.setOffset(bars.left + dp(context, 6), bars.bottom + dp(context, 7))
                map.invalidate()
                insets
            }
            doOnAttach { ViewCompat.requestApplyInsets(it) }
        }
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    private fun configureSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.navigationBarDividerColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::map.isInitialized) return
        map.onResume()
        val screen = Any()
        visible = screen
        session.locateFixListener = locateListener
        lifecycleScope.launch {
            try {
                val fixes = session.fetchLocations(deviceId)
                if (visible !== screen) return@launch
                history = fixes.drop(1).take(24)
                fixes.firstOrNull()?.let(::showFix)
                drawLocations()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Live updates are still available when history cannot be loaded.
            }
        }
        requestLocation()
    }

    private fun requestLocation() {
        val screen = visible ?: return
        if (!refresh.isEnabled) return
        refresh.isEnabled = false
        lifecycleScope.launch {
            try {
                session.startLocate(deviceId) { visible === screen }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (visible === screen) Toast.makeText(this@MapActivity, "現在地を要求できませんでした", Toast.LENGTH_SHORT).show()
            } finally {
                if (visible === screen) refresh.isEnabled = true
            }
        }
    }

    private fun showFix(fix: LocationFix) {
        if (!LocationRetention.isRecent(fix.measuredAt) || fix.measuredAt < (latest?.measuredAt ?: 0)) return
        latest = fix
        drawLocations()
        if (follow) {
            if (!zoomApplied) {
                map.controller.setZoom(16.5)
                zoomApplied = true
            }
            map.controller.setCenter(GeoPoint(fix.lat, fix.lng))
        }
    }

    private fun drawLocations() {
        val now = System.currentTimeMillis()
        history = history.filter { LocationRetention.isRecent(it.measuredAt, now) }
        latest = latest?.takeIf { LocationRetention.isRecent(it.measuredAt, now) }
        timeBubble.close()
        map.overlays.removeAll(markers)
        markers.clear()
        history.asReversed().forEach { addMarker(it, current = false) }
        latest?.let { fix ->
            addMarker(fix, current = true)
            timeBubble.open(fix, GeoPoint(fix.lat, fix.lng), 0, -dp(this, 45))
        }
        map.invalidate()

        handler.removeCallbacks(expire)
        val oldest = (history + listOfNotNull(latest)).minOfOrNull { it.measuredAt }
        if (oldest != null) handler.postDelayed(expire, (oldest + LocationRetention.MAX_AGE_MILLIS - now).coerceAtLeast(1))
    }

    private fun addMarker(fix: LocationFix, current: Boolean) {
        val marker = Marker(map).apply {
            position = GeoPoint(fix.lat, fix.lng)
            icon = getDrawable(if (current) R.drawable.ic_current_location_pin else R.drawable.ic_previous_location_dot)
            alpha = if (current) 1f else 0.65f
            setAnchor(Marker.ANCHOR_CENTER, if (current) Marker.ANCHOR_BOTTOM else Marker.ANCHOR_CENTER)
            title = deviceName
            setOnMarkerClickListener { _, _ -> true }
        }
        markers.add(marker)
        map.overlays.add(marker)
    }

    override fun onPause() {
        if (::map.isInitialized) {
            visible = null
            if (session.locateFixListener === locateListener) {
                session.locateFixListener = null
                session.stopLocate(deviceId)
            }
            refresh.isEnabled = true
            latest = null
            history = emptyList()
            drawLocations()
            map.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(expire)
        if (::timeBubble.isInitialized) timeBubble.onDetach()
        if (::map.isInitialized) map.onDetach()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DEVICE_ID = "device_id"
    }
}

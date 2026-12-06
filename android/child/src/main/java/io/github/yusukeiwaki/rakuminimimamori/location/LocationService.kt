package io.github.yusukeiwaki.rakuminimimamori.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationFix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * 測位まわり。設計書は Fused Location Provider 指定だが、Google Play 開発者サービスが
 * 無い環境 (AOSP 系エミュレータ等) でもローカル検証できるよう LocationManager を使う。
 * Rakuten Mini 実機でも GPS/ネットワーク測位はそのまま動く。
 */
object LocationFixer {
    fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun lastKnown(ctx: Context, kind: String): LocationFix? {
        if (!hasPermission(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return null
        val candidates = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { provider -> try { lm.getLastKnownLocation(provider) } catch (e: Exception) { null } }
        return candidates.maxByOrNull { it.time }?.toFix(kind)
    }

    /** 高精度で1回測る。最大 timeoutMs 待って最も良い位置を返す。 */
    suspend fun measureOnce(ctx: Context, kind: String, timeoutMs: Long = 60_000): LocationFix? {
        if (!hasPermission(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return lastKnown(ctx, kind)
        return suspendCancellableCoroutine { cont ->
            var best: Location? = null
            val handler = Handler(Looper.getMainLooper())
            lateinit var listener: LocationListener
            val finish: () -> Unit = {
                if (cont.isActive) {
                    try { lm.removeUpdates(listener) } catch (_: Exception) {}
                    cont.resume(best?.toFix(kind) ?: lastKnown(ctx, kind))
                }
            }
            listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (best == null || location.accuracy < best!!.accuracy) best = location
                    if (location.accuracy <= 30f) finish()
                }
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { try { lm.isProviderEnabled(it) } catch (e: Exception) { false } }
            if (providers.isEmpty()) {
                cont.resume(lastKnown(ctx, kind))
                return@suspendCancellableCoroutine
            }
            try {
                providers.forEach { lm.requestLocationUpdates(it, 0L, 0f, listener, Looper.getMainLooper()) }
            } catch (e: SecurityException) {
                cont.resume(null)
                return@suspendCancellableCoroutine
            }
            val timeout = Runnable { finish() }
            handler.postDelayed(timeout, timeoutMs)
            cont.invokeOnCancellation {
                handler.removeCallbacks(timeout)
                try { lm.removeUpdates(listener) } catch (_: Exception) {}
            }
        }
    }

    fun Location.toFix(kind: String): LocationFix =
        LocationFix(latitude, longitude, if (hasAccuracy()) accuracy else 999f, if (time > 0) time else System.currentTimeMillis(), kind)
}

fun batteryPercent(ctx: Context): Int {
    val manager = ctx.getSystemService(android.os.BatteryManager::class.java)
    return manager?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
}

/**
 * 地図を開いている間の高頻度測位 (設計書 7章)。リースが切れたら自分で止まる。
 * 止める判断はすべて端末側の経過時間 (elapsedRealtime) で行う。
 */
class LiveLocationSession(
    private val ctx: Context,
    val sessionId: String,
    private val sendFix: suspend (LocationFix) -> JSONObject?,
    private val scope: CoroutineScope,
    private val onStopped: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val wakeLock: PowerManager.WakeLock =
        ctx.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mimamori:live-location")
    private val startedAt = SystemClock.elapsedRealtime()
    private var leaseDeadline = 0L
    private var lastSuccess = 0L
    @Volatile private var stopped = false

    fun start(initialLeaseSec: Int) {
        leaseDeadline = startedAt + initialLeaseSec * 1_000L
        lastSuccess = startedAt
        wakeLock.acquire(HARD_LIMIT_MS + 30_000) // 上限付き。止め忘れても必ず解放される
        if (batteryPercent(ctx) in 0 until 15) {
            // 電池残量15%未満では1点だけ測って終える
            scope.launch {
                LocationFixer.measureOnce(ctx, "live", timeoutMs = 20_000)?.let { sendFix(it) }
                stop()
            }
            return
        }
        // まず前回位置をすぐ1点送り、続けて5秒ごとの測位に入る
        LocationFixer.lastKnown(ctx, "live")?.let { fix -> scope.launch { deliver(fix) } }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, INTERVAL_MS, 0f, listener, Looper.getMainLooper())
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, INTERVAL_MS, 0f, listener, Looper.getMainLooper())
        } catch (e: Exception) {
            Log.w(TAG, "location updates unavailable: ${e.message}")
        }
        handler.post(watchdog)
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (shouldStop()) stop() else handler.postDelayed(this, 5_000)
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (stopped) return
            if (shouldStop()) { stop(); return }
            scope.launch { deliver(with(LocationFixer) { location.toFix("live") }) }
        }
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private suspend fun deliver(fix: LocationFix) {
        val reply = sendFix(fix) ?: return // 失敗したらリースは延びない
        lastSuccess = SystemClock.elapsedRealtime()
        if (reply.optBoolean("stop", true)) stop()
        else leaseDeadline = lastSuccess + reply.optLong("leaseRemainingSec", 0) * 1_000L
    }

    private fun shouldStop(): Boolean {
        val now = SystemClock.elapsedRealtime()
        return stopped ||
            now > leaseDeadline ||
            now - lastSuccess > 30_000 ||
            now - startedAt > HARD_LIMIT_MS ||
            batteryPercent(ctx) in 0 until 15
    }

    fun stop() {
        if (stopped) return
        stopped = true
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
        handler.removeCallbacks(watchdog)
        if (wakeLock.isHeld) wakeLock.release()
        Log.i(TAG, "live location stopped (session=$sessionId)")
        onStopped()
    }

    companion object {
        const val TAG = "MimamoriLiveLoc"
        const val HARD_LIMIT_MS = 10 * 60_000L
        const val INTERVAL_MS = 5_000L
    }
}

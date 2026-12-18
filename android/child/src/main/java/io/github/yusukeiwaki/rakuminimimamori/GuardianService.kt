package io.github.yusukeiwaki.rakuminimimamori

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.yusukeiwaki.rakuminimimamori.location.LocationFixer
import io.github.yusukeiwaki.rakuminimimamori.push.Wakeup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/**
 * 常駐サービス。起動時の方針再適用、省電力の検知と解除、生存報告と
 * 画面点灯時の測位を担う (設計書 7〜9章)。
 */
class GuardianService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var session: ChildSession
    private val modeListener: (String) -> Unit = { event ->
        if (event.startsWith("mode:")) refreshNotification()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        session = MimamoriApp.sessionOf(this)
        startForeground(NOTIFICATION_ID, notificationText())
        session.addUiListener(modeListener)
        registerReceiver(powerSaveReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        // SCREEN_ON は Manifest では受けられないので動的に登録する
        registerReceiver(screenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!session.isPaired) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notificationText())
        scope.launch {
            PolicyManager.ensureBatterySaverSuppressed(this@GuardianService)
            if (session.isPaired) {
                // 再起動したら必ず見守りモードから始める
                if (session.mode() == Mode.MAINTENANCE && session.maintenanceExpired()) {
                    PolicyManager.enterKiosk(this@GuardianService)
                } else if (session.mode() == Mode.KIOSK) {
                    PolicyManager.enterKiosk(this@GuardianService)
                }
                session.syncAfterPairingOrBoot()
            }
            Wakeup.start(this@GuardianService)
            Workers.enqueueAll(this@GuardianService)
        }
        handler.removeCallbacks(heartbeatLoop)
        handler.post(heartbeatLoop)
        return START_STICKY
    }

    private fun notificationText(): android.app.Notification {
        val paired = session.isPaired
        val maintenance = paired && session.mode() == Mode.MAINTENANCE
        val text = when {
            !paired -> "ペアリングを待っています"
            maintenance -> "メンテナンス中"
            session.liveLocating -> "位置を家族に共有中"
            else -> "見守り中"
        }
        return NotificationCompat.Builder(this, MimamoriApp.CHANNEL_GUARDIAN)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("みまもり")
            .setContentText(text)
            .setOngoing(true)
            .apply {
                val until = if (maintenance) session.maintenanceEndsAt() else 0
                if (until > System.currentTimeMillis()) {
                    setWhen(until)
                    setShowWhen(true)
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                }
            }
            .build()
    }

    fun refreshNotification() {
        runCatching {
            val manager = getSystemService(android.app.NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, notificationText())
        }
    }

    private val heartbeatLoop = object : Runnable {
        override fun run() {
            scope.launch {
                runCatching { session.heartbeat() }.onFailure { Log.w(TAG, "heartbeat: ${it.message}") }
                refreshNotification()
                // メンテナンスの時間切れをアラームの保険としてもここで見る
                if (session.mode() == Mode.MAINTENANCE && session.maintenanceExpired()) {
                    PolicyManager.enterKiosk(this@GuardianService)
                }
            }
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false
            Log.i(TAG, "power save changed: on=$on")
            PolicyManager.ensureBatterySaverSuppressed(context)
            // 保護者アプリに知らせる (生存報告に省電力状態が乗る)
            scope.launch { runCatching { session.heartbeat() } }
            refreshNotification()
        }
    }

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 直近の位置が30分以上前なら測り直す (設計書 7章)
            val last = session.lastFix()?.measuredAt ?: 0
            if (System.currentTimeMillis() - last > 30 * 60_000 && LocationFixer.hasPermission(context)) {
                scope.launch { runCatching { session.reportLocation("screen_on") } }
            }
        }
    }

    override fun onDestroy() {
        session.removeUiListener(modeListener)
        runCatching { unregisterReceiver(powerSaveReceiver) }
        runCatching { unregisterReceiver(screenOnReceiver) }
        handler.removeCallbacks(heartbeatLoop)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val TAG = "MimamoriGuardian"
        const val NOTIFICATION_ID = 1001
        // 設計書は15分ごと。ローカル開発ビルドだけ対向確認を速めるため1分にする。
        val HEARTBEAT_INTERVAL_MS: Long = if (BuildConfig.LOCAL_DEV) 60_000 else 15 * 60_000
    }
}

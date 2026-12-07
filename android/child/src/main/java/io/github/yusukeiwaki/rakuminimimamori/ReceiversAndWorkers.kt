package io.github.yusukeiwaki.rakuminimimamori

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.yusukeiwaki.rakuminimimamori.location.LocationFixer
import java.util.concurrent.TimeUnit

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        ContextCompat.startForegroundService(context, Intent(context, GuardianService::class.java))
    }
}

/** メンテナンスモードの時間切れで見守りに戻す。 */
class MaintenanceTimeoutReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = MimamoriApp.sessionOf(context)
        if (session.mode() == Mode.MAINTENANCE) PolicyManager.enterKiosk(context)
    }
}

/** 1時間周期の定時測位。時刻厳密さより電池を優先し WorkManager に任せる (設計書 7章)。 */
class HourlyLocationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val session = MimamoriApp.sessionOf(applicationContext)
        if (!session.isPaired || !LocationFixer.hasPermission(applicationContext)) return Result.success()
        return try {
            session.reportLocation("hourly")
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

class HeartbeatWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val session = MimamoriApp.sessionOf(applicationContext)
        if (!session.isPaired) return Result.success()
        return try {
            session.heartbeat()
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

object Workers {
    fun cancelAll(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork("hourly-location")
        wm.cancelUniqueWork("heartbeat")
    }

    fun enqueueAll(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        // 厳密な時刻は求めない (1時間周期、実行は最後の15分のどこか)
        val hourly = PeriodicWorkRequestBuilder<HourlyLocationWorker>(1, TimeUnit.HOURS, 15, TimeUnit.MINUTES).build()
        wm.enqueueUniquePeriodicWork("hourly-location", ExistingPeriodicWorkPolicy.KEEP, hourly)
        val heartbeat = PeriodicWorkRequestBuilder<HeartbeatWorker>(15, TimeUnit.MINUTES).build()
        wm.enqueueUniquePeriodicWork("heartbeat", ExistingPeriodicWorkPolicy.KEEP, heartbeat)
    }
}

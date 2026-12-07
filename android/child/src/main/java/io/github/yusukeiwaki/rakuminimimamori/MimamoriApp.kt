package io.github.yusukeiwaki.rakuminimimamori

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageInstaller
import io.github.yusukeiwaki.rakuminimimamori.ota.OtaHost
import io.github.yusukeiwaki.rakuminimimamori.ota.OtaUpdates
import io.github.yusukeiwaki.rakuminimimamori.push.Wakeup

class MimamoriApp : Application(), OtaHost {
    override val ota by lazy {
        OtaUpdates(this, BuildConfig.SERVER_BASE, deviceOwner = true, createSession = ::createUpdateSession) { session.engine }
    }

    private fun createUpdateSession(params: PackageInstaller.SessionParams): Int =
        PolicyManager.withSelfUpdateSession(this) { packageManager.packageInstaller.createSession(params) }

    @Volatile lateinit var session: ChildSession
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        session = ChildSession(this)
        PolicyManager.restoreInstallRestriction(this)
        ota.start()
        Wakeup.subscribeToUpdates()
    }

    internal fun replaceSession(retired: ChildSession) {
        if (session === retired) session = ChildSession(this)
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_GUARDIAN, "見守り", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_CALLS, "通話", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
            },
        )
    }

    companion object {
        const val CHANNEL_GUARDIAN = "guardian"
        const val CHANNEL_CALLS = "incoming_calls"

        fun sessionOf(context: Context): ChildSession =
            (context.applicationContext as MimamoriApp).session
    }
}

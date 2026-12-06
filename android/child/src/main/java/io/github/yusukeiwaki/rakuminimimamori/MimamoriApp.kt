package io.github.yusukeiwaki.rakuminimimamori

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

class MimamoriApp : Application() {
    @Volatile lateinit var session: ChildSession
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        session = ChildSession(this)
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

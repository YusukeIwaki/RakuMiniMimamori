package jp.example.mimamori.parent

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import org.osmdroid.config.Configuration

class ParentApp : Application() {
    lateinit var session: ParentSession
        private set

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL_CALLS, "通話", NotificationManager.IMPORTANCE_HIGH))
        manager?.createNotificationChannel(NotificationChannel(CHANNEL_NOTICE, "お知らせ", NotificationManager.IMPORTANCE_DEFAULT))
        // 地図は OpenStreetMap (osmdroid)。Google Maps の API キーが要らないため。
        Configuration.getInstance().load(this, getSharedPreferences("osmdroid", MODE_PRIVATE))
        Configuration.getInstance().userAgentValue = "MimamoriParent/0.1"
        session = ParentSession(this)
    }

    companion object {
        const val CHANNEL_CALLS = "calls"
        const val CHANNEL_NOTICE = "notice"

        fun sessionOf(context: Context): ParentSession =
            (context.applicationContext as ParentApp).session
    }
}

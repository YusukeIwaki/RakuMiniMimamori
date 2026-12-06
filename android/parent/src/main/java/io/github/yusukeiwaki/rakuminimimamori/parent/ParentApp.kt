package io.github.yusukeiwaki.rakuminimimamori.parent

import android.app.Application
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.osmdroid.config.Configuration

class ParentApp : Application() {
    lateinit var session: ParentSession
        private set
    private var resumedActivity: Activity? = null
    internal val isForeground: Boolean get() = resumedActivity != null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL_CALLS, "通話の表示", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
        })
        manager?.createNotificationChannel(NotificationChannel(CHANNEL_NOTICE, "お知らせ", NotificationManager.IMPORTANCE_DEFAULT))
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { resumedActivity = activity }
            override fun onActivityPaused(activity: Activity) {
                if (resumedActivity === activity) resumedActivity = null
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!isForeground && ::session.isInitialized) session.showBackgroundIncoming()
                }, 300)
            }
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // 地図は OpenStreetMap (osmdroid)。Google Maps の API キーが要らないため。
        Configuration.getInstance().load(this, getSharedPreferences("osmdroid", MODE_PRIVATE))
        Configuration.getInstance().userAgentValue = "MimamoriParent/0.1"
        session = ParentSession(this)
    }

    internal fun replaceSession(retired: ParentSession) {
        if (session === retired) session = ParentSession(this)
    }

    companion object {
        const val CHANNEL_CALLS = "call_ui"
        const val CHANNEL_NOTICE = "notice"

        fun sessionOf(context: Context): ParentSession =
            (context.applicationContext as ParentApp).session
    }
}

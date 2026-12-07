package io.github.yusukeiwaki.rakuminimimamori.parent.push

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 本番 flavor: 子どもからの呼び出しは FCM で起こされ、OS 標準の着信画面を出す。 */
object ParentWakeup {
    fun subscribeToUpdates() {
        runCatching { FirebaseMessaging.getInstance().subscribeToTopic("mimamori-ota-parent") }
    }

    fun start(context: Context) {
        runCatching {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                val session = ParentApp.sessionOf(context)
                CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                    runCatching { session.api.registerPushToken("android", token) }
                }
            }
        }
    }
}

class ParentPushReceiver : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val type = message.data["type"] ?: return
        if (type == "ota_available") {
            (applicationContext as ParentApp).ota.requestDownload(fromPush = true)
            return
        }
        Log.i("MimamoriParentPush", "push: $type")
        ParentApp.sessionOf(this).onPushWake(type)
    }

    override fun onNewToken(token: String) {
        ParentWakeup.subscribeToUpdates()
        val session = ParentApp.sessionOf(this)
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            runCatching { session.api.registerPushToken("android", token) }
        }
    }
}

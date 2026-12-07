package io.github.yusukeiwaki.rakuminimimamori.push

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.github.yusukeiwaki.rakuminimimamori.MimamoriApp

/** 本番 flavor: 平常時はサーバーにつながず、FCM 高優先度で起こされたときだけ動く (設計書 6章)。 */
object Wakeup {
    fun subscribeToUpdates() {
        runCatching { FirebaseMessaging.getInstance().subscribeToTopic("mimamori-ota-child") }
    }

    fun start(context: Context) {
        runCatching {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                MimamoriApp.sessionOf(context).onPushToken(token)
            }
        }
    }
}

class PushReceiver : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val type = message.data["type"] ?: return
        Log.i("MimamoriPush", "push: $type")
        if (type == "ota_available") {
            (applicationContext as MimamoriApp).ota.requestDownload(fromPush = true)
            return
        }
        MimamoriApp.sessionOf(this).onPushWake(type)
    }

    override fun onNewToken(token: String) {
        Wakeup.subscribeToUpdates()
        MimamoriApp.sessionOf(this).onPushToken(token)
    }
}

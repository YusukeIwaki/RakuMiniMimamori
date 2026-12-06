package io.github.yusukeiwaki.rakuminimimamori.parent.call

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentApp
import io.github.yusukeiwaki.rakuminimimamori.parent.R

internal class ParentCallNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var shownCallId: String? = null

    init { manager?.cancel(NOTIFICATION_ID) }

    fun incoming(peerName: String, callId: String, fullScreen: Boolean) {
        if (shownCallId == callId) return
        val open = openCall(callId)
        val answer = openCall(callId, answer = true)
        val decline = action(callId, CallNotificationReceiver.DECLINE)
        val notification = base(open)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(person(peerName), decline, answer))
            .apply { if (fullScreen) setFullScreenIntent(open, true) }
            .build()
        try {
            publish(callId, notification)
        } catch (_: IllegalArgumentException) {
            publish(callId, base(open)
                .apply { if (fullScreen) setFullScreenIntent(open, true) }
                .setContentTitle(peerName)
                .setContentText("着信中")
                .addAction(R.drawable.ic_phone_end, "拒否", decline)
                .addAction(R.drawable.ic_phone_answer, "応答", answer)
                .build())
        }
    }

    fun ongoing(peerName: String, callId: String, stage: String) {
        val end = action(callId, CallNotificationReceiver.END)
        val notification = base(openCall(callId))
            .setContentTitle(peerName)
            .setContentText(stage)
            .addAction(R.drawable.ic_phone_end, "電話を切る", end)
            .setSilent(true)
            .build()
        publish(callId, notification)
    }

    fun clear(callId: String?) {
        if (callId != shownCallId) return
        shownCallId = null
        manager?.cancel(NOTIFICATION_ID)
    }

    private fun publish(id: String, notification: android.app.Notification) {
        shownCallId = id
        try {
            manager?.notify(NOTIFICATION_ID, notification)
        } catch (denied: SecurityException) {
            android.util.Log.w("MimamoriCallNotice", "Call notification unavailable", denied)
        }
    }

    private fun base(open: PendingIntent) = NotificationCompat.Builder(context, ParentApp.CHANNEL_CALLS)
        .setSmallIcon(R.drawable.ic_phone_answer)
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setContentIntent(open)
        .setOnlyAlertOnce(true)
        .setOngoing(true)

    private fun person(name: String) = Person.Builder().setName(name.ifBlank { "子ども端末" }).build()

    private fun openCall(callId: String, answer: Boolean = false): PendingIntent {
        val intent = ParentCallActivity.open(context, callId).apply {
            data = Uri.parse("mimamori-call://call/$callId/${if (answer) "answer" else "open"}")
            putExtra(ParentCallActivity.EXTRA_ANSWER, answer)
        }
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun action(callId: String, action: String): PendingIntent {
        val intent = Intent(context, CallNotificationReceiver::class.java)
            .setAction(action)
            .setData(Uri.parse("mimamori-call://call/$callId/$action"))
            .putExtra(ParentCallActivity.EXTRA_CALL_ID, callId)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private companion object { const val NOTIFICATION_ID = 2002 }
}

class CallNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(ParentCallActivity.EXTRA_CALL_ID) ?: return
        val engine = ParentApp.sessionOf(context).engine
        when (intent.action) {
            DECLINE -> engine.rejectIncoming(id)
            END -> engine.hangup(id)
        }
    }

    companion object {
        internal const val DECLINE = "decline"
        internal const val END = "end"
    }
}

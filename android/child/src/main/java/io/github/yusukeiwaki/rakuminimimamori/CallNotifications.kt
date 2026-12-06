package io.github.yusukeiwaki.rakuminimimamori

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.yusukeiwaki.rakuminimimamori.call.CallActivity

object CallNotifications {
    private const val NOTIFICATION_ID = 2001

    /**
     * 着信の通知は必ず投稿する (設計書 6章: 高優先度 FCM が利用者に見える通知に
     * つながらないと優先度を下げられることがあるため)。全画面インテント付き。
     */
    fun showIncoming(ctx: Context, peerName: String, peerId: String) {
        val intent = Intent(ctx, CallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(CallActivity.EXTRA_PEER_ID, peerId)
            .putExtra(CallActivity.EXTRA_OUTGOING, false)
        val pending = PendingIntent.getActivity(
            ctx, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(ctx, MimamoriApp.CHANNEL_CALLS)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("$peerName から電話")
            .setContentText("タップして出る")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .setAutoCancel(true)
            .setSilent(BuildConfig.QUIET_TEST)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, notification) }
    }

    fun clear(ctx: Context) {
        runCatching { NotificationManagerCompat.from(ctx).cancel(NOTIFICATION_ID) }
    }
}

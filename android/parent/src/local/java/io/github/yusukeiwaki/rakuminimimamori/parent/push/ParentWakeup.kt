package io.github.yusukeiwaki.rakuminimimamori.parent.push

import android.content.Context
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentApp

/** ローカル開発 flavor: FCM の代わりに WebSocket を常時張って着信を受ける。 */
object ParentWakeup {
    fun subscribeToUpdates() = Unit

    fun start(context: Context) {
        ParentApp.sessionOf(context).startPersistentSignaling()
    }
}

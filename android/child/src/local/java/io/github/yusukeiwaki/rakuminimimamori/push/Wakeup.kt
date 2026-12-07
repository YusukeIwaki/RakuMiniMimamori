package io.github.yusukeiwaki.rakuminimimamori.push

import android.content.Context
import io.github.yusukeiwaki.rakuminimimamori.MimamoriApp

/**
 * ローカル開発 flavor: FCM の代わりに WebSocket を常時張って起床イベントを受ける。
 * 本番との差分はここだけ。平常時に接続しっぱなしになるため、電池消費は本番より大きい。
 */
object Wakeup {
    fun subscribeToUpdates() = Unit

    fun start(context: Context) {
        MimamoriApp.sessionOf(context).startPersistentSignaling()
    }
}

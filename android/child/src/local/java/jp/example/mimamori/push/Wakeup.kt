package jp.example.mimamori.push

import android.content.Context
import jp.example.mimamori.MimamoriApp

/**
 * ローカル開発 flavor: FCM の代わりに WebSocket を常時張って起床イベントを受ける。
 * 本番との差分はここだけ。平常時に接続しっぱなしになるため、電池消費は本番より大きい。
 */
object Wakeup {
    fun start(context: Context) {
        MimamoriApp.sessionOf(context).startPersistentSignaling()
    }
}

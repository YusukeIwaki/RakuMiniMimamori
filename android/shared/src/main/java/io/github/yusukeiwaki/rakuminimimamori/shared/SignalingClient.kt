package io.github.yusukeiwaki.rakuminimimamori.shared

import android.util.Log
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * FamilyHub への WebSocket。本番では通話の間だけ接続し、平常時は閉じる (設計書 6章)。
 * ローカル開発 flavor では FCM の代わりの起床経路として常時接続を維持する用途にも使う。
 */
class SignalingClient(private val api: ApiClient) {
    interface Listener {
        fun onOpen()
        fun onMessage(msg: JSONObject)
        fun onClosed(reason: String)
    }

    @Volatile var listener: Listener? = null
    @Volatile private var socket: WebSocket? = null

    val isConnected: Boolean get() = socket != null

    @Synchronized fun connect() {
        if (socket != null) return
        socket = api.newWebSocket(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!current(webSocket)) return
                Log.i(TAG, "ws open")
                listener?.onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!current(webSocket)) return
                try {
                    val msg = JSONObject(text)
                    if (msg.optString("type") == "pong") return
                    listener?.onMessage(msg)
                } catch (e: Exception) {
                    Log.w(TAG, "bad ws message: ${e.message}")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (clear(webSocket)) listener?.onClosed(reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "ws failure: ${t.message}")
                if (clear(webSocket)) listener?.onClosed(t.message ?: "failure")
            }
        })
    }

    fun send(msg: JSONObject): Boolean = socket?.send(msg.toString()) ?: false

    fun ping() {
        socket?.send(JSONObject().put("type", "ping").toString())
    }

    @Synchronized fun reconnect() {
        val previous = socket
        socket = null
        previous?.cancel()
        connect()
    }

    @Synchronized private fun current(candidate: WebSocket): Boolean = socket === candidate

    @Synchronized private fun clear(candidate: WebSocket): Boolean {
        if (socket !== candidate) return false
        socket = null
        return true
    }

    @Synchronized fun close() {
        val current = socket
        socket = null
        current?.close(1000, "bye")
    }

    private companion object { const val TAG = "MimamoriWs" }
}

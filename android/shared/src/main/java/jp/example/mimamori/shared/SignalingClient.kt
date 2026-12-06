package jp.example.mimamori.shared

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
    private var socket: WebSocket? = null

    val isConnected: Boolean get() = socket != null

    fun connect() {
        if (socket != null) return
        socket = api.newWebSocket(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "ws open")
                listener?.onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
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
                if (socket === webSocket) socket = null
                listener?.onClosed(reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "ws failure: ${t.message}")
                if (socket === webSocket) socket = null
                listener?.onClosed(t.message ?: "failure")
            }
        })
    }

    fun send(msg: JSONObject): Boolean = socket?.send(msg.toString()) ?: false

    fun ping() {
        socket?.send(JSONObject().put("type", "ping").toString())
    }

    fun close() {
        socket?.close(1000, "bye")
        socket = null
    }

    private companion object { const val TAG = "MimamoriWs" }
}

package jp.example.mimamori.parent.call

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import jp.example.mimamori.parent.ParentApp

/**
 * 保護者側の着信を OS 標準の着信画面に出すための self-managed ConnectionService (設計書 6章)。
 * Telecom が使えない環境では通常の画面表示にフォールバックする。
 */
object TelecomHelper {
    private const val TAG = "MimamoriTelecom"
    const val ACCOUNT_ID = "mimamori"
    @Volatile var activeConnection: MimamoriConnection? = null

    fun accountHandle(ctx: Context): PhoneAccountHandle =
        PhoneAccountHandle(ComponentName(ctx, MimamoriConnectionService::class.java), ACCOUNT_ID)

    fun registerAccount(ctx: Context) {
        val telecom = ctx.getSystemService(TelecomManager::class.java) ?: return
        val account = PhoneAccount.builder(accountHandle(ctx), "みまもり")
            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
            .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_SIP))
            .build()
        runCatching { telecom.registerPhoneAccount(account) }
            .onFailure { Log.w(TAG, "registerPhoneAccount failed: ${it.message}") }
    }

    /** 着信を Telecom に報告する。報告できたら true (画面は ConnectionService 経由で開く)。 */
    fun reportIncoming(ctx: Context, peerName: String, peerId: String): Boolean {
        val telecom = ctx.getSystemService(TelecomManager::class.java) ?: return false
        registerAccount(ctx)
        val extras = Bundle().apply {
            putString(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, "sip:$peerId")
            putString("peer_name", peerName)
            putString("peer_id", peerId)
        }
        return try {
            telecom.addNewIncomingCall(accountHandle(ctx), extras)
            Log.i(TAG, "reported incoming call to telecom")
            true
        } catch (e: Exception) {
            Log.w(TAG, "addNewIncomingCall failed: ${e.message}")
            false
        }
    }

    fun onCallEnded() {
        activeConnection?.let {
            it.setDisconnected(android.telecom.DisconnectCause(android.telecom.DisconnectCause.REMOTE))
            it.destroy()
        }
        activeConnection = null
    }
}

class MimamoriConnection(private val peer: String) : Connection() {
    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        audioModeIsVoip = true
        setCallerDisplayName(peer, TelecomManager.PRESENTATION_ALLOWED)
    }

    override fun onAnswer() {
        setActive()
        // 実際の応答は CallEngine 側。画面は Session が開く。
    }

    override fun onReject() {
        setDisconnected(android.telecom.DisconnectCause(android.telecom.DisconnectCause.REJECTED))
        destroy()
    }

    override fun onDisconnect() {
        setDisconnected(android.telecom.DisconnectCause(android.telecom.DisconnectCause.LOCAL))
        destroy()
    }
}

class MimamoriConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val session = ParentApp.sessionOf(this)
        val peerId = request.extras?.getString("peer_id")
            ?: request.address?.schemeSpecificPart
            ?: session.engine.incomingFromId
            ?: ""
        val peerName = request.extras?.getString("peer_name") ?: session.trusted.get(peerId)?.name ?: "子ども"
        val connection = MimamoriConnection(peerName).apply {
            setAddress(request.address ?: Uri.fromParts(PhoneAccount.SCHEME_SIP, peerId, null), TelecomManager.PRESENTATION_ALLOWED)
            setRinging()
        }
        TelecomHelper.activeConnection = connection
        session.showCallScreen(peerId, outgoing = false)
        return connection
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        val session = ParentApp.sessionOf(this)
        session.engine.incomingFromId?.let { session.showCallScreen(it, outgoing = false) }
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val connection = MimamoriConnection(request.address?.schemeSpecificPart ?: "")
        connection.setDialing()
        TelecomHelper.activeConnection = connection
        return connection
    }
}

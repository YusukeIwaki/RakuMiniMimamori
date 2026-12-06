package io.github.yusukeiwaki.rakuminimimamori.parent.call

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.OutcomeReceiver
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentApp

/**
 * OS の通話管理に着信を連携する。表示は通話通知または前面のアプリが担う。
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

    fun reportIncoming(ctx: Context, peerName: String, peerId: String, callId: String) {
        val telecom = ctx.getSystemService(TelecomManager::class.java) ?: return
        registerAccount(ctx)
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts(PhoneAccount.SCHEME_SIP, peerId, null))
            putString("peer_name", peerName)
            putString("peer_id", peerId)
            putString(ParentCallActivity.EXTRA_CALL_ID, callId)
        }
        try {
            telecom.addNewIncomingCall(accountHandle(ctx), extras)
            Log.i(TAG, "reported incoming call to telecom")
        } catch (e: Exception) {
            Log.w(TAG, "addNewIncomingCall failed: ${e.message}")
        }
    }

    fun onCallConnected(callId: String) {
        activeConnection?.takeIf { it.callId == callId }?.setActive()
    }

    fun onCallEnded(callId: String?) {
        val connection = activeConnection?.takeIf { it.callId == callId } ?: return
        activeConnection = null
        connection.setDisconnected(DisconnectCause(DisconnectCause.REMOTE))
        connection.destroy()
    }
}

class MimamoriConnection(
    peer: String,
    val callId: String,
    private val session: io.github.yusukeiwaki.rakuminimimamori.parent.ParentSession,
) : Connection() {
    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        audioModeIsVoip = true
        setCallerDisplayName(peer, TelecomManager.PRESENTATION_ALLOWED)
    }

    @Volatile private var callEndpoint: CallEndpoint? = null
    @Volatile private var endpoints: List<CallEndpoint> = emptyList()

    @Suppress("DEPRECATION")
    fun speakerOn(): Boolean? =
        if (Build.VERSION.SDK_INT >= 34) callEndpoint?.let { it.endpointType == CallEndpoint.TYPE_SPEAKER }
        else callAudioState?.let { it.route == CallAudioState.ROUTE_SPEAKER }

    @Suppress("DEPRECATION")
    fun changeSpeaker(enabled: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 34) {
            if (callAudioState == null) return false
            setAudioRoute(if (enabled) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE)
            return true
        }
        val type = if (enabled) CallEndpoint.TYPE_SPEAKER else CallEndpoint.TYPE_EARPIECE
        val endpoint = endpoints.firstOrNull { it.endpointType == type }
            ?: if (!enabled) endpoints.firstOrNull { it.endpointType == CallEndpoint.TYPE_WIRED_HEADSET } else null
        if (endpoint == null) return false
        requestCallEndpointChange(endpoint, { it.run() }, object : OutcomeReceiver<Void, CallEndpointException> {
            override fun onResult(result: Void?) = session.notifyUi("call-audio-route")
            override fun onError(error: CallEndpointException) = session.notifyUi("call-audio-route")
        })
        return true
    }

    @Deprecated("Android 14 uses call endpoints")
    override fun onCallAudioStateChanged(state: CallAudioState?) {
        session.notifyUi("call-audio-route")
    }

    override fun onCallEndpointChanged(endpoint: CallEndpoint) {
        callEndpoint = endpoint
        session.notifyUi("call-audio-route")
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) {
        endpoints = availableEndpoints
        session.notifyUi("call-audio-route")
    }

    override fun onSilence() = session.silenceIncoming(callId)

    override fun onAnswer() {
        session.answerCall(callId)
    }

    override fun onReject() {
        session.engine.rejectIncoming(callId)
    }

    override fun onDisconnect() {
        session.engine.hangup(callId)
    }
}

class MimamoriConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val session = ParentApp.sessionOf(this)
        val id = request.extras?.getString(ParentCallActivity.EXTRA_CALL_ID) ?: session.engine.incomingCallId
        if (id == null || id != session.engine.incomingCallId) {
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        }
        val peerId = request.extras?.getString("peer_id")
            ?: request.address?.schemeSpecificPart
            ?: session.engine.incomingFromId
            ?: ""
        val peerName = request.extras?.getString("peer_name") ?: session.memberForDisplay(peerId)?.name ?: "子ども"
        val connection = MimamoriConnection(peerName, id, session).apply {
            setAddress(request.address ?: Uri.fromParts(PhoneAccount.SCHEME_SIP, peerId, null), TelecomManager.PRESENTATION_ALLOWED)
            setRinging()
        }
        TelecomHelper.activeConnection = connection
        return connection
    }
}

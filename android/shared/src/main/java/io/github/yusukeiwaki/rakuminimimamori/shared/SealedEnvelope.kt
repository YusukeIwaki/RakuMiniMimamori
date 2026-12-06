package io.github.yusukeiwaki.rakuminimimamori.shared

import org.json.JSONObject

/**
 * 署名付き・暗号化済みの合図 (offer/answer/ICE、設定、メンテナンス要求、位置) の共通形式。
 * payload = {v, kind, callId?, seq, ts, body} を送信者の鍵で署名し、
 * {from, payload, sig} を相手の公開鍵で HPKE 封緘する。AAD は kind。
 * サーバーはこの文字列を読めず、すり替えると署名検証で落ちる (設計書 6章)。
 */
object SealedEnvelope {
    data class Opened(val fromId: String, val kind: String, val callId: String?, val seq: Long, val ts: Long, val body: JSONObject)

    fun sealSigned(
        identity: Identity,
        fromId: String,
        recipientEncPubB64: String,
        kind: String,
        callId: String?,
        seq: Long,
        body: JSONObject,
        now: Long = System.currentTimeMillis(),
    ): String {
        val payload = JSONObject()
            .put("v", 1)
            .put("kind", kind)
            .put("callId", callId ?: JSONObject.NULL)
            .put("seq", seq)
            .put("ts", now)
            .put("body", body)
            .toString()
        val envelope = JSONObject()
            .put("from", fromId)
            .put("payload", payload)
            .put("sig", B64.encode(identity.sign(payload.toByteArray())))
            .toString()
        return identity.sealTo(recipientEncPubB64, kind, envelope.toByteArray())
    }

    /** 復号し、信頼済み鍵での署名検証と再送チェックを通ったものだけ返す。失敗時は例外。 */
    fun openSigned(
        identity: Identity,
        sealed: String,
        expectedKind: String,
        signPubOf: (String) -> String?,
        replayGuard: ReplayGuard,
        now: Long = System.currentTimeMillis(),
    ): Opened {
        val envelope = JSONObject(String(identity.open(expectedKind, sealed)))
        val fromId = envelope.getString("from")
        val payloadText = envelope.getString("payload")
        val signPub = signPubOf(fromId) ?: throw SecurityException("unknown sender: $fromId")
        if (!Identity.verify(signPub, payloadText.toByteArray(), B64.decode(envelope.getString("sig")))) {
            throw SecurityException("signature verification failed for $fromId")
        }
        val payload = JSONObject(payloadText)
        val kind = payload.getString("kind")
        require(kind == expectedKind) { "kind mismatch: $kind != $expectedKind" }
        val callId = payload.optString("callId").takeIf { it.isNotEmpty() && it != "null" }
        val seq = payload.getLong("seq")
        val ts = payload.getLong("ts")
        if (!replayGuard.accept(fromId, kind, callId, seq, ts, now)) {
            throw SecurityException("replay or stale message: kind=$kind seq=$seq")
        }
        return Opened(fromId, kind, callId, seq, ts, payload.getJSONObject("body"))
    }
}

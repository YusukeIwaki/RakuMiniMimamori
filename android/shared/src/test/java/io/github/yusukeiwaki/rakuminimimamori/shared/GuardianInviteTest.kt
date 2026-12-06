package io.github.yusukeiwaki.rakuminimimamori.shared

import org.junit.Assert.*
import org.junit.Test

class GuardianInviteTest {
    private val invite = GuardianInvite("family", "child", "A".repeat(43), "ab".repeat(32))

    @Test fun qrRoundTripsWithCaseSensitiveCode() {
        val variedCode = invite.copy(code = "Aa".repeat(21) + "_")
        assertEquals(variedCode, GuardianInvite.parse(variedCode.toQr()))
    }

    @Test fun rejectsLegacyAndAmbiguousInvitationCodes() {
        assertNull(GuardianInvite.parse("mimamori://pair?code=ABCD2345"))
        assertNull(GuardianInvite.parse(invite.toQr() + "&deviceId=another"))
        assertNull(GuardianInvite.parse(invite.copy(code = "ABCD2345").toQr()))
        assertNull(GuardianInvite.parse(invite.copy(fingerprint = "ab").toQr()))
        assertNull(GuardianInvite.parse(invite.toQr().replace("mimamori://guardian", "https://guardian")))
    }

    @Test fun codeProofBindsTheClaimantAndBothKeys() {
        val proof = PairingMac.compute(invite.code, "parent", "sign", "enc")
        assertTrue(PairingMac.verify(invite.code, "parent", "sign", "enc", proof))
        assertFalse(PairingMac.verify(invite.code, "different", "sign", "enc", proof))
        assertFalse(PairingMac.verify(invite.code, "parent", "sign", "replacement", proof))
        assertFalse(PairingMac.verify(invite.code.lowercase(), "parent", "sign", "enc", proof))
    }
}

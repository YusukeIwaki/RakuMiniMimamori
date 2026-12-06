package io.github.yusukeiwaki.rakuminimimamori

import org.junit.Assert.assertEquals
import org.junit.Test

class GuardianInviteStageTest {
    @Test fun requestDoesNotDisplayQrEvenIfQrExists() {
        assertEquals(GuardianInviteStage.REQUEST, GuardianInviteStage.from("requested", false, false))
        assertEquals(GuardianInviteStage.REQUEST, GuardianInviteStage.from("requested", true, false))
    }

    @Test fun acceptedRequestShowsQrUntilItIsClaimed() {
        assertEquals(GuardianInviteStage.QR, GuardianInviteStage.from("issued", true, false))
        assertEquals(GuardianInviteStage.REVIEW, GuardianInviteStage.from("claimed", true, false))
    }

    @Test fun lostQrAllowsRecoveryButNoApproval() {
        assertEquals(GuardianInviteStage.UNAVAILABLE, GuardianInviteStage.from("issued", false, false))
        assertEquals(GuardianInviteStage.UNAVAILABLE, GuardianInviteStage.from("claimed", false, false))
    }

    @Test fun expiredAndCompletedInvitationsHaveNoScreen() {
        for (phase in listOf("requested", "issued", "claimed")) {
            assertEquals(GuardianInviteStage.NONE, GuardianInviteStage.from(phase, true, true))
        }
        assertEquals(GuardianInviteStage.NONE, GuardianInviteStage.from("approved", true, false))
        assertEquals(GuardianInviteStage.NONE, GuardianInviteStage.from(null, false, false))
    }
}

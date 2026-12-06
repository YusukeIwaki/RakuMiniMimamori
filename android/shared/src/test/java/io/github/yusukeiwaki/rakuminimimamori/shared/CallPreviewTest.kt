package io.github.yusukeiwaki.rakuminimimamori.shared

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallPreviewTest {
    @Test fun previewRequiresAnExplicitRequestAndAnActiveVideoSection() {
        val audio = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        val video = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        assertFalse(CallPreview.isOffered(false, audio + video))
        assertFalse(CallPreview.isOffered(true, audio))
        assertFalse(CallPreview.isOffered(true, audio + video.replace("video 9", "video 0")))
        assertTrue(CallPreview.isOffered(true, audio + video))
    }

    @Test fun childCanSendVideoOnlyWhenTheOfferCanReceiveIt() {
        val video = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        assertTrue(CallPreview.canReceiveVideo(video + "a=recvonly\r\n"))
        assertTrue(CallPreview.canReceiveVideo(video + "a=sendrecv\r\n"))
        assertFalse(CallPreview.canReceiveVideo(video + "a=inactive\r\n"))
        assertFalse(CallPreview.canReceiveVideo(video + "a=sendonly\r\n"))
        assertFalse(CallPreview.canReceiveVideo(video.replace("video 9", "video 0") + "a=recvonly\r\n"))
    }
}

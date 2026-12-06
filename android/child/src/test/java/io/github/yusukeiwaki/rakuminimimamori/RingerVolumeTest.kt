package io.github.yusukeiwaki.rakuminimimamori

import org.junit.Assert.assertEquals
import org.junit.Test

class RingerVolumeTest {
    @Test fun usesTheHighestStepAtOrBelowHalfVolume() {
        assertEquals(0, halfRingerVolume(0))
        assertEquals(3, halfRingerVolume(7))
        assertEquals(4, halfRingerVolume(8))
        assertEquals(5, halfRingerVolume(10))
    }
}

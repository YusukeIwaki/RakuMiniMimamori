package io.github.yusukeiwaki.rakuminimimamori.parent

import org.junit.Assert.*
import org.junit.Test

class ChildDirectoryTest {
    @Test fun updatesBelongOnlyToTheReportedChild() {
        val directory = ChildDirectory()
        val first = ChildStatus(55, false, "kiosk", 80)
        val second = ChildStatus(15, true, "maintenance", 90)
        directory.update("first", first)
        directory.update("second", second)
        assertFalse(directory.update("second", second.copy(lastSeen = 79)))
        assertEquals(first, directory.status("first"))
        assertEquals(second, directory.status("second"))
    }

    @Test fun newlyLimitedAccessDropsPreviouslyCachedStatus() {
        val directory = ChildDirectory()
        val status = ChildStatus(90, false, "kiosk", 20)
        directory.update("first", status)
        directory.update("second", status)
        directory.updateAccess(setOf("second"))
        assertFalse(directory.update("first", status.copy(lastSeen = 30)))
        assertNull(directory.status("first"))
        assertEquals(status, directory.status("second"))
        directory.updateAccess(emptySet())
        assertNull(directory.status("second"))
    }

    @Test fun configKeysDoNotShareStateOrCollisionWithLegacyStorage() {
        assertNotEquals(ChildConfigKeys.mirror("first"), ChildConfigKeys.mirror("second"))
        assertNotEquals("device_config_mirror", ChildConfigKeys.mirror(""))
    }
}

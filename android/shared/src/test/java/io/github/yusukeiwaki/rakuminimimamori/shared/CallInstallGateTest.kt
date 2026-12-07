package io.github.yusukeiwaki.rakuminimimamori.shared

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CallInstallGateTest {
    @Test
    fun waitsForInFlightCallSetupBeforeDecidingWhetherToCommit() {
        runBlocking {
            val gate = CallInstallGate()
            var ringing = false
            val attempt = gate.callMutex.withLock {
                async(start = CoroutineStart.UNDISPATCHED) {
                    gate.commitWhenIdle(3, { ringing }) { error("A ringing call must not be interrupted") }
                }.also {
                    assertFalse(it.isCompleted)
                    ringing = true
                }
            }
            assertFalse(attempt.await())
            ringing = false
            assertTrue(gate.commitWhenIdle(3, { ringing }) {})
        }
    }

    @Test
    fun failedInstallerCommitReleasesReservation() {
        val gate = CallInstallGate()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { gate.commitWhenIdle(1, { false }) { error("install failed") } }
        }
        assertFalse(gate.isInstalling)
    }

    @Test
    fun waitsForCallToEndThenPreventsOverlappingInstallations() {
        val gate = CallInstallGate()
        assertFalse(gate.reserve(1, hasCall = true))
        assertFalse(gate.isInstalling)
        assertTrue(gate.reserve(1, hasCall = false))
        assertFalse(gate.reserve(2, hasCall = false))
        gate.release(2)
        assertTrue(gate.isInstalling)
        gate.release(1)
        assertFalse(gate.isInstalling)
        assertTrue(gate.reserve(2, hasCall = false))
    }
}

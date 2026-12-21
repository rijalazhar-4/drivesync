package dev.drivesync.app.protocol

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingManagerTest {
    private val androidDer = "android-der".toByteArray()
    private val windowsDer = "windows-der".toByteArray()
    private val req = PairRequest(deviceUuid = "win-uuid", deviceName = "Win-PC", pin = "000000")

    @Test
    fun knownPcCanPairAgainButUnknownPcCannotOpenDrive() {
        fun first(op: Int) = Frame(flags = 0, opcode = op, reqId = 1L, status = 0, payload = byteArrayOf())
        assertEquals(ConnectionMode.PAIR, connectionMode(true, first(Opcode.PAIR_REQUEST)))
        assertEquals(ConnectionMode.PAIR, connectionMode(false, first(Opcode.PAIR_REQUEST)))
        assertEquals(ConnectionMode.REJECT, connectionMode(false, first(Opcode.HELLO)))
        assertEquals(ConnectionMode.REJECT, connectionMode(true, first(Opcode.WRITE)))
        assertEquals(ConnectionMode.AUTHENTICATED, connectionMode(true, first(Opcode.HELLO)))
    }

    @Test
    fun locksAfterThreeWrongPins() = runBlocking {
        var now = 1000L
        val pm = PairingManager { now }
        val session = pm.startPairingWindow(180_000L)
        val wrongPin = if (session.pin == "000000") "111111" else "000000"

        val r1 = pm.handlePairRequest(req.copy(pin = wrongPin), androidDer, windowsDer, "fp")
        assertEquals(PairOutcome.Failed("invalid_pin", 2), r1)
        assertTrue(pm.isPairingOpen())

        val r2 = pm.handlePairRequest(req.copy(pin = wrongPin), androidDer, windowsDer, "fp")
        assertEquals(PairOutcome.Failed("invalid_pin", 1), r2)
        assertTrue(pm.isPairingOpen())

        val r3 = pm.handlePairRequest(req.copy(pin = wrongPin), androidDer, windowsDer, "fp")
        assertEquals(PairOutcome.Failed("locked", 0), r3)
        assertFalse(pm.isPairingOpen())
    }

    @Test
    fun expiredWindowRejectsPairing() = runBlocking {
        var now = 1000L
        val pm = PairingManager { now }
        val session = pm.startPairingWindow(10_000L)
        now += 10_000L
        assertFalse(pm.isPairingOpen())
        val res = pm.handlePairRequest(req.copy(pin = session.pin!!), androidDer, windowsDer, "fp")
        assertEquals(PairOutcome.Failed("pairing_closed"), res)
    }

    @Test
    fun confirmAndRejectFlow() = runBlocking {
        val pm = PairingManager()
        val session = pm.startPairingWindow(180_000L)
        val pin = session.pin!!

        // Reject first
        val deferredReject = async {
            pm.handlePairRequest(req.copy(pin = pin), androidDer, windowsDer, "fp")
        }
        delay(30)
        pm.confirmPendingPairing(false)
        assertEquals(PairOutcome.Failed("rejected"), deferredReject.await())

        // Accept second
        val deferredAccept = async {
            pm.handlePairRequest(req.copy(pin = pin), androidDer, windowsDer, "fp")
        }
        delay(30)
        pm.confirmPendingPairing(true)
        val expectedSas = SasCalculator.compute(androidDer, windowsDer, pin)
        assertEquals(PairOutcome.Accepted(expectedSas), deferredAccept.await())
        assertFalse(pm.isPairingOpen())
    }
}

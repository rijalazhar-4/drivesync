package dev.drivesync.app.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.security.SecureRandom

data class PendingPairConfirmation(
    val deviceUuid: String,
    val deviceName: String,
    val sas: String,
    val windowsCertSha256: String,
)

data class PairingWindowState(
    val active: Boolean = false,
    val pin: String? = null,
    val expiresAtMs: Long = 0L,
    val pending: PendingPairConfirmation? = null,
)

sealed class PairOutcome {
    data class Accepted(val sas: String) : PairOutcome()
    data class Failed(val reason: String, val attemptsLeft: Int? = null) : PairOutcome()
}

class PairingManager(
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private var activePin: String? = null
    private var expiresAtMs: Long = 0L
    private var failedAttempts: Int = 0
    private var pendingDeferred: CompletableDeferred<Boolean>? = null

    private val _state = MutableStateFlow(PairingWindowState())
    val state: StateFlow<PairingWindowState> = _state.asStateFlow()

    fun startPairingWindow(durationMs: Long = DEFAULT_WINDOW_MS): PairingWindowState = synchronized(lock) {
        pendingDeferred?.complete(false)
        pendingDeferred = null
        val pin = random.nextInt(1_000_000).toString().padStart(6, '0')
        activePin = pin
        expiresAtMs = clockMs() + durationMs
        failedAttempts = 0
        PairingWindowState(active = true, pin = pin, expiresAtMs = expiresAtMs, pending = null).also {
            _state.value = it
        }
    }

    fun cancelPairingWindow() = synchronized(lock) {
        pendingDeferred?.complete(false)
        pendingDeferred = null
        activePin = null
        expiresAtMs = 0L
        failedAttempts = 0
        _state.value = PairingWindowState()
    }

    fun isPairingOpen(): Boolean = synchronized(lock) {
        val pin = activePin ?: return false
        if (pin.isEmpty() || clockMs() >= expiresAtMs) {
            closeLocked()
            return false
        }
        failedAttempts < MAX_ATTEMPTS
    }

    fun confirmPendingPairing(accept: Boolean) = synchronized(lock) {
        pendingDeferred?.complete(accept)
    }

    suspend fun handlePairRequest(
        req: PairRequest,
        androidCertDer: ByteArray,
        windowsCertDer: ByteArray,
        windowsFingerprint: String,
    ): PairOutcome {
        val deferred: CompletableDeferred<Boolean>
        val remainingMs: Long
        val sas: String

        synchronized(lock) {
            val expectedPin = activePin
            val now = clockMs()
            if (expectedPin == null || now >= expiresAtMs) {
                closeLocked()
                return PairOutcome.Failed("pairing_closed")
            }

            val pinOk = MessageDigest.isEqual(
                expectedPin.toByteArray(Charsets.UTF_8),
                req.pin.toByteArray(Charsets.UTF_8),
            )
            if (!pinOk) {
                failedAttempts++
                val left = (MAX_ATTEMPTS - failedAttempts).coerceAtLeast(0)
                if (left == 0) {
                    closeLocked()
                    return PairOutcome.Failed("locked", attemptsLeft = 0)
                }
                return PairOutcome.Failed("invalid_pin", attemptsLeft = left)
            }

            sas = SasCalculator.compute(androidCertDer, windowsCertDer, req.pin)
            remainingMs = (expiresAtMs - now).coerceAtLeast(1L)
            deferred = CompletableDeferred()
            pendingDeferred?.complete(false)
            pendingDeferred = deferred
            _state.value = PairingWindowState(
                active = true,
                pin = expectedPin,
                expiresAtMs = expiresAtMs,
                pending = PendingPairConfirmation(
                    deviceUuid = req.deviceUuid,
                    deviceName = req.deviceName,
                    sas = sas,
                    windowsCertSha256 = windowsFingerprint,
                ),
            )
        }

        val accepted = withTimeoutOrNull(remainingMs) { deferred.await() }
        synchronized(lock) {
            if (pendingDeferred !== deferred) return PairOutcome.Failed("rejected")
            pendingDeferred = null
            when (accepted) {
                true -> {
                    closeLocked()
                    return PairOutcome.Accepted(sas)
                }
                false -> {
                    _state.value = _state.value.copy(pending = null)
                    return PairOutcome.Failed("rejected")
                }
                null -> {
                    closeLocked()
                    return PairOutcome.Failed("timeout")
                }
            }
        }
    }

    private fun closeLocked() {
        pendingDeferred?.complete(false)
        activePin = null
        expiresAtMs = 0L
        failedAttempts = 0
        pendingDeferred = null
        _state.value = PairingWindowState()
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 180_000L
        const val MAX_ATTEMPTS = 3
    }
}

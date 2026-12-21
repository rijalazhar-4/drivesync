package dev.drivesync.app.protocol

import android.content.Context
import dev.drivesync.app.BuildConfig
import dev.drivesync.app.clipboard.ClipboardBridge
import dev.drivesync.app.clipboard.ClipboardSession

import dev.drivesync.app.config.AppConfig
import dev.drivesync.app.config.TrustedPeer
import dev.drivesync.app.storage.SessionHandles
import dev.drivesync.app.storage.StorageEngine
import dev.drivesync.app.storage.VfsException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class DeviceTelemetry(
    val batteryPct: Int,
    val isCharging: Boolean,
    val storageTotal: Long,
    val storageAvailable: Long,
)

internal enum class ConnectionMode { PAIR, AUTHENTICATED, REJECT }

internal fun connectionMode(trusted: Boolean, first: Frame): ConnectionMode = when {
    first.flags != 0 -> ConnectionMode.REJECT
    first.opcode == Opcode.PAIR_REQUEST -> ConnectionMode.PAIR
    trusted && first.opcode == Opcode.HELLO -> ConnectionMode.AUTHENTICATED
    else -> ConnectionMode.REJECT
}

class DriveSyncServer(
    private val context: Context,
    private val config: AppConfig,
    private val identity: IdentityStore,
    private val pairingManager: PairingManager,
    private val storageEngine: StorageEngine,
    private val telemetryProvider: () -> DeviceTelemetry,
    private val onTransferActivity: () -> Unit,
    private val onConnectedClientsChanged: (List<String>) -> Unit,
) {
    private var serverSocket: SSLServerSocket? = null
    private var acceptJob: Job? = null
    private val activeSessions = ConcurrentHashMap<String, ClientSession>()

    val totalReadBytes = AtomicLong(0)
    val totalWriteBytes = AtomicLong(0)

    private class ClientSession(
        val fingerprint: String,
        val deviceName: String,
        val socket: SSLSocket,
        val out: BufferedOutputStream,
        val writeMutex: Mutex = Mutex(),
    ) {
        suspend fun sendFrame(frame: Frame) {
            val bytes = FrameCodec.encodeFrame(frame)
            writeMutex.withLock {
                out.write(bytes)
                out.flush()
            }
        }
    }

    fun start(scope: CoroutineScope, port: Int) {
        stop()
        val sslContext = buildSslContext()
        val ss = (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            needClientAuth = true
            enabledProtocols = arrayOf("TLSv1.3")
            bind(InetSocketAddress(port))
        }
        serverSocket = ss

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !ss.isClosed) {
                val client = try {
                    ss.accept() as SSLSocket
                } catch (_: Exception) {
                    break
                }
                launch(Dispatchers.IO) { handleConnection(this, client) }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (session in activeSessions.values) {
            runCatching { session.socket.close() }
        }
        activeSessions.clear()
        onConnectedClientsChanged(emptyList())
    }

    fun disconnectPeer(certSha256: String) {
        activeSessions.remove(certSha256.lowercase())?.let {
            runCatching { it.socket.close() }
            notifyClientsChanged()
        }
    }

    suspend fun broadcastEvent(event: EventPushPayload) {
        val payload = ProtocolJson.encodeToString(event).toByteArray(Charsets.UTF_8)
        val frame = Frame(
            flags = FrameCodec.FLAG_SERVER_PUSH,
            opcode = Opcode.EVENT_PUSH,
            reqId = 0L,
            status = StatusCode.OK,
            payload = payload,
        )
        for (session in activeSessions.values) {
            runCatching { session.sendFrame(frame) }
        }
    }

    private fun buildSslContext(): SSLContext {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw CertificateException("Missing client cert")
                val fp = sha256Hex(cert.encoded)
                if (!config.isTrustedPeer(fp) && !pairingManager.isPairingOpen()) {
                    throw CertificateException("Untrusted peer and pairing window closed")
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = runCatching { SSLContext.getInstance("TLSv1.3") }
            .getOrElse { SSLContext.getInstance("TLS") }
        ctx.init(identity.keyManagerFactory().keyManagers, arrayOf<TrustManager>(trustManager), SecureRandom())
        return ctx
    }

    private suspend fun handleConnection(scope: CoroutineScope, socket: SSLSocket) {
        val handles = SessionHandles()
        val clipboard = ClipboardSession(
            { ClipboardBridge.canSend(context) },
            { ClipboardBridge.canReceive(context) },
            { ClipboardBridge.receive(context, it) },
        )
        var registeredFp: String? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 15_000
            socket.startHandshake()

            val peerCert = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                ?: return
            val peerDer = peerCert.encoded
            val peerFp = sha256Hex(peerDer)
            val trusted = config.getTrustedPeer(peerFp)

            val input = BufferedInputStream(socket.inputStream, 65_536)
            val output = BufferedOutputStream(socket.outputStream, 65_536)

            socket.soTimeout = if (trusted == null) PAIRING_READ_TIMEOUT_MS else AUTH_READ_TIMEOUT_MS
            val first = FrameCodec.readFrame(input) ?: return
            when (connectionMode(trusted != null, first)) {
                ConnectionMode.PAIR -> return handlePairingOnlySession(socket, input, output, peerDer, peerFp, first)
                ConnectionMode.REJECT -> return
                ConnectionMode.AUTHENTICATED -> Unit
            }
            val current = config.getTrustedPeer(peerFp) ?: return
            val hello = dispatchAuthenticated(first, handles)
            if (hello.status != StatusCode.OK) return
            val session = ClientSession(peerFp, current.name, socket, output)
            activeSessions.put(peerFp, session)?.let { old -> runCatching { old.socket.close() } }
            registeredFp = peerFp
            if (!config.isTrustedPeer(peerFp)) return
            ClipboardBridge.attach(clipboard)
            notifyClientsChanged()

            session.sendFrame(hello)
            val semaphore = Semaphore(MAX_IN_FLIGHT)
            while (!socket.isClosed) {
                val frame = FrameCodec.readFrame(input) ?: break
                if ((frame.flags and FrameCodec.FLAG_RESPONSE) != 0) continue

                semaphore.acquire()
                scope.launch(Dispatchers.IO) {
                    try {
                        if (socket.isClosed) return@launch
                        val response = if (frame.opcode == Opcode.CLIPBOARD_SEND) {
                            try {
                                okBytes(frame, clipboard.exchange(frame.payload))
                            } catch (_: SecurityException) {
                                errorFrame(frame, StatusCode.ACCESS_DENIED, null)
                            } catch (_: Exception) {
                                errorFrame(frame, StatusCode.IO_ERROR, null)
                            }
                        } else dispatchAuthenticated(frame, handles)
                        session.sendFrame(response)
                    } catch (_: Exception) {
                        runCatching { socket.close() }
                    } finally {
                        semaphore.release()
                    }
                }
            }
        } catch (_: Exception) {
            // Connection closed, timed out, or failed TLS/protocol validation.
        } finally {
            ClipboardBridge.detach(clipboard)
            handles.closeAll()
            if (registeredFp != null) {
                activeSessions[registeredFp]?.let { if (it.socket === socket) activeSessions.remove(registeredFp, it) }
                notifyClientsChanged()
            }
            runCatching { socket.close() }
        }
    }

    private suspend fun handlePairingOnlySession(
        socket: SSLSocket,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        peerDer: ByteArray,
        peerFp: String,
        first: Frame,
    ) {
        var frame = first
        socket.soTimeout = PAIRING_READ_TIMEOUT_MS
        while (!socket.isClosed) {
            // Pairing-Only connections strictly allow PAIR_REQUEST only.
            if (frame.flags != 0 || frame.opcode != Opcode.PAIR_REQUEST) {
                return
            }
            val req = ProtocolJson.decodeFromString<PairRequest>(frame.payload.toString(Charsets.UTF_8))
            val outcome = pairingManager.handlePairRequest(req, identity.certDer, peerDer, peerFp)
            val reply = when (outcome) {
                is PairOutcome.Accepted -> {
                    config.addTrustedPeer(
                        TrustedPeer(
                            uuid = req.deviceUuid,
                            name = req.deviceName,
                            certSha256 = peerFp,
                            pairedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    val body = ProtocolJson.encodeToString(
                        PairSuccessResponse(
                            deviceUuid = config.deviceUuid,
                            deviceName = config.deviceName,
                            sas = outcome.sas,
                        ),
                    ).toByteArray(Charsets.UTF_8)
                    Frame(flags = FrameCodec.FLAG_RESPONSE, opcode = Opcode.PAIR_REQUEST, reqId = frame.reqId, status = StatusCode.OK, payload = body)
                }
                is PairOutcome.Failed -> {
                    val body = ProtocolJson.encodeToString(
                        PairErrorResponse(reason = outcome.reason, attemptsLeft = outcome.attemptsLeft),
                    ).toByteArray(Charsets.UTF_8)
                    Frame(flags = FrameCodec.FLAG_RESPONSE, opcode = Opcode.PAIR_REQUEST, reqId = frame.reqId, status = StatusCode.ACCESS_DENIED, payload = body)
                }
            }
            output.write(FrameCodec.encodeFrame(reply))
            output.flush()
            if (outcome is PairOutcome.Accepted || (outcome is PairOutcome.Failed && outcome.reason != "invalid_pin")) {
                return
            }
            frame = FrameCodec.readFrame(input) ?: return
        }
    }

    private fun dispatchAuthenticated(frame: Frame, handles: SessionHandles): Frame {
        return try {
            when (frame.opcode) {
                Opcode.HELLO -> {
                    ProtocolJson.decodeFromString<HelloRequest>(frame.payload.toString(Charsets.UTF_8))
                    val t = telemetryProvider()
                    val res = HelloResponse(
                        protocolVersion = FrameCodec.PROTOCOL_VERSION,
                        deviceUuid = config.deviceUuid,
                        deviceName = config.deviceName,
                        appVersion = BuildConfig.VERSION_NAME,
                        readonly = config.readOnly,
                        capabilities = listOf("vfs_v1", "staged_close_v1", "clipboard_v1"),
                        batteryPct = t.batteryPct,
                        isCharging = t.isCharging,
                        storageTotal = t.storageTotal,
                        storageAvailable = t.storageAvailable,
                    )
                    okJson(frame, ProtocolJson.encodeToString(res))
                }
                Opcode.PING -> okEmpty(frame)
                Opcode.STATFS -> okJson(frame, ProtocolJson.encodeToString(storageEngine.statFs()))
                Opcode.STAT -> {
                    val req = ProtocolJson.decodeFromString<StatRequest>(frame.payload.toString(Charsets.UTF_8))
                    okJson(frame, ProtocolJson.encodeToString(storageEngine.stat(req.path, handles)))
                }
                Opcode.READDIR -> {
                    val req = ProtocolJson.decodeFromString<ReadDirRequest>(frame.payload.toString(Charsets.UTF_8))
                    okJson(frame, ProtocolJson.encodeToString(storageEngine.readDir(req.path, req.cursor, req.limit)))
                }
                Opcode.OPEN -> {
                    val req = ProtocolJson.decodeFromString<OpenRequest>(frame.payload.toString(Charsets.UTF_8))
                    okJson(frame, ProtocolJson.encodeToString(storageEngine.open(handles, req)))
                }
                Opcode.CLOSE -> {
                    val req = ProtocolJson.decodeFromString<CloseRequest>(frame.payload.toString(Charsets.UTF_8))
                    storageEngine.close(handles, req.handleId, req.abort)
                    okEmpty(frame)
                }
                Opcode.READ -> {
                    val req = BinaryPayloads.parseReadRequest(frame.payload)
                    val bytes = storageEngine.read(handles, req.handleId, req.offset, req.length)
                    if (bytes.isNotEmpty()) {
                        totalReadBytes.addAndGet(bytes.size.toLong())
                        onTransferActivity()
                    }
                    Frame(flags = FrameCodec.FLAG_RESPONSE, opcode = frame.opcode, reqId = frame.reqId, status = StatusCode.OK, payload = bytes)
                }
                Opcode.WRITE -> {
                    val req = BinaryPayloads.parseWriteRequest(frame.payload)
                    val written = storageEngine.write(handles, req.handleId, req.offset, req.data)
                    if (written > 0) {
                        totalWriteBytes.addAndGet(written.toLong())
                        onTransferActivity()
                    }
                    Frame(
                        flags = FrameCodec.FLAG_RESPONSE,
                        opcode = frame.opcode,
                        reqId = frame.reqId,
                        status = StatusCode.OK,
                        payload = BinaryPayloads.encodeWriteResponse(written),
                    )
                }
                Opcode.TRUNCATE -> {
                    val req = ProtocolJson.decodeFromString<TruncateRequest>(frame.payload.toString(Charsets.UTF_8))
                    storageEngine.truncate(handles, req)
                    okEmpty(frame)
                }
                Opcode.MKDIR -> {
                    val req = ProtocolJson.decodeFromString<MkdirRequest>(frame.payload.toString(Charsets.UTF_8))
                    okJson(frame, ProtocolJson.encodeToString(storageEngine.mkdir(req.path)))
                }
                Opcode.DELETE -> {
                    val req = ProtocolJson.decodeFromString<DeleteRequest>(frame.payload.toString(Charsets.UTF_8))
                    storageEngine.delete(req.path, req.recursive)
                    okEmpty(frame)
                }
                Opcode.RENAME -> {
                    val req = ProtocolJson.decodeFromString<RenameRequest>(frame.payload.toString(Charsets.UTF_8))
                    storageEngine.rename(req.from, req.to, req.replaceIfExists)
                    okEmpty(frame)
                }
                Opcode.SET_TIMES -> {
                    val req = ProtocolJson.decodeFromString<SetTimesRequest>(frame.payload.toString(Charsets.UTF_8))
                    storageEngine.setTimes(req.path, req.mtimeMs, req.atimeMs, handles)
                    okEmpty(frame)
                }
                Opcode.FLUSH -> {
                    val req = ProtocolJson.decodeFromString<FlushRequest>(frame.payload.toString(Charsets.UTF_8))
                    storageEngine.flush(handles, req.handleId)
                    okEmpty(frame)
                }
                else -> errorFrame(frame, StatusCode.IO_ERROR, "Unsupported opcode 0x${frame.opcode.toString(16)}")
            }
        } catch (e: VfsException) {
            errorFrame(frame, e.statusCode, e.message)
        } catch (e: Exception) {
            errorFrame(frame, StatusCode.IO_ERROR, e.message)
        }
    }

    private fun okEmpty(req: Frame) = Frame(
        flags = FrameCodec.FLAG_RESPONSE,
        opcode = req.opcode,
        reqId = req.reqId,
        status = StatusCode.OK,
    )

    private fun okBytes(req: Frame, bytes: ByteArray) = Frame(
        flags = FrameCodec.FLAG_RESPONSE, opcode = req.opcode, reqId = req.reqId,
        status = StatusCode.OK, payload = bytes,
    )

    private fun okJson(req: Frame, json: String) = Frame(
        flags = FrameCodec.FLAG_RESPONSE,
        opcode = req.opcode,
        reqId = req.reqId,
        status = StatusCode.OK,
        payload = json.toByteArray(Charsets.UTF_8),
    )

    private fun errorFrame(req: Frame, status: Int, message: String?) = Frame(
        flags = FrameCodec.FLAG_RESPONSE,
        opcode = req.opcode,
        reqId = req.reqId,
        status = status,
        payload = message?.let {
            ProtocolJson.encodeToString(ErrorMessagePayload(it)).toByteArray(Charsets.UTF_8)
        } ?: ByteArray(0),
    )

    private fun notifyClientsChanged() {
        onConnectedClientsChanged(activeSessions.values.map { it.deviceName }.distinct())
    }

    companion object {
        private const val MAX_IN_FLIGHT = 32
        private const val AUTH_READ_TIMEOUT_MS = 20_000
        private const val PAIRING_READ_TIMEOUT_MS = 190_000
    }
}

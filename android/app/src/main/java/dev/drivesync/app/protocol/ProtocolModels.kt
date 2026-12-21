package dev.drivesync.app.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

val ProtocolJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
data class HelloRequest(
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("device_uuid") val deviceUuid: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("app_version") val appVersion: String,
    @SerialName("client_readonly") val clientReadOnly: Boolean = false,
)

@Serializable
data class HelloResponse(
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("device_uuid") val deviceUuid: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("app_version") val appVersion: String,
    val readonly: Boolean,
    val capabilities: List<String>,
    @SerialName("battery_pct") val batteryPct: Int,
    @SerialName("is_charging") val isCharging: Boolean,
    @SerialName("storage_total") val storageTotal: Long,
    @SerialName("storage_available") val storageAvailable: Long,
)

@Serializable
data class PairRequest(
    @SerialName("device_uuid") val deviceUuid: String,
    @SerialName("device_name") val deviceName: String,
    val pin: String,
)

@Serializable
data class PairSuccessResponse(
    @SerialName("device_uuid") val deviceUuid: String,
    @SerialName("device_name") val deviceName: String,
    val sas: String,
)

@Serializable
data class PairErrorResponse(
    val reason: String,
    @SerialName("attempts_left") val attemptsLeft: Int? = null,
)

@Serializable
data class StatFsResponse(
    @SerialName("total_bytes") val totalBytes: Long,
    @SerialName("available_bytes") val availableBytes: Long,
    @SerialName("used_bytes") val usedBytes: Long,
)

@Serializable
data class StatRequest(
    val path: String,
)

@Serializable
data class FileMeta(
    val name: String,
    val size: Long,
    @SerialName("allocation_size") val allocationSize: Long,
    @SerialName("is_dir") val isDir: Boolean,
    @SerialName("mtime_ms") val mtimeMs: Long,
    @SerialName("ctime_ms") val ctimeMs: Long,
    @SerialName("atime_ms") val atimeMs: Long,
    val readonly: Boolean,
)

@Serializable
data class ReadDirRequest(
    val path: String,
    val cursor: Int = 0,
    val limit: Int = 1000,
)

@Serializable
data class ReadDirResponse(
    val entries: List<FileMeta>,
    @SerialName("has_more") val hasMore: Boolean,
    @SerialName("next_cursor") val nextCursor: Int,
)

@Serializable
data class OpenRequest(
    val path: String,
    val read: Boolean = true,
    val write: Boolean = false,
    val create: Boolean = false,
    @SerialName("create_new") val createNew: Boolean = false,
    val truncate: Boolean = false,
)

@Serializable
data class OpenResponse(
    @SerialName("handle_id") val handleId: Long,
    val meta: FileMeta,
)

@Serializable
data class CloseRequest(
    val abort: Boolean = false,
    @SerialName("handle_id") val handleId: Long,
)

@Serializable
data class TruncateRequest(
    @SerialName("handle_id") val handleId: Long? = null,
    val path: String? = null,
    @SerialName("new_size") val newSize: Long,
)

@Serializable
data class MkdirRequest(
    val path: String,
)

@Serializable
data class DeleteRequest(
    val path: String,
    val recursive: Boolean = false,
)

@Serializable
data class RenameRequest(
    val from: String,
    val to: String,
    @SerialName("replace_if_exists") val replaceIfExists: Boolean = false,
)

@Serializable
data class SetTimesRequest(
    val path: String,
    @SerialName("mtime_ms") val mtimeMs: Long? = null,
    @SerialName("atime_ms") val atimeMs: Long? = null,
)

@Serializable
data class FlushRequest(
    @SerialName("handle_id") val handleId: Long,
)

@Serializable
data class EventPushPayload(
    val event: String,
    @SerialName("battery_pct") val batteryPct: Int? = null,
    @SerialName("is_charging") val isCharging: Boolean? = null,
    @SerialName("storage_total") val storageTotal: Long? = null,
    @SerialName("storage_available") val storageAvailable: Long? = null,
    val readonly: Boolean? = null,
)

@Serializable
data class ErrorMessagePayload(
    val message: String,
)

data class ReadBinaryRequest(
    val handleId: Long,
    val offset: Long,
    val length: Int,
)

class WriteBinaryRequest(
    val handleId: Long,
    val offset: Long,
    val data: ByteArray,
)

object BinaryPayloads {
    fun parseReadRequest(payload: ByteArray): ReadBinaryRequest {
        if (payload.size != 16) throw ProtocolException("invalid_read_payload")
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val handleId = buf.int.toLong() and 0xFFFF_FFFFL
        val offset = buf.long
        val length = buf.int.toLong() and 0xFFFF_FFFFL
        if (offset < 0 || length > FrameCodec.MAX_PAYLOAD_LEN.toLong()) {
            throw ProtocolException("invalid_read_bounds")
        }
        return ReadBinaryRequest(handleId, offset, length.toInt())
    }

    fun parseWriteRequest(payload: ByteArray): WriteBinaryRequest {
        if (payload.size < 12) throw ProtocolException("invalid_write_payload")
        val buf = ByteBuffer.wrap(payload, 0, 12).order(ByteOrder.BIG_ENDIAN)
        val handleId = buf.int.toLong() and 0xFFFF_FFFFL
        val offset = buf.long
        if (offset < 0) throw ProtocolException("invalid_write_offset")
        val data = payload.copyOfRange(12, payload.size)
        return WriteBinaryRequest(handleId, offset, data)
    }

    fun encodeWriteResponse(bytesWritten: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(bytesWritten).array()
}

object SasCalculator {
    fun compute(androidCertDer: ByteArray, windowsCertDer: ByteArray, pin: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(androidCertDer)
        md.update(windowsCertDer)
        md.update(pin.toByteArray(Charsets.UTF_8))
        val d = md.digest()
        // Unsigned 32-bit BE via Long masking to avoid JVM signed Int overflow.
        val num = ((d[0].toLong() and 0xFF) shl 24) or
            ((d[1].toLong() and 0xFF) shl 16) or
            ((d[2].toLong() and 0xFF) shl 8) or
            (d[3].toLong() and 0xFF)
        return (num % 1_000_000L).toString().padStart(6, '0')
    }
}

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        sb.append(String.format("%02x", b))
    }
    return sb.toString()
}

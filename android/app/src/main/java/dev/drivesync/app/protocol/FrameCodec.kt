package dev.drivesync.app.protocol

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Opcode {
    const val HELLO = 0x0001
    const val PING = 0x0002
    const val PAIR_REQUEST = 0x0003
    const val STATFS = 0x0101
    const val STAT = 0x0102
    const val READDIR = 0x0103
    const val OPEN = 0x0104
    const val CLOSE = 0x0105
    const val READ = 0x0106
    const val WRITE = 0x0107
    const val TRUNCATE = 0x0108
    const val MKDIR = 0x0109
    const val DELETE = 0x010A
    const val RENAME = 0x010B
    const val SET_TIMES = 0x010C
    const val FLUSH = 0x010D
    const val EVENT_PUSH = 0x0301
    const val CLIPBOARD_SEND = 0x0302
}

object StatusCode {
    const val OK = 0
    const val NOT_FOUND = 1
    const val ALREADY_EXISTS = 2
    const val ACCESS_DENIED = 3
    const val NOT_EMPTY = 4
    const val IS_DIRECTORY = 5
    const val NOT_DIRECTORY = 6
    const val NO_SPACE = 7
    const val READ_ONLY = 8
    const val INVALID_HANDLE = 9
    const val IO_ERROR = 10
}

class ProtocolException(val reason: String, message: String = reason) : Exception(message)

class Frame(
    val version: Int = FrameCodec.PROTOCOL_VERSION,
    val flags: Int,
    val opcode: Int,
    val reqId: Long,
    val status: Int = StatusCode.OK,
    val payload: ByteArray = ByteArray(0),
)

object FrameCodec {
    const val MAGIC_0: Byte = 0x44 // 'D'
    const val MAGIC_1: Byte = 0x53 // 'S'
    const val PROTOCOL_VERSION = 1
    const val HEADER_SIZE = 16
    const val MAX_PAYLOAD_LEN = 4_194_304 // 4 MiB

    const val FLAG_REQUEST = 0x00
    const val FLAG_RESPONSE = 0x01
    const val FLAG_SERVER_PUSH = 0x02
    const val FLAG_RESERVED_MASK = 0xFC

    fun encodeFrame(frame: Frame): ByteArray {
        if (frame.payload.size > MAX_PAYLOAD_LEN) {
            throw ProtocolException("payload_too_large")
        }
        val out = ByteArray(HEADER_SIZE + frame.payload.size)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        buf.put(MAGIC_0)
        buf.put(MAGIC_1)
        buf.put(frame.version.toByte())
        buf.put(frame.flags.toByte())
        buf.putShort(frame.opcode.toShort())
        buf.putInt(frame.reqId.toInt())
        buf.putShort(frame.status.toShort())
        buf.putInt(frame.payload.size)
        if (frame.payload.isNotEmpty()) {
            buf.put(frame.payload)
        }
        return out
    }

    /** Returns null on clean EOF before first header byte. */
    fun readFrame(input: InputStream): Frame? {
        val first = input.read()
        if (first == -1) return null

        val header = ByteArray(HEADER_SIZE)
        header[0] = first.toByte()
        readExact(input, header, 1, HEADER_SIZE - 1)

        if (header[0] != MAGIC_0 || header[1] != MAGIC_1) {
            throw ProtocolException("bad_magic")
        }
        val version = header[2].toInt() and 0xFF
        if (version != PROTOCOL_VERSION) {
            throw ProtocolException("unsupported_version")
        }
        val flags = header[3].toInt() and 0xFF
        if ((flags and FLAG_RESERVED_MASK) != 0) {
            throw ProtocolException("unknown_flags")
        }

        val buf = ByteBuffer.wrap(header, 4, 12).order(ByteOrder.BIG_ENDIAN)
        val opcode = buf.short.toInt() and 0xFFFF
        val reqId = buf.int.toLong() and 0xFFFF_FFFFL
        val status = buf.short.toInt() and 0xFFFF
        val payloadLen = buf.int.toLong() and 0xFFFF_FFFFL

        if (payloadLen > MAX_PAYLOAD_LEN.toLong()) {
            throw ProtocolException("payload_too_large")
        }

        val payload = ByteArray(payloadLen.toInt())
        if (payload.isNotEmpty()) {
            readExact(input, payload, 0, payload.size)
        }
        return Frame(
            version = version,
            flags = flags,
            opcode = opcode,
            reqId = reqId,
            status = status,
            payload = payload,
        )
    }

    private fun readExact(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
        var pos = offset
        var remaining = length
        while (remaining > 0) {
            val n = input.read(dest, pos, remaining)
            if (n == -1) throw EOFException("Unexpected EOF while reading frame")
            pos += n
            remaining -= n
        }
    }
}

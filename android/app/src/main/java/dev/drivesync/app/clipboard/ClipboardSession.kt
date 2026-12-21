package dev.drivesync.app.clipboard

import android.os.SystemClock
import java.nio.ByteBuffer

internal const val TEXT = 1
internal const val PNG = 2
internal const val JPEG = 3
internal const val CHUNK = 256 * 1024

internal fun clipboardLimit(kind: Int): Int = when (kind) {
    TEXT -> 1_000_000
    PNG, JPEG -> 10_000_000
    else -> 0
}

internal data class ClipboardItem(val kind: Int, val data: ByteArray)

internal class ClipboardSession(
    private val canSend: () -> Boolean,
    private val canReceive: () -> Boolean,
    private val receive: (ClipboardItem) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Upload(val item: ClipboardItem, var size: Int, var updatedAt: Long)
    private var upload: Upload? = null
    private var lastPoll: Long? = null
    private var queued: ClipboardItem? = null
    private var reading: ClipboardItem? = null
    private var position = 0

    @Synchronized fun accepting(): Boolean =
        canSend() && lastPoll?.let { now() - it <= 3_000 } == true

    @Synchronized fun offer(item: ClipboardItem): Boolean {
        if (!accepting()) return false
        queued = item
        return true
    }

    @Synchronized fun resetOutgoing() {
        queued = null
        reading = null
        lastPoll = null
    }

    @Synchronized fun exchange(payload: ByteArray): ByteArray {
        val source = ByteBuffer.wrap(payload)
        return when (source.get().toInt()) {
            1 -> {
                if (!canReceive()) {
                    upload = null
                    throw SecurityException()
                }
                val kind = source.get().toInt()
                val size = source.int
                val offset = source.int
                val length = source.remaining()
                require(size in 1..clipboardLimit(kind) && length in 1..CHUNK && offset in 0..size - length)
                if (offset == 0) upload = Upload(ClipboardItem(kind, ByteArray(size)), 0, now())
                val pending = requireNotNull(upload)
                require(pending.item.kind == kind && pending.item.data.size == size &&
                    pending.size == offset && now() - pending.updatedAt <= 10_000)
                source.get(pending.item.data, offset, length)
                pending.size += length
                pending.updatedAt = now()
                if (pending.size == size) {
                    upload = null
                    receive(pending.item)
                }
                byteArrayOf()
            }
            2 -> {
                val offset = source.int
                require(!source.hasRemaining())
                val recent = accepting()
                if (!recent) {
                    queued = null
                    reading = null
                }
                lastPoll = now()
                if (!canSend()) return byteArrayOf()
                if (offset == 0) {
                    reading = queued
                    queued = null
                    position = 0
                }
                val current = reading ?: return byteArrayOf()
                require(offset == position)
                val count = minOf(CHUNK, current.data.size - offset)
                position += count
                if (position == current.data.size) reading = null
                ByteBuffer.allocate(9 + count).put(current.kind.toByte()).putInt(current.data.size)
                    .putInt(offset).put(current.data, offset, count).array()
            }
            else -> error("Unsupported clipboard operation")
        }
    }
}

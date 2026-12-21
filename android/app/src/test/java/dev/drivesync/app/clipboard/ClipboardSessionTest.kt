package dev.drivesync.app.clipboard

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ClipboardSessionTest {
    @Test
    fun uploadsOnlyCompleteItemsAndChecksPermissionForEveryChunk() {
        var enabled = true
        val received = mutableListOf<ClipboardItem>()
        val session = ClipboardSession({ true }, { enabled }, { received.add(it) }) { 100 }
        session.exchange(upload(0, "a"))
        assertTrue(received.isEmpty())
        enabled = false
        assertThrows(SecurityException::class.java) { session.exchange(upload(1, "bc")) }
        enabled = true
        assertThrows(IllegalArgumentException::class.java) { session.exchange(upload(1, "bc")) }
        session.exchange(upload(0, "a"))
        session.exchange(upload(1, "bc"))
        assertArrayEquals("abc".toByteArray(), received.single().data)
    }

    @Test
    fun outgoingRequiresRecentPollAndSupportsMultipleFrames() {
        var time = 100L
        val session = ClipboardSession({ true }, { true }, {}) { time }
        val item = ClipboardItem(PNG, ByteArray(CHUNK + 7) { 0x56 })
        assertFalse(session.offer(item))
        assertTrue(session.exchange(poll(0)).isEmpty())
        assertTrue(session.offer(item))
        val first = ByteBuffer.wrap(session.exchange(poll(0)))
        assertEquals(PNG, first.get().toInt())
        assertEquals(item.data.size, first.int)
        assertEquals(0, first.int)
        assertEquals(CHUNK, first.remaining())
        val second = ByteBuffer.wrap(session.exchange(poll(CHUNK)))
        second.position(5)
        assertEquals(CHUNK, second.int)
        assertEquals(7, second.remaining())
        assertTrue(session.offer(item))
        time += 3_001
        assertTrue(session.exchange(poll(0)).isEmpty())
    }

    private fun upload(offset: Int, data: String) = ByteBuffer.allocate(10 + data.length)
        .put(1.toByte()).put(TEXT.toByte()).putInt(3).putInt(offset).put(data.toByteArray()).array()

    private fun poll(offset: Int) = ByteBuffer.allocate(5).put(2.toByte()).putInt(offset).array()
}

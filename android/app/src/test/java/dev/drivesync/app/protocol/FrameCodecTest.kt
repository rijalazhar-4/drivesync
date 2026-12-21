package dev.drivesync.app.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class FrameCodecTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun validatesAllProtocolFrameVectors() {
        val vectorFile = resolveTestVectorFile("frames.json")
        val root = json.parseToJsonElement(vectorFile.readText()).jsonObject

        val valid = root["valid"]!!.jsonArray
        assertEquals(8, valid.size)

        for (el in valid) {
            val obj = el.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val hdr = obj["header"]!!.jsonObject
            val expectedBytes = hexToBytes(obj["frame_hex"]!!.jsonPrimitive.content)

            val decoded = FrameCodec.readFrame(ByteArrayInputStream(expectedBytes))
            assertNotNull("Decoded frame null for $name", decoded)
            decoded!!
            assertEquals("$name version", hdr["version"]!!.jsonPrimitive.int, decoded.version)
            assertEquals("$name flags", hdr["flags"]!!.jsonPrimitive.int, decoded.flags)
            assertEquals("$name opcode", hdr["opcode"]!!.jsonPrimitive.int, decoded.opcode)
            assertEquals("$name req_id", hdr["req_id"]!!.jsonPrimitive.long, decoded.reqId)
            assertEquals("$name status", hdr["status"]!!.jsonPrimitive.int, decoded.status)
            assertEquals("$name payload_len", hdr["payload_len"]!!.jsonPrimitive.int, decoded.payload.size)

            obj["payload_utf8"]?.jsonPrimitive?.content?.let {
                assertEquals("$name payload_utf8", it, decoded.payload.toString(Charsets.UTF_8))
            }
            obj["payload_hex"]?.jsonPrimitive?.content?.let {
                assertArrayEquals("$name payload_hex", hexToBytes(it), decoded.payload)
            }

            // Re-encode must match wire bytes identically.
            assertArrayEquals("$name re-encode", expectedBytes, FrameCodec.encodeFrame(decoded))

            // Verify binary READ/WRITE payload parsers.
            if (name == "read_request_gt_4gb") {
                val parsed = BinaryPayloads.parseReadRequest(decoded.payload)
                assertEquals(42L, parsed.handleId)
                assertEquals(5_000_000_000L, parsed.offset)
                assertEquals(262_144, parsed.length)
            } else if (name == "write_request") {
                val parsed = BinaryPayloads.parseWriteRequest(decoded.payload)
                assertEquals(42L, parsed.handleId)
                assertEquals(1024L, parsed.offset)
                assertEquals("DriveSync!", parsed.data.toString(Charsets.UTF_8))
            } else if (name == "write_response") {
                assertArrayEquals(BinaryPayloads.encodeWriteResponse(10), decoded.payload)
            }
        }

        val invalid = root["invalid"]!!.jsonArray
        assertEquals(4, invalid.size)
        for (el in invalid) {
            val obj = el.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val expectedError = obj["expected_error"]!!.jsonPrimitive.content
            val bytes = hexToBytes(obj["frame_hex"]!!.jsonPrimitive.content)
            try {
                FrameCodec.readFrame(ByteArrayInputStream(bytes))
                fail("Expected ProtocolException($expectedError) for $name")
            } catch (e: ProtocolException) {
                assertEquals(name, expectedError, e.reason)
            }
        }
    }

    @Test
    fun cleanEofReturnsNull() {
        assertNull(FrameCodec.readFrame(ByteArrayInputStream(ByteArray(0))))
    }

    companion object {
        fun resolveTestVectorFile(name: String): File {
            val candidates = listOf(
                File("../../protocol/test-vectors/$name"),
                File("../protocol/test-vectors/$name"),
                File("protocol/test-vectors/$name"),
            )
            return candidates.firstOrNull { it.exists() }
                ?: error("Could not locate test vector $name from ${File(".").absolutePath}")
        }

        fun hexToBytes(hex: String): ByteArray {
            if (hex.isEmpty()) return ByteArray(0)
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
    }
}

package dev.drivesync.app.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SasCalculatorTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun matchesAllCrossLanguageSasVectors() {
        val file = FrameCodecTest.resolveTestVectorFile("sas.json")
        val vectors = json.parseToJsonElement(file.readText()).jsonObject["vectors"]!!.jsonArray
        assertTrue(vectors.size >= 3)

        for (el in vectors) {
            val obj = el.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val androidDer = FrameCodecTest.hexToBytes(obj["android_cert_der_hex"]!!.jsonPrimitive.content)
            val windowsDer = FrameCodecTest.hexToBytes(obj["windows_cert_der_hex"]!!.jsonPrimitive.content)
            val pin = obj["pin"]!!.jsonPrimitive.content
            val expectedSas = obj["sas"]!!.jsonPrimitive.content

            val actual = SasCalculator.compute(androidDer, windowsDer, pin)
            assertEquals("SAS mismatch for $name", expectedSas, actual)
        }
    }
}

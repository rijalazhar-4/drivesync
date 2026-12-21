package dev.drivesync.app.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class StringsParityTest {
    private fun parseKeys(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i)
            val name = el.attributes.getNamedItem("name").nodeValue
            map[name] = el.textContent.trim()
        }
        return map
    }

    @Test
    fun englishAndIndonesianStringsHaveIdenticalKeys() {
        val enFile = listOf(File("src/main/res/values/strings.xml"), File("app/src/main/res/values/strings.xml"))
            .first { it.exists() }
        val idFile = listOf(File("src/main/res/values-in/strings.xml"), File("app/src/main/res/values-in/strings.xml"))
            .first { it.exists() }

        val en = parseKeys(enFile)
        val id = parseKeys(idFile)
        assertTrue(en.isNotEmpty())
        assertEquals("Mismatch between EN and ID strings.xml keys", en.keys, id.keys)
        for ((k, v) in en) {
            assertTrue("Empty EN string: $k", v.isNotEmpty())
            assertTrue("Empty ID string: $k", id[k].orEmpty().isNotEmpty())
        }
    }
}

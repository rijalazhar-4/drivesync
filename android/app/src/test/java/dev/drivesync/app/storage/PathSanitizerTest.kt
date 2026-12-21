package dev.drivesync.app.storage

import dev.drivesync.app.protocol.StatusCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PathSanitizerTest {
    @Test
    fun resolvesValidPathsAndRejectsTraversalAndProtectedDirs() {
        val root = Files.createTempDirectory("drivesync-root").toFile()
        try {
            val sanitizer = PathSanitizer(root) { setOf("/PrivateVault") }

            assertEquals(root.canonicalFile, sanitizer.resolve("/"))
            assertEquals(File(root.canonicalFile, "DCIM/Camera"), sanitizer.resolve("/DCIM/Camera"))

            val forbidden = listOf(
                "DCIM", // missing leading slash
                "/../etc/passwd",
                "/DCIM/../../secret",
                "/DCIM\\Camera",
                "/DCIM/a\u0000b",
                "/Android/data",
                "/Android/data/com.example",
                "/android/obb/game",
                "/PrivateVault",
                "/PrivateVault/doc.pdf",
            )
            for (bad in forbidden) {
                try {
                    sanitizer.resolve(bad)
                    fail("Expected ACCESS_DENIED for $bad")
                } catch (e: VfsException) {
                    assertEquals("Path $bad", StatusCode.ACCESS_DENIED, e.statusCode)
                }
            }

            assertTrue(sanitizer.isHidden("/Android/data"))
            assertTrue(sanitizer.isHidden("/Android/obb"))
            assertTrue(sanitizer.isHidden("/PrivateVault"))
            assertFalse(sanitizer.isHidden("/DCIM/Camera"))
        } finally {
            root.deleteRecursively()
        }
    }
}

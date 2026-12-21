package dev.drivesync.app.storage

import dev.drivesync.app.protocol.OpenRequest
import dev.drivesync.app.protocol.StatFsResponse
import dev.drivesync.app.protocol.StatusCode
import dev.drivesync.app.protocol.TruncateRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StorageEngineTest {
    @Test
    fun createNewRejectsFileThatAppearsWhileStaging() {
        val root = Files.createTempDirectory("drivesync-create-new").toFile()
        val records = Files.createTempDirectory("drivesync-records").toFile()
        val handles = SessionHandles()
        try {
            val destination = File(root, "existing.txt")
            val journal = StageJournal(records, root) {
                destination.writeText("existing contents")
                "1:1"
            }
            val engine = StorageEngine(PathSanitizer(root), { false }, journal = journal)
            try {
                engine.open(handles, OpenRequest("/existing.txt", createNew = true))
                fail("Expected ALREADY_EXISTS")
            } catch (e: VfsException) {
                assertEquals(StatusCode.ALREADY_EXISTS, e.statusCode)
            }
            assertEquals("existing contents", destination.readText())
            assertEquals(listOf("existing.txt"), root.list()!!.toList())
            assertTrue(records.list()!!.isEmpty())
        } finally {
            handles.closeAll()
            root.deleteRecursively()
            records.deleteRecursively()
        }
    }

    @Test
    fun recoveryOnlyRemovesRecordedUnfinishedWrites() {
        val root = Files.createTempDirectory("drivesync-recovery").toFile()
        val records = Files.createTempDirectory("drivesync-records").toFile()
        try {
            // Windows JVM has no android.system.Os. Model the inode change on replacement.
            val ids = mutableMapOf<File, String>()
            val journal = StageJournal(records, root) { ids[it] }
            val pending = File.createTempFile(".drivesync-", ".part", root)
            val unrelated = File.createTempFile(".drivesync-", ".part", root)
            val changed = File.createTempFile(".drivesync-", ".part", root)
            ids[pending] = "1:101"
            ids[changed] = "1:102"
            journal.track(pending)
            journal.track(changed)
            Files.move(changed.toPath(), File(root, "completed").toPath())
            changed.writeText("unrelated replacement")
            ids[changed] = "1:103"
            StageJournal(records, root) { ids[it] }.recover()
            assertFalse(pending.exists())
            assertTrue(unrelated.exists())
            assertEquals("unrelated replacement", changed.readText())
            assertTrue(File(root, "completed").exists())
        } finally {
            root.deleteRecursively()
            records.deleteRecursively()
        }
    }

    @Test
    fun interruptedCreateAndOverwriteNeverPublishPartialBytes() {
        val root = Files.createTempDirectory("drivesync-stage").toFile()
        val engine = StorageEngine(PathSanitizer(root), { false })
        val handles = SessionHandles()
        try {
            val original = File(root, "original").apply { writeText("complete") }
            val first = engine.open(handles, OpenRequest("/original", write = true))
            engine.truncate(handles, TruncateRequest(handleId = first.handleId, newSize = 0))
            engine.write(handles, first.handleId, 0, "half".toByteArray())
            engine.flush(handles, first.handleId)
            val second = engine.open(handles, OpenRequest("/new", createNew = true))
            engine.write(handles, second.handleId, 0, byteArrayOf(1))
            assertEquals(4L, engine.stat("/original", handles).size)
            assertEquals(8L, engine.stat("/original").size)
            assertEquals(listOf("original"), engine.readDir("/", 0, 100).entries.map { it.name })
            handles.closeAll()
            assertEquals("complete", original.readText())
            assertEquals(listOf("original"), root.list()!!.toList())
        } finally {
            handles.closeAll()
            root.deleteRecursively()
        }
    }

    @Test
    fun partialEditsExtendAndCommitOnlyOnSuccessfulClose() {
        val root = Files.createTempDirectory("drivesync-edit").toFile()
        var readOnly = false
        val engine = StorageEngine(PathSanitizer(root), { readOnly })
        val handles = SessionHandles()
        try {
            val file = File(root, "data").apply { writeText("abcdef") }
            val req = OpenRequest("/data", write = true)
            val id = engine.open(handles, req).handleId
            engine.write(handles, id, 2, "XY".toByteArray())
            engine.truncate(handles, TruncateRequest(handleId = id, newSize = 8))
            assertEquals("abcdef", file.readText())
            engine.close(handles, id)
            assertArrayEquals("abXYef".toByteArray() + byteArrayOf(0, 0), file.readBytes())
            val aborted = engine.open(handles, req.copy(truncate = true)).handleId
            engine.close(handles, aborted, abort = true)
            assertEquals(8L, file.length())
            val blocked = engine.open(handles, req.copy(truncate = true)).handleId
            readOnly = true
            try {
                engine.close(handles, blocked)
                fail("Expected READ_ONLY")
            } catch (e: VfsException) {
                assertEquals(StatusCode.READ_ONLY, e.statusCode)
            }
            assertEquals(8L, file.length())
            assertEquals(1, root.list()!!.size)
        } finally {
            handles.closeAll()
            root.deleteRecursively()
        }
    }

    @Test
    fun concurrentWriterAndChangedDestinationAreRejected() {
        val root = Files.createTempDirectory("drivesync-conflict").toFile()
        val engine = StorageEngine(PathSanitizer(root), { false })
        val handles = SessionHandles()
        val other = SessionHandles()
        try {
            val file = File(root, "doc").apply { writeText("old") }
            val req = OpenRequest("/doc", write = true, truncate = true)
            val id = engine.open(handles, req).handleId
            engine.write(handles, id, 0, "from PC".toByteArray())
            try {
                engine.open(other, req)
                fail("Second writer should be rejected")
            } catch (e: VfsException) {
                assertEquals(StatusCode.IO_ERROR, e.statusCode)
            }
            file.writeText("edited on phone")
            try {
                engine.close(handles, id)
                fail("Changed destination should be preserved")
            } catch (e: VfsException) {
                assertEquals(StatusCode.IO_ERROR, e.statusCode)
            }
            assertEquals("edited on phone", file.readText())
            assertEquals(listOf("doc"), root.list()!!.toList())
        } finally {
            handles.closeAll()
            other.closeAll()
            root.deleteRecursively()
        }
    }

    @Test
    fun fullCrudAndReadOnlyEnforcement() {
        val root = Files.createTempDirectory("drivesync-storage").toFile()
        var readOnly = false
        val handles = SessionHandles()
        try {
            val sanitizer = PathSanitizer(root)
            val engine = StorageEngine(
                sanitizer = sanitizer,
                readOnlyProvider = { readOnly },
                diskSpaceProvider = { StatFsResponse(1000L, 400L, 600L) },
            )

            // STATFS
            assertEquals(1000L, engine.statFs().totalBytes)

            // MKDIR + STAT
            val dirMeta = engine.mkdir("/Docs")
            assertTrue(dirMeta.isDir)
            assertEquals("Docs", engine.stat("/Docs").name)

            // OPEN + WRITE + FLUSH + READ + TRUNCATE + CLOSE
            val opened = engine.open(handles, OpenRequest(path = "/Docs/hello.txt", read = true, write = true, createNew = true))
            val data = "Hello DriveSync!".toByteArray()
            assertEquals(data.size, engine.write(handles, opened.handleId, 0L, data))
            engine.flush(handles, opened.handleId)
            assertArrayEquals(data, engine.read(handles, opened.handleId, 0L, 64))

            engine.truncate(handles, TruncateRequest(handleId = opened.handleId, newSize = 5L))
            assertEquals("Hello", engine.read(handles, opened.handleId, 0L, 64).toString(Charsets.UTF_8))
            engine.close(handles, opened.handleId)

            // SET_TIMES
            val targetTime = 1_700_000_000_000L
            engine.setTimes("/Docs/hello.txt", mtimeMs = targetTime, atimeMs = null)
            assertEquals(targetTime, engine.stat("/Docs/hello.txt").mtimeMs)

            // RENAME replace_if_exists=false vs true
            val f2 = engine.open(handles, OpenRequest(path = "/Docs/existing.txt", read = true, write = true, createNew = true))
            engine.close(handles, f2.handleId)
            try {
                engine.rename("/Docs/hello.txt", "/Docs/existing.txt", replaceIfExists = false)
                fail("Expected ALREADY_EXISTS")
            } catch (e: VfsException) {
                assertEquals(StatusCode.ALREADY_EXISTS, e.statusCode)
            }
            engine.rename("/Docs/hello.txt", "/Docs/existing.txt", replaceIfExists = true)
            assertEquals(5L, engine.stat("/Docs/existing.txt").size)

            // DELETE non-empty dir fails when recursive=false
            try {
                engine.delete("/Docs", recursive = false)
                fail("Expected NOT_EMPTY")
            } catch (e: VfsException) {
                assertEquals(StatusCode.NOT_EMPTY, e.statusCode)
            }

            // Read-only enforcement
            readOnly = true
            try {
                engine.mkdir("/Blocked")
                fail("Expected READ_ONLY")
            } catch (e: VfsException) {
                assertEquals(StatusCode.READ_ONLY, e.statusCode)
            }
            readOnly = false

            engine.delete("/Docs/existing.txt", recursive = false)
            engine.delete("/Docs", recursive = false)
        } finally {
            handles.closeAll()
            root.deleteRecursively()
        }
    }

    @Test
    fun readDirPaginatesOverThousandFilesInUtf8Order() {
        val root = Files.createTempDirectory("drivesync-readdir").toFile()
        try {
            val bigDir = File(root, "Big").apply { mkdir() }
            val total = 1050
            for (i in 0 until total) {
                File(bigDir, "file_%04d.txt".format(i)).createNewFile()
            }
            val engine = StorageEngine(
                sanitizer = PathSanitizer(root),
                readOnlyProvider = { false },
                diskSpaceProvider = { StatFsResponse(1000L, 400L, 600L) },
            )

            val page1 = engine.readDir("/Big", cursor = 0, limit = 1000)
            assertEquals(1000, page1.entries.size)
            assertTrue(page1.hasMore)
            assertEquals(1000, page1.nextCursor)
            assertEquals("file_0000.txt", page1.entries.first().name)
            assertEquals("file_0999.txt", page1.entries.last().name)

            val page2 = engine.readDir("/Big", cursor = page1.nextCursor, limit = 1000)
            assertEquals(50, page2.entries.size)
            assertFalse(page2.hasMore)
            assertEquals(1050, page2.nextCursor)
            assertEquals("file_1000.txt", page2.entries.first().name)
            assertEquals("file_1049.txt", page2.entries.last().name)
        } finally {
            root.deleteRecursively()
        }
    }
}

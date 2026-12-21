package dev.drivesync.app.storage

import java.io.File
import java.io.IOException
import java.nio.file.Files
import android.system.Os
import android.system.OsConstants

/** Private records of unfinished transfers. Never scan shared storage for .part files. */
class StageJournal(
    private val directory: File,
    private val root: File,
    private val identity: (File) -> String? = { file ->
        val stat = Os.lstat(file.absolutePath)
        if (OsConstants.S_ISREG(stat.st_mode)) stat.st_dev.toString() + ":" + stat.st_ino else null
    },
) {
    private fun record(stage: File) = File(directory, stage.name)

    fun track(stage: File) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot record pending transfer")
        val key = identity(stage) ?: return // No stable file ID: never delete by name alone.
        val entry = record(stage)
        if (!entry.createNewFile()) throw IOException("Duplicate transfer record")
        try {
            entry.outputStream().buffered().use { stream ->
                java.io.DataOutputStream(stream).apply {
                    writeUTF(stage.canonicalPath)
                    writeUTF(key)
                    flush()
                }
            }
        } catch (e: Exception) {
            entry.delete()
            throw e
        }
    }

    fun finished(stage: File) {
        if (!stage.exists()) record(stage).delete()
    }

    fun recover() {
        val base = root.canonicalFile.toPath()
        for (entry in directory.listFiles().orEmpty()) {
            if (!entry.isFile || !entry.name.startsWith(".drivesync-") || !entry.name.endsWith(".part")) continue
            runCatching {
                val (path, key) = entry.inputStream().use {
                    val input = java.io.DataInputStream(it)
                    input.readUTF() to input.readUTF()
                }
                val stage = File(path)
                if (stage.name != entry.name || stage != stage.canonicalFile ||
                    !stage.toPath().startsWith(base)) return@runCatching
                if (Files.notExists(stage.toPath()) || identity(stage) != key || stage.delete()) entry.delete()
            }
        }
    }
}

package dev.drivesync.app.storage

import android.content.Context
import android.media.MediaScannerConnection
import android.provider.MediaStore
import java.io.File

interface MediaNotifier {
    fun onCreatedOrModified(file: File)
    fun onDeleted(file: File)
    fun onRenamed(oldFile: File, newFile: File)
}

object NoOpMediaNotifier : MediaNotifier {
    override fun onCreatedOrModified(file: File) = Unit
    override fun onDeleted(file: File) = Unit
    override fun onRenamed(oldFile: File, newFile: File) = Unit
}

class AndroidMediaStoreRefresher(private val context: Context) : MediaNotifier {
    override fun onCreatedOrModified(file: File) {
        if (!isMediaFile(file)) return
        runCatching {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        }
    }

    override fun onDeleted(file: File) {
        if (!isMediaFile(file)) return
        deleteFromMediaStore(file.absolutePath)
    }

    override fun onRenamed(oldFile: File, newFile: File) {
        if (isMediaFile(oldFile)) {
            deleteFromMediaStore(oldFile.absolutePath)
        }
        if (isMediaFile(newFile)) {
            onCreatedOrModified(newFile)
        }
    }

    @Suppress("DEPRECATION")
    private fun deleteFromMediaStore(absolutePath: String) {
        runCatching {
            context.contentResolver.delete(
                MediaStore.Files.getContentUri("external"),
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(absolutePath),
            )
        }
    }

    companion object {
        private val MEDIA_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp",
            "mp4", "mkv", "mov", "webm", "avi", "3gp",
            "mp3", "flac", "wav", "m4a", "ogg", "aac", "opus",
        )

        fun isMediaFile(file: File): Boolean =
            file.extension.lowercase() in MEDIA_EXTENSIONS
    }
}

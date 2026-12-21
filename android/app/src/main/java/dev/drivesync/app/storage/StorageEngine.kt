package dev.drivesync.app.storage

import android.os.StatFs
import dev.drivesync.app.protocol.FileMeta
import dev.drivesync.app.protocol.FrameCodec
import dev.drivesync.app.protocol.OpenRequest
import dev.drivesync.app.protocol.OpenResponse
import dev.drivesync.app.protocol.ReadDirResponse
import dev.drivesync.app.protocol.StatFsResponse
import dev.drivesync.app.protocol.StatusCode
import dev.drivesync.app.protocol.TruncateRequest
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class OpenHandle(
    val file: File,
    val channel: FileChannel,
    val writable: Boolean,
    val session: SessionHandles,
    val stage: File? = null,
    val originalSize: Long = file.length(),
    val originalTime: Long = file.lastModified(),
    val existed: Boolean = file.exists(),
    val release: () -> Unit = {},
) {
    @Volatile var initialized = true
    var failed = false
    var closed = false

    @Synchronized fun discard() {
        closed = true
        runCatching { channel.close() }
        stage?.delete()
        release()
    }
}

class SessionHandles {
    private val nextId = AtomicLong(1L)
    private val map = ConcurrentHashMap<Long, OpenHandle>()
    private var closed = false

    @Synchronized fun put(handle: OpenHandle): Long {
        if (closed) {
            handle.discard()
            throw VfsException(StatusCode.INVALID_HANDLE, "Session closed")
        }
        val id = nextId.getAndIncrement()
        map[id] = handle
        return id
    }

    fun get(id: Long): OpenHandle =
        map[id] ?: throw VfsException(StatusCode.INVALID_HANDLE, "Invalid handle $id")

    @Synchronized fun remove(id: Long): OpenHandle =
        map.remove(id) ?: throw VfsException(StatusCode.INVALID_HANDLE, "Invalid handle $id")

    @Synchronized fun closeAll() {
        closed = true
        map.values.forEach { it.discard() }
        map.clear()
    }
}

class StorageEngine(
    private val sanitizer: PathSanitizer,
    private val readOnlyProvider: () -> Boolean,
    private val mediaNotifier: MediaNotifier = NoOpMediaNotifier,
    private val journal: StageJournal? = null,
    private val diskSpaceProvider: () -> StatFsResponse = {
        val sf = StatFs(sanitizer.rootCanonical.absolutePath)
        val total = sf.totalBytes
        val avail = sf.availableBytes
        StatFsResponse(totalBytes = total, availableBytes = avail, usedBytes = (total - avail).coerceAtLeast(0L))
    },
) {
    private data class CachedDirListing(
        val wirePath: String,
        val createdAtMs: Long,
        val sortedFiles: List<File>,
    )

    private val dirCacheLock = Any()
    private val dirCache = ArrayDeque<CachedDirListing>(2)

    fun statFs(): StatFsResponse = diskSpaceProvider()

    private val writers = ConcurrentHashMap<File, OpenHandle>()

    private fun visibleFile(file: File, session: SessionHandles?): File =
        writers[file]?.takeIf { it.session === session && it.initialized }?.stage ?: file

    fun stat(wirePath: String, session: SessionHandles? = null): FileMeta {
        val target = sanitizer.resolve(wirePath)
        val file = visibleFile(target, session)
        if (!file.exists()) throw VfsException(StatusCode.NOT_FOUND, "Not found: $wirePath")
        return toFileMeta(file, if (wirePath == "/") "" else target.name)
    }

    fun readDir(wirePath: String, cursor: Int, limit: Int): ReadDirResponse {
        val dir = sanitizer.resolve(wirePath)
        if (!dir.exists()) throw VfsException(StatusCode.NOT_FOUND, "Not found: $wirePath")
        if (!dir.isDirectory) throw VfsException(StatusCode.NOT_DIRECTORY, "Not a directory: $wirePath")

        val clampedLimit = limit.coerceIn(1, 2000)
        val safeCursor = cursor.coerceAtLeast(0)
        val sorted = getSortedDirFiles(wirePath, dir)

        if (safeCursor >= sorted.size) {
            return ReadDirResponse(entries = emptyList(), hasMore = false, nextCursor = sorted.size)
        }
        val end = (safeCursor + clampedLimit).coerceAtMost(sorted.size)
        val entries = ArrayList<FileMeta>(end - safeCursor)
        for (i in safeCursor until end) {
            val f = sorted[i]
            if (f.exists()) {
                entries.add(toFileMeta(f, f.name))
            }
        }
        return ReadDirResponse(
            entries = entries,
            hasMore = end < sorted.size,
            nextCursor = end,
        )
    }

    fun open(handles: SessionHandles, req: OpenRequest): OpenResponse {
        val wantsWrite = req.write || req.create || req.createNew || req.truncate
        if (wantsWrite) requireWritable()

        val file = sanitizer.resolve(req.path)
        if (file.exists() && file.isDirectory) {
            throw VfsException(StatusCode.IS_DIRECTORY, "Cannot open directory as file: ${req.path}")
        }

        if (req.createNew && file.exists()) throw VfsException(StatusCode.ALREADY_EXISTS, req.path)
        if (!file.exists() && !req.create && !req.createNew && visibleFile(file, handles) == file)
            throw VfsException(StatusCode.NOT_FOUND, req.path)

        var stage: File? = null
        var opened: OpenHandle? = null
        try {
            // Preserve the original until CLOSE. Copy existing content lazily on the first edit.
            val backing = if (wantsWrite) {
                File.createTempFile(".drivesync-", ".part", file.parentFile).also { stage = it }
            } else visibleFile(file, handles)
            val channel = if (wantsWrite) FileChannel.open(backing.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)
                else FileChannel.open(backing.toPath(), StandardOpenOption.READ)
            lateinit var handle: OpenHandle
            handle = OpenHandle(file, channel, wantsWrite, handles, stage) {
                writers.remove(file, handle)
                handle.stage?.let { journal?.finished(it) }
            }
            opened = handle
            handle.stage?.let { journal?.track(it) }
            if (wantsWrite && handle.existed && !req.truncate) handle.initialized = false
            if (wantsWrite && writers.putIfAbsent(file, handle) != null)
                throw VfsException(StatusCode.IO_ERROR, "File is already being edited")
            if (req.createNew && (handle.existed || file.exists()))
                throw VfsException(StatusCode.ALREADY_EXISTS, req.path)
            val meta = toFileMeta(if (handle.initialized) backing else file, file.name)
            return OpenResponse(handleId = handles.put(handle), meta = meta)
        } catch (e: Exception) {
            opened?.discard() ?: stage?.delete()
            if (e is IOException) throw mapIoException(e)
            throw e
        }
    }

    private fun prepare(handle: OpenHandle, preserve: Boolean = true) {
        if (handle.failed || handle.closed) throw VfsException(StatusCode.IO_ERROR, "Transfer aborted")
        if (handle.initialized) return
        if (preserve) {
            FileChannel.open(handle.file.toPath(), StandardOpenOption.READ).use { source ->
                var offset = 0L
                while (offset < handle.originalSize) {
                    val count = source.transferTo(offset, handle.originalSize - offset, handle.channel)
                    if (count <= 0) throw IOException("Incomplete copy")
                    offset += count
                }
            }
        }
        handle.initialized = true
    }

    private fun <T> edit(handle: OpenHandle, preserve: Boolean = true, action: () -> T): T = synchronized(handle) {
        try {
            requireWritable()
            if (!handle.writable) throw VfsException(StatusCode.ACCESS_DENIED, "Handle not writable")
            prepare(handle, preserve)
            action()
        } catch (e: Exception) {
            handle.failed = true
            if (e is IOException) throw mapIoException(e)
            throw e
        }
    }

    fun close(handles: SessionHandles, handleId: Long, abort: Boolean = false) {
        val handle = handles.remove(handleId)
        synchronized(handle) {
            try {
                val stage = handle.stage ?: return
                if (abort) return
                if (handle.failed) throw VfsException(StatusCode.IO_ERROR, "Transfer aborted")
                if (!handle.initialized) return
                requireWritable()
                val target = handle.file
                if (target.exists() != handle.existed || target.length() != handle.originalSize ||
                    target.lastModified() != handle.originalTime)
                    throw VfsException(StatusCode.IO_ERROR, "Destination changed during transfer")
                handle.channel.close()
                Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                invalidateDirCache()
                mediaNotifier.onCreatedOrModified(target)
            } catch (e: IOException) {
                throw mapIoException(e)
            } finally {
                handle.discard()
            }
        }
    }

    fun read(handles: SessionHandles, handleId: Long, offset: Long, length: Int): ByteArray {
        val handle = handles.get(handleId)
        if (!handle.initialized) synchronized(handle) {
            if (!handle.initialized) return FileChannel.open(handle.file.toPath(), StandardOpenOption.READ).use {
                readChannel(it, offset, length)
            }
        }
        return readChannel(handle.channel, offset, length)
    }

    private fun readChannel(channel: FileChannel, offset: Long, length: Int): ByteArray {
        val capped = length.coerceIn(0, FrameCodec.MAX_PAYLOAD_LEN)
        if (capped == 0) return ByteArray(0)
        val buf = ByteBuffer.allocate(capped)
        var pos = offset
        try {
            while (buf.hasRemaining()) {
                val n = channel.read(buf, pos)
                if (n <= 0) break
                pos += n
            }
        } catch (e: IOException) {
            throw mapIoException(e)
        }
        val total = buf.position()
        return if (total == capped) buf.array() else buf.array().copyOf(total)
    }

    fun write(handles: SessionHandles, handleId: Long, offset: Long, data: ByteArray): Int {
        val handle = handles.get(handleId)
        return edit(handle) {
            val buf = ByteBuffer.wrap(data)
            while (buf.hasRemaining()) {
                if (handle.channel.write(buf, offset + buf.position()) <= 0) throw IOException("Short write")
            }
            data.size
        }
    }

    fun truncate(handles: SessionHandles, req: TruncateRequest) {
        val id = req.handleId ?: run {
            val path = req.path ?: throw VfsException(StatusCode.INVALID_HANDLE, "Missing handle or path")
            val temp = open(handles, OpenRequest(path, write = true)).handleId
            try {
                truncate(handles, req.copy(handleId = temp))
            } catch (e: Exception) {
                close(handles, temp, abort = true)
                throw e
            }
            close(handles, temp)
            return
        }
        val handle = handles.get(id)
        edit(handle, preserve = req.newSize != 0L) {
            if (req.newSize < 0) throw IOException("Negative size")
            val channel = handle.channel
            if (req.newSize > channel.size()) {
                if (channel.write(ByteBuffer.wrap(byteArrayOf(0)), req.newSize - 1) != 1)
                    throw IOException("Cannot extend file")
            } else channel.truncate(req.newSize)
        }
    }

    fun mkdir(wirePath: String): FileMeta {
        requireWritable()
        val dir = sanitizer.resolve(wirePath)
        if (dir.exists()) throw VfsException(StatusCode.ALREADY_EXISTS, "Already exists: $wirePath")
        val parent = dir.parentFile
        if (parent == null || !parent.exists()) {
            throw VfsException(StatusCode.NOT_FOUND, "Parent not found for: $wirePath")
        }
        if (!dir.mkdir()) {
            throw VfsException(StatusCode.IO_ERROR, "Failed to create directory: $wirePath")
        }
        invalidateDirCache()
        return toFileMeta(dir, dir.name)
    }

    fun delete(wirePath: String, recursive: Boolean) {
        requireWritable()
        if (wirePath == "/") throw VfsException(StatusCode.ACCESS_DENIED, "Cannot delete root")
        val target = sanitizer.resolve(wirePath)
        if (!target.exists()) throw VfsException(StatusCode.NOT_FOUND, "Not found: $wirePath")

        if (writers.containsKey(target)) throw VfsException(StatusCode.IO_ERROR, "Transfer in progress")
        if (target.isDirectory) {
            val children = target.listFiles() ?: throw VfsException(StatusCode.ACCESS_DENIED, "Cannot list directory")
            if (children.isNotEmpty() && !recursive) {
                throw VfsException(StatusCode.NOT_EMPTY, "Directory not empty: $wirePath")
            }
            if (!(if (recursive) target.deleteRecursively() else target.delete())) {
                throw VfsException(StatusCode.IO_ERROR, "Failed to delete directory: $wirePath")
            }
        } else {
            if (!target.delete()) {
                throw VfsException(StatusCode.IO_ERROR, "Failed to delete file: $wirePath")
            }
            mediaNotifier.onDeleted(target)
        }
        invalidateDirCache()
    }

    fun rename(fromWire: String, toWire: String, replaceIfExists: Boolean) {
        requireWritable()
        val from = sanitizer.resolve(fromWire)
        val to = sanitizer.resolve(toWire)
        if (writers.any { (file, h) -> (file == from || file == to || file.toPath().startsWith(from.toPath())) && h.initialized })
            throw VfsException(StatusCode.IO_ERROR, "Transfer in progress")
        if (!from.exists()) throw VfsException(StatusCode.NOT_FOUND, "Not found: $fromWire")
        if (to.exists() && !replaceIfExists) {
            throw VfsException(StatusCode.ALREADY_EXISTS, "Destination exists: $toWire")
        }
        try {
            if (replaceIfExists) {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(from.toPath(), to.toPath())
            }
        } catch (_: FileAlreadyExistsException) {
            throw VfsException(StatusCode.ALREADY_EXISTS, "Destination exists: $toWire")
        } catch (e: IOException) {
            throw mapIoException(e)
        }
        mediaNotifier.onRenamed(from, to)
        invalidateDirCache()
    }

    fun setTimes(wirePath: String, mtimeMs: Long?, atimeMs: Long?, session: SessionHandles? = null) {
        requireWritable()
        val file = visibleFile(sanitizer.resolve(wirePath), session)
        if (!file.exists()) throw VfsException(StatusCode.NOT_FOUND, "Not found: $wirePath")
        try {
            val view = Files.getFileAttributeView(file.toPath(), BasicFileAttributeView::class.java)
            view.setTimes(
                mtimeMs?.let { FileTime.fromMillis(it) },
                atimeMs?.let { FileTime.fromMillis(it) },
                null,
            )
        } catch (e: IOException) {
            throw mapIoException(e)
        }
    }

    fun flush(handles: SessionHandles, handleId: Long) {
        val handle = handles.get(handleId)
        if (handle.writable && handle.initialized) edit(handle) { handle.channel.force(true) }
    }

    private fun getSortedDirFiles(wirePath: String, dir: File): List<File> {
        val now = System.currentTimeMillis()
        synchronized(dirCacheLock) {
            dirCache.firstOrNull { it.wirePath == wirePath && (now - it.createdAtMs) < DIR_CACHE_TTL_MS }
                ?.let { return it.sortedFiles }
        }
        val prefix = if (wirePath == "/") "" else wirePath.trimEnd('/')
        val raw = dir.listFiles() ?: throw VfsException(StatusCode.ACCESS_DENIED, "Cannot list directory")
        val filtered = raw.filter { !sanitizer.isHidden("$prefix/${it.name}") }
        val sorted = filtered.sortedWith { a, b -> compareUtf8Bytes(a.name, b.name) }
        synchronized(dirCacheLock) {
            dirCache.removeAll { it.wirePath == wirePath }
            if (dirCache.size >= 2) dirCache.removeFirst()
            dirCache.addLast(CachedDirListing(wirePath, now, sorted))
        }
        return sorted
    }

    private fun invalidateDirCache() = synchronized(dirCacheLock) {
        dirCache.clear()
    }

    private fun requireWritable() {
        if (readOnlyProvider()) {
            throw VfsException(StatusCode.READ_ONLY, "Server is in read-only mode")
        }
    }

    private fun toFileMeta(file: File, displayName: String): FileMeta {
        val attrs = runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        }.getOrNull()
        val isDir = attrs?.isDirectory ?: file.isDirectory
        val size = if (isDir) 0L else (attrs?.size() ?: file.length())
        val alloc = if (isDir) 4096L else ((size + 4095L) / 4096L) * 4096L
        val mtime = attrs?.lastModifiedTime()?.toMillis() ?: file.lastModified()
        val ctime = attrs?.creationTime()?.toMillis() ?: mtime
        val atime = attrs?.lastAccessTime()?.toMillis() ?: mtime
        return FileMeta(
            name = displayName,
            size = size,
            allocationSize = alloc,
            isDir = isDir,
            mtimeMs = mtime,
            ctimeMs = ctime,
            atimeMs = atime,
            readonly = readOnlyProvider() || !file.canWrite(),
        )
    }

    private fun mapIoException(e: IOException): VfsException {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("No space", ignoreCase = true) || msg.contains("ENOSPC", ignoreCase = true) ->
                VfsException(StatusCode.NO_SPACE, msg)
            msg.contains("Permission denied", ignoreCase = true) ->
                VfsException(StatusCode.ACCESS_DENIED, msg)
            else -> VfsException(StatusCode.IO_ERROR, msg.ifEmpty { "I/O error" })
        }
    }

    companion object {
        private const val DIR_CACHE_TTL_MS = 5_000L

        internal fun compareUtf8Bytes(a: String, b: String): Int {
            val ba = a.toByteArray(Charsets.UTF_8)
            val bb = b.toByteArray(Charsets.UTF_8)
            val minLen = minOf(ba.size, bb.size)
            for (i in 0 until minLen) {
                val diff = (ba[i].toInt() and 0xFF) - (bb[i].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return ba.size - bb.size
        }
    }
}

package dev.drivesync.app.storage

import dev.drivesync.app.protocol.StatusCode
import java.io.File

class VfsException(val statusCode: Int, message: String) : Exception(message)

class PathSanitizer(
    rootDir: File,
    private val customHiddenProvider: () -> Set<String> = { emptySet() },
) {
    val rootCanonical: File = rootDir.canonicalFile
    private val rootPathPrefix: String = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar

    fun resolve(wirePath: String): File {
        val normalized = normalizeWirePath(wirePath)
        if (isHidden(normalized)) {
            throw VfsException(StatusCode.ACCESS_DENIED, "Path is protected or hidden: $normalized")
        }
        val target = if (normalized == "/") {
            rootCanonical
        } else {
            File(rootCanonical, normalized.substring(1).replace('/', File.separatorChar))
        }
        verifyContainment(target)
        return target
    }

    fun isHidden(wirePath: String): Boolean {
        val norm = runCatching { normalizeWirePath(wirePath) }.getOrNull() ?: return true
        if (norm == "/") return false
        val lower = norm.lowercase()
        if (lower.split('/').any { it.startsWith(".drivesync-") && it.endsWith(".part") }) return true
        for (blocked in DEFAULT_BLOCKED_LOWER) {
            if (lower == blocked || lower.startsWith("$blocked/")) return true
        }
        for (custom in customHiddenProvider()) {
            val clean = custom.trim().trimEnd('/').let { if (it.startsWith("/")) it else "/$it" }
            if (clean == "/") continue
            if (norm == clean || norm.startsWith("$clean/")) return true
        }
        return false
    }

    private fun normalizeWirePath(wirePath: String): String {
        if (!wirePath.startsWith("/") || wirePath.contains('\\') || wirePath.contains('\u0000')) {
            throw VfsException(StatusCode.ACCESS_DENIED, "Invalid path syntax")
        }
        if (wirePath == "/") return "/"
        val trimmed = wirePath.trimEnd('/')
        val segments = trimmed.substring(1).split('/')
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") {
                throw VfsException(StatusCode.ACCESS_DENIED, "Path traversal or empty segment rejected")
            }
        }
        return "/" + segments.joinToString("/")
    }

    private fun verifyContainment(target: File) {
        val canonical = resolveNearestCanonical(target)
        val path = canonical.path
        if (path != rootCanonical.path && !path.startsWith(rootPathPrefix)) {
            throw VfsException(StatusCode.ACCESS_DENIED, "Path escapes storage root")
        }
    }

    private fun resolveNearestCanonical(file: File): File {
        if (file.exists()) return file.canonicalFile
        val missingSegments = ArrayDeque<String>()
        var cur: File? = file
        while (cur != null && !cur.exists()) {
            missingSegments.addFirst(cur.name)
            cur = cur.parentFile
        }
        var base = (cur ?: rootCanonical).canonicalFile
        for (seg in missingSegments) {
            base = File(base, seg)
        }
        return base
    }

    companion object {
        private val DEFAULT_BLOCKED_LOWER = listOf("/android/data", "/android/obb")
    }
}

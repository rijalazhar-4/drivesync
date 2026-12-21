package dev.drivesync.app.clipboard

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.FileProvider
import dev.drivesync.app.R
import dev.drivesync.app.config.AppConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal object ClipboardBridge {
    private val sessions = ConcurrentHashMap.newKeySet<ClipboardSession>()
    private var receivedHash: ByteArray? = null
    private var lastSentHash: ByteArray? = null
    private var fallback: Pair<ClipboardItem, Long>? = null
    private val _hasFallback = MutableStateFlow(false)
    val hasFallback = _hasFallback.asStateFlow()
    private const val FALLBACK_MS = 300_000L
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val expireFallback = Runnable { clearFallback() }

    fun attach(session: ClipboardSession) { sessions.add(session) }
    fun detach(session: ClipboardSession) { sessions.remove(session) }
    fun resetOutgoing() { sessions.forEach { it.resetOutgoing() } }

    fun canSend(context: Context): Boolean = AppConfig(context).clipboardSend
    fun canReceive(context: Context): Boolean = AppConfig(context).clipboardReceive

    fun read(context: Context): ClipboardItem? {
        if (!canSend(context)) return null
        val manager = context.getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip ?: return null
        if (clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true ||
            clip.itemCount != 1
        ) return null
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null && uri.scheme == "content") {
            val resolver = context.contentResolver
            val kind = when (resolver.getType(uri)) {
                "image/png" -> PNG
                "image/jpeg" -> JPEG
                else -> return null
            }
            val bytes = resolver.openInputStream(uri)?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count <= 0) break
                    if (output.size() + count > clipboardLimit(kind)) return null
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: return null
            return ClipboardItem(kind, bytes).takeIf(::valid)
        }
        return item.text?.let(::text)
    }

    fun text(text: CharSequence): ClipboardItem? {
        if (text.length > clipboardLimit(TEXT)) return null
        return ClipboardItem(TEXT, text.toString().toByteArray()).takeIf(::valid)
    }

    fun send(context: Context, item: ClipboardItem, explicit: Boolean = false): Boolean {
        if (!canSend(context) || !valid(item)) return false
        val target = sessions.filter { it.accepting() }.singleOrNull() ?: return false
        val hash = hash(item)
        synchronized(this) {
            if (!explicit && (receivedHash.contentEquals(hash) || lastSentHash.contentEquals(hash))) return true
        }
        if (!target.offer(item)) return false
        synchronized(this) { lastSentHash = hash }
        return true
    }

    @Synchronized fun receive(context: Context, item: ClipboardItem) {
        check(canReceive(context) && valid(item))
        receivedHash = hash(item)
        val locked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        if (!locked) runCatching { copy(context, item) }
        // Some OEMs silently suppress background clipboard writes. Keep the manual action available.
        fallback = item to SystemClock.elapsedRealtime()
        _hasFallback.value = true
        handler.removeCallbacks(expireFallback)
        handler.postDelayed(expireFallback, FALLBACK_MS)
    }

    @Synchronized fun copyPending(context: Context): Boolean {
        val pending = fallback ?: return false
        if (!canReceive(context) || SystemClock.elapsedRealtime() - pending.second > FALLBACK_MS) {
            clearFallback()
            return false
        }
        val copied = runCatching { copy(context, pending.first) }.getOrDefault(false)
        if (copied) clearFallback()
        return copied
    }

    @Synchronized fun clearFallback() {
        handler.removeCallbacks(expireFallback)
        fallback = null
        _hasFallback.value = false
    }

    private fun copy(context: Context, item: ClipboardItem): Boolean {
        val label = context.getString(R.string.clipboard_title)
        val clip = if (item.kind == TEXT) {
            ClipData.newPlainText(label, Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(item.data)).toString())
        } else {
            val directory = File(context.cacheDir, "clipboard").apply { mkdirs() }
            val extension = if (item.kind == PNG) ".png" else ".jpg"
            val file = File.createTempFile("clip-", extension, directory)
            try {
                file.writeBytes(item.data)
            } catch (failure: Exception) {
                file.delete()
                throw failure
            }
            val existing = directory.listFiles().orEmpty().filter { it != file }.sortedByDescending { it.lastModified() }
            existing.forEachIndexed { index, old ->
                if (index >= 9 || System.currentTimeMillis() - old.lastModified() > 86_400_000) old.delete()
            }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".clipboard", file)
            ClipData.newUri(context.contentResolver, label, uri)
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        return true
    }

    private fun valid(item: ClipboardItem): Boolean {
        if (item.data.size !in 1..clipboardLimit(item.kind)) return false
        return when (item.kind) {
            TEXT -> runCatching {
                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(item.data))
                text.none { it == '\u0000' }
            }.getOrDefault(false)
            PNG -> item.data.size > 8 && item.data.copyOfRange(0, 8)
                .contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
            JPEG -> item.data.size > 3 && item.data[0] == 0xff.toByte() && item.data[1] == 0xd8.toByte()
            else -> false
        }
    }

    private fun hash(item: ClipboardItem): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(item.kind.toByte())
        digest(item.data)
    }
}

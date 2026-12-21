package dev.drivesync.app.config

import android.content.Context
import android.os.Build
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class TrustedPeer(
    val uuid: String,
    val name: String,
    val certSha256: String,
    val pairedAtMs: Long,
)

class AppConfig(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    val deviceUuid: String
        get() = synchronized(lock) {
            prefs.getString(KEY_DEVICE_UUID, null) ?: UUID.randomUUID().toString().also {
                prefs.edit().putString(KEY_DEVICE_UUID, it).apply()
            }
        }

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() } ?: Build.MODEL
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()

    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var readOnly: Boolean
        get() = prefs.getBoolean(KEY_READ_ONLY, false)
        set(value) = prefs.edit().putBoolean(KEY_READ_ONLY, value).apply()

    var language: String
        get() = prefs.getString(KEY_LANGUAGE, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value).apply()

    var clipboardSend: Boolean
        get() = prefs.getBoolean("clipboard_send", false)
        set(value) = prefs.edit().putBoolean("clipboard_send", value).apply()

    var clipboardReceive: Boolean
        get() = prefs.getBoolean("clipboard_receive", false)
        set(value) = prefs.edit().putBoolean("clipboard_receive", value).apply()

    var hiddenFolders: Set<String>
        get() = prefs.getStringSet(KEY_HIDDEN_FOLDERS, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_HIDDEN_FOLDERS, value.toSet()).apply()

    fun listTrustedPeers(): List<TrustedPeer> = synchronized(lock) {
        val raw = prefs.getString(KEY_TRUSTED_PEERS, null) ?: return emptyList()
        runCatching { json.decodeFromString<List<TrustedPeer>>(raw) }.getOrDefault(emptyList())
    }

    fun isTrustedPeer(certSha256: String): Boolean = getTrustedPeer(certSha256) != null

    fun getTrustedPeer(certSha256: String): TrustedPeer? =
        listTrustedPeers().firstOrNull { it.certSha256.equals(certSha256, ignoreCase = true) }

    fun addTrustedPeer(peer: TrustedPeer) = synchronized(lock) {
        val updated = listTrustedPeers()
            .filterNot { it.certSha256.equals(peer.certSha256, ignoreCase = true) || it.uuid == peer.uuid } + peer
        prefs.edit().putString(KEY_TRUSTED_PEERS, json.encodeToString(updated)).apply()
    }

    fun removeTrustedPeer(certSha256: String): Boolean = synchronized(lock) {
        val current = listTrustedPeers()
        val updated = current.filterNot { it.certSha256.equals(certSha256, ignoreCase = true) }
        if (updated.size == current.size) return false
        prefs.edit().putString(KEY_TRUSTED_PEERS, json.encodeToString(updated)).apply()
        true
    }

    companion object {
        private val lock = Any()
        const val DEFAULT_PORT = 47832
        private const val PREFS_NAME = "drivesync_prefs"
        private const val KEY_DEVICE_UUID = "device_uuid"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_PORT = "port"
        private const val KEY_READ_ONLY = "read_only"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_HIDDEN_FOLDERS = "hidden_folders"
        private const val KEY_TRUSTED_PEERS = "trusted_peers"
    }
}

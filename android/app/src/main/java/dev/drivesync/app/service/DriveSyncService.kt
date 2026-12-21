package dev.drivesync.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import dev.drivesync.app.MainActivity
import dev.drivesync.app.R
import dev.drivesync.app.clipboard.ClipboardActivity
import dev.drivesync.app.clipboard.ClipboardBridge
import dev.drivesync.app.config.AppConfig
import dev.drivesync.app.discovery.MdnsAdvertiser
import dev.drivesync.app.discovery.UdpProbeResponder
import dev.drivesync.app.protocol.DeviceTelemetry
import dev.drivesync.app.protocol.DriveSyncServer
import dev.drivesync.app.protocol.EventPushPayload
import dev.drivesync.app.protocol.IdentityStore
import dev.drivesync.app.protocol.PairingManager
import dev.drivesync.app.protocol.PairingWindowState
import dev.drivesync.app.storage.AndroidMediaStoreRefresher
import dev.drivesync.app.storage.PathSanitizer
import dev.drivesync.app.storage.StorageEngine
import dev.drivesync.app.storage.StageJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

data class ServerUiState(
    val running: Boolean = false,
    val localIp: String = "0.0.0.0",
    val port: Int = AppConfig.DEFAULT_PORT,
    val connectedClients: List<String> = emptyList(),
    val readBytesPerSec: Long = 0L,
    val writeBytesPerSec: Long = 0L,
    val readOnly: Boolean = false,
    val pairing: PairingWindowState = PairingWindowState(),
    val permissionRevoked: Boolean = false,
    val errorMessage: String? = null,
)

class DriveSyncService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var config: AppConfig
    private lateinit var identity: IdentityStore
    private lateinit var pairingManager: PairingManager
    private lateinit var storageEngine: StorageEngine
    private lateinit var server: DriveSyncServer
    private lateinit var mdns: MdnsAdvertiser
    private lateinit var udpResponder: UdpProbeResponder

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeReleaseJob: Job? = null
    private var monitorJob: Job? = null
    private var pairingCollectorJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        config = AppConfig(this)
        identity = IdentityStore.loadOrCreate(File(filesDir, "identity"), config.deviceUuid)
        pairingManager = PairingManager()
        val sanitizer = PathSanitizer(
            rootDir = Environment.getExternalStorageDirectory(),
            customHiddenProvider = { config.hiddenFolders },
        )
        val journal = StageJournal(File(filesDir, "pending-writes"), sanitizer.rootCanonical)
        if (Environment.isExternalStorageManager()) journal.recover()
        storageEngine = StorageEngine(
            journal = journal,
            sanitizer = sanitizer,
            readOnlyProvider = { config.readOnly },
            mediaNotifier = AndroidMediaStoreRefresher(this),
        )
        server = DriveSyncServer(
            context = applicationContext,
            config = config,
            identity = identity,
            pairingManager = pairingManager,
            storageEngine = storageEngine,
            telemetryProvider = { readTelemetry() },
            onTransferActivity = { pokeTransferWakeLock() },
            onConnectedClientsChanged = { clients ->
                _uiState.value = _uiState.value.copy(connectedClients = clients)
                updateNotification()
            },
        )
        mdns = MdnsAdvertiser(this)
        udpResponder = UdpProbeResponder()
        ensureNotificationChannel()

        pairingCollectorJob = serviceScope.launch {
            pairingManager.state.collect { p ->
                _uiState.value = _uiState.value.copy(pairing = p)
            }
        }
        serviceScope.launch { ClipboardBridge.hasFallback.collect { updateNotification() } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START_PAIRING -> {
                pairingManager.startPairingWindow()
                return START_STICKY
            }
            ACTION_CANCEL_PAIRING -> {
                pairingManager.cancelPairingWindow()
                return START_STICKY
            }
            ACTION_CONFIRM_PAIRING -> {
                val accept = intent.getBooleanExtra(EXTRA_ACCEPT, false)
                pairingManager.confirmPendingPairing(accept)
                return START_STICKY
            }
            ACTION_REVOKE_PEER -> {
                val fp = intent.getStringExtra(EXTRA_CERT_SHA256)
                if (!fp.isNullOrBlank() && !config.isTrustedPeer(fp)) {
                    server.disconnectPeer(fp)
                }
                return START_STICKY
            }
            ACTION_SET_READONLY -> {
                val ro = intent.getBooleanExtra(EXTRA_READONLY, false)
                config.readOnly = ro
                _uiState.value = _uiState.value.copy(readOnly = ro)
                serviceScope.launch {
                    server.broadcastEvent(EventPushPayload(event = "readonly_changed", readonly = ro))
                }
                return START_STICKY
            }
            else -> startServer()
        }
        return START_STICKY
    }

    private fun startServer() {
        if (!Environment.isExternalStorageManager()) {
            _uiState.value = _uiState.value.copy(running = false, permissionRevoked = true)
            stopSelf()
            return
        }

        val port = config.port
        val notif = buildNotification(_uiState.value.copy(running = true, port = port))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        acquireWifiLock()
        try {
            server.start(serviceScope, port)
            mdns.start(port, config.deviceUuid, config.deviceName)
            udpResponder.start(
                scope = serviceScope,
                deviceUuidProvider = { config.deviceUuid },
                deviceNameProvider = { config.deviceName },
                tcpPortProvider = { config.port },
            )
        } catch (e: Exception) {
            _uiState.value = _uiState.value.copy(running = false, errorMessage = e.message)
            stopServerAndSelf()
            return
        }

        _uiState.value = ServerUiState(
            running = true,
            localIp = findLocalIpv4(),
            port = port,
            readOnly = config.readOnly,
            pairing = pairingManager.state.value,
        )
        startMonitorLoop()
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            var lastRead = server.totalReadBytes.get()
            var lastWrite = server.totalWriteBytes.get()
            var ticks = 0
            while (isActive) {
                delay(1_000L)
                ticks++

                if (!Environment.isExternalStorageManager()) {
                    server.broadcastEvent(EventPushPayload(event = "permission_revoked"))
                    _uiState.value = _uiState.value.copy(running = false, permissionRevoked = true)
                    stopServerAndSelf()
                    return@launch
                }

                val nowRead = server.totalReadBytes.get()
                val nowWrite = server.totalWriteBytes.get()
                val rRate = (nowRead - lastRead).coerceAtLeast(0L)
                val wRate = (nowWrite - lastWrite).coerceAtLeast(0L)
                lastRead = nowRead
                lastWrite = nowWrite

                _uiState.value = _uiState.value.copy(
                    localIp = findLocalIpv4(),
                    readBytesPerSec = rRate,
                    writeBytesPerSec = wRate,
                )
                updateNotification()

                if (ticks % 5 == 0) {
                    val t = readTelemetry()
                    server.broadcastEvent(
                        EventPushPayload(
                            event = "status_update",
                            batteryPct = t.batteryPct,
                            isCharging = t.isCharging,
                            storageTotal = t.storageTotal,
                            storageAvailable = t.storageAvailable,
                            readonly = config.readOnly,
                        ),
                    )
                }
            }
        }
    }

    private fun pokeTransferWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DriveSync:Transfer").also {
            it.setReferenceCounted(false)
            wakeLock = it
        }
        if (!lock.isHeld) {
            lock.acquire(WAKE_LOCK_IDLE_MS + 5_000L)
        }
        wakeReleaseJob?.cancel()
        wakeReleaseJob = serviceScope.launch {
            delay(WAKE_LOCK_IDLE_MS)
            releaseWakeLock()
        }
    }

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "DriveSync:WifiLock").apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld == false) {
            wifiLock?.acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private fun stopServerAndSelf() {
        monitorJob?.cancel()
        runBlocking {
            runCatching { server.broadcastEvent(EventPushPayload(event = "server_stopping")) }
        }
        mdns.stop()
        udpResponder.stop()
        server.stop()
        pairingManager.cancelPairingWindow()
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        releaseWakeLock()
        _uiState.value = _uiState.value.copy(
            running = false,
            connectedClients = emptyList(),
            readBytesPerSec = 0L,
            writeBytesPerSec = 0L,
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        ClipboardBridge.clearFallback()
        monitorJob?.cancel()
        pairingCollectorJob?.cancel()
        mdns.stop()
        udpResponder.stop()
        server.stop()
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun readTelemetry(): DeviceTelemetry {
        val batIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val fs = runCatching { storageEngine.statFs() }.getOrNull()
        return DeviceTelemetry(
            batteryPct = pct,
            isCharging = charging,
            storageTotal = fs?.totalBytes ?: 0L,
            storageAvailable = fs?.availableBytes ?: 0L,
        )
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        if (!_uiState.value.running) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(_uiState.value))
    }

    private fun buildNotification(state: ServerUiState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DriveSyncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (state.connectedClients.isEmpty()) {
            getString(R.string.notif_waiting)
        } else {
            getString(R.string.notif_connected, state.connectedClients.joinToString(", "))
        }
        val text = getString(
            R.string.notif_speed,
            formatBytes(state.readBytesPerSec),
            formatBytes(state.writeBytesPerSec),
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_stop), stopIntent)
            .apply {
                if (config.clipboardSend) addAction(0, getString(R.string.clipboard_send),
                    ClipboardActivity.pending(this@DriveSyncService, ClipboardActivity.SEND))
                if (ClipboardBridge.hasFallback.value && config.clipboardReceive) {
                    addAction(0, getString(R.string.clipboard_copy), ClipboardActivity.pending(this@DriveSyncService, ClipboardActivity.COPY))
                }
            }
            .build()
    }

    companion object {
        const val ACTION_START = "dev.drivesync.app.action.START"
        const val ACTION_STOP = "dev.drivesync.app.action.STOP"
        const val ACTION_START_PAIRING = "dev.drivesync.app.action.START_PAIRING"
        const val ACTION_CANCEL_PAIRING = "dev.drivesync.app.action.CANCEL_PAIRING"
        const val ACTION_CONFIRM_PAIRING = "dev.drivesync.app.action.CONFIRM_PAIRING"
        const val ACTION_REVOKE_PEER = "dev.drivesync.app.action.REVOKE_PEER"
        const val ACTION_SET_READONLY = "dev.drivesync.app.action.SET_READONLY"

        const val EXTRA_ACCEPT = "accept"
        const val EXTRA_CERT_SHA256 = "cert_sha256"
        const val EXTRA_READONLY = "readonly"

        private const val CHANNEL_ID = "drivesync_server"
        private const val NOTIF_ID = 1001
        private const val WAKE_LOCK_IDLE_MS = 30_000L

        private val _uiState = MutableStateFlow(ServerUiState())
        val uiState: StateFlow<ServerUiState> = _uiState.asStateFlow()

        fun findLocalIpv4(): String {
            return runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                val candidates = interfaces
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { iface ->
                        iface.inetAddresses.toList()
                            .filterIsInstance<Inet4Address>()
                            .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                            .map { iface.name to (it.hostAddress ?: "") }
                    }
                candidates.firstOrNull { it.first.startsWith("wlan") || it.first.startsWith("ap") }?.second
                    ?: candidates.firstOrNull()?.second
                    ?: "0.0.0.0"
            }.getOrDefault("0.0.0.0")
        }

        private fun formatBytes(bytes: Long): String = when {
            bytes >= 1_048_576L -> String.format("%.1f MB", bytes / 1_048_576.0)
            bytes >= 1_024L -> String.format("%.1f KB", bytes / 1_024.0)
            else -> "$bytes B"
        }
    }
}

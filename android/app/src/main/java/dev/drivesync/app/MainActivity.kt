package dev.drivesync.app

import android.content.Intent
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Environment
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import dev.drivesync.app.clipboard.ClipboardBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.drivesync.app.config.AppConfig
import dev.drivesync.app.service.DriveSyncService
import dev.drivesync.app.ui.DriveSyncTheme
import dev.drivesync.app.ui.HomeScreen
import dev.drivesync.app.ui.OnboardingScreen
import dev.drivesync.app.ui.SettingsScreen

class MainActivity : AppCompatActivity() {
    private val clipboard by lazy { getSystemService(ClipboardManager::class.java) }
    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (hasWindowFocus() && ClipboardBridge.canSend(this)) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { ClipboardBridge.read(this@MainActivity) }
                    .getOrNull()?.let { ClipboardBridge.send(this@MainActivity, it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        clipboard.addPrimaryClipChangedListener(clipboardListener)
    }

    override fun onPause() {
        clipboard.removePrimaryClipChangedListener(clipboardListener)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = AppConfig(this)
        applyLanguage(config.language)

        setContent {
            DriveSyncTheme {
                val uiState by DriveSyncService.uiState.collectAsState()
                var onboardingDone by remember { mutableStateOf(Environment.isExternalStorageManager()) }
                var selectedTab by remember { mutableIntStateOf(0) }
                var clipboardNotice by remember { mutableStateOf<Int?>(null) }

                if (!onboardingDone) {
                    OnboardingScreen(onContinue = { onboardingDone = true })
                } else {
                    Scaffold(
                        bottomBar = {
                            NavigationBar {
                                NavigationBarItem(
                                    selected = selectedTab == 0,
                                    onClick = { selectedTab = 0 },
                                    icon = { Text("⌂") },
                                    label = { Text(stringResource(R.string.nav_home)) },
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 1,
                                    onClick = { selectedTab = 1 },
                                    icon = { Text("⚙") },
                                    label = { Text(stringResource(R.string.nav_settings)) },
                                )
                            }
                        },
                    ) { innerPadding ->
                        Box(modifier = Modifier.padding(innerPadding)) {
                            if (selectedTab == 0) {
                                HomeScreen(
                                    uiState = uiState,
                                    clipboardNotice = clipboardNotice,
                                    onSendClipboard = {
                                        lifecycleScope.launch {
                                            clipboardNotice = withContext(Dispatchers.IO) {
                                                val item = runCatching { ClipboardBridge.read(this@MainActivity) }.getOrNull()
                                                when {
                                                    item == null -> R.string.clipboard_nothing_to_send
                                                    ClipboardBridge.send(this@MainActivity, item, explicit = true) -> R.string.clipboard_sent
                                                    else -> R.string.clipboard_pc_unavailable
                                                }
                                            }
                                        }
                                    },
                                    onCopyClipboard = {
                                        lifecycleScope.launch {
                                            val copied = withContext(Dispatchers.IO) { ClipboardBridge.copyPending(this@MainActivity) }
                                            clipboardNotice = if (copied) R.string.clipboard_copied else R.string.clipboard_unavailable
                                        }
                                    },
                                    onStartServer = { sendServiceAction(DriveSyncService.ACTION_START, foreground = true) },
                                    onStopServer = { sendServiceAction(DriveSyncService.ACTION_STOP) },
                                    onStartPairing = {
                                        if (!uiState.running) {
                                            sendServiceAction(DriveSyncService.ACTION_START, foreground = true)
                                        }
                                        sendServiceAction(DriveSyncService.ACTION_START_PAIRING)
                                    },
                                    onCancelPairing = { sendServiceAction(DriveSyncService.ACTION_CANCEL_PAIRING) },
                                    onConfirmPairing = { accept ->
                                        val intent = Intent(this@MainActivity, DriveSyncService::class.java)
                                            .setAction(DriveSyncService.ACTION_CONFIRM_PAIRING)
                                            .putExtra(DriveSyncService.EXTRA_ACCEPT, accept)
                                        startService(intent)
                                    },
                                    onToggleReadOnly = { ro ->
                                        config.readOnly = ro
                                        if (uiState.running) {
                                            val intent = Intent(this@MainActivity, DriveSyncService::class.java)
                                                .setAction(DriveSyncService.ACTION_SET_READONLY)
                                                .putExtra(DriveSyncService.EXTRA_READONLY, ro)
                                            startService(intent)
                                        }
                                    },
                                )
                            } else {
                                SettingsScreen(
                                    config = config,
                                    onLanguageSelected = { lang ->
                                        config.language = lang
                                        applyLanguage(lang)
                                    },
                                    onRemoveDevice = { sha ->
                                        config.removeTrustedPeer(sha)
                                        if (uiState.running) {
                                            val intent = Intent(this@MainActivity, DriveSyncService::class.java)
                                                .setAction(DriveSyncService.ACTION_REVOKE_PEER)
                                                .putExtra(DriveSyncService.EXTRA_CERT_SHA256, sha)
                                            startService(intent)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun sendServiceAction(action: String, foreground: Boolean = false) {
        val intent = Intent(this, DriveSyncService::class.java).setAction(action)
        if (foreground) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }

    private fun applyLanguage(code: String) {
        val tags = when (code) {
            "en" -> "en"
            "id", "in" -> "id"
            else -> ""
        }
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags))
    }
}

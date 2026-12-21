package dev.drivesync.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.drivesync.app.R
import dev.drivesync.app.clipboard.ClipboardBridge
import dev.drivesync.app.service.DriveSyncService
import dev.drivesync.app.service.ServerUiState
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    uiState: ServerUiState,
    onStartServer: () -> Unit,
    onStopServer: () -> Unit,
    onStartPairing: () -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmPairing: (Boolean) -> Unit,
    onToggleReadOnly: (Boolean) -> Unit,
    onSendClipboard: () -> Unit,
    onCopyClipboard: () -> Unit,
    clipboardNotice: Int?,
) {
    val context = LocalContext.current
    val hasClipboardFallback by ClipboardBridge.hasFallback.collectAsState()
    val sendClipboardEnabled = ClipboardBridge.canSend(context)
    val dark = isSystemInDarkTheme()
    val connectedColor = if (dark) DriveSyncColors.ConnectedDark else DriveSyncColors.ConnectedLight
    val warnColor = if (dark) DriveSyncColors.WarningDark else DriveSyncColors.WarningLight
    val errColor = if (dark) DriveSyncColors.ErrorDark else DriveSyncColors.ErrorLight

    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(uiState.pairing.active) {
        while (uiState.pairing.active) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
    }

    val pending = uiState.pairing.pending
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { onConfirmPairing(false) },
            title = { Text(stringResource(R.string.sas_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.sas_dialog_body, pending.deviceName))
                    Text(
                        text = pending.sas.chunked(3).joinToString(" "),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmPairing(true) }, shape = RoundedCornerShape(12.dp)) {
                    Text(stringResource(R.string.btn_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { onConfirmPairing(false) }) {
                    Text(stringResource(R.string.btn_reject))
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (uiState.running && (sendClipboardEnabled || hasClipboardFallback || clipboardNotice != null)) {
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.clipboard_title), style = MaterialTheme.typography.titleSmall)
                    if (sendClipboardEnabled) {
                        OutlinedButton(onClick = onSendClipboard) {
                            Text(stringResource(R.string.clipboard_send))
                        }
                    }
                    if (hasClipboardFallback) {
                        OutlinedButton(onClick = onCopyClipboard) {
                            Text(stringResource(R.string.clipboard_copy))
                        }
                    }
                    clipboardNotice?.let { Text(stringResource(it)) }
                }
            }
        }
        if (uiState.permissionRevoked || !Environment.isExternalStorageManager()) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.banner_perm_revoked), color = errColor, style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            context.startActivity(intent)
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.btn_grant))
                    }
                }
            }
        }

        // Main Status & Start/Stop Card
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val (statusLabel, statusTint) = when {
                    uiState.running && uiState.connectedClients.isNotEmpty() ->
                        stringResource(R.string.status_connected) to connectedColor
                    uiState.running ->
                        stringResource(R.string.status_waiting) to warnColor
                    else ->
                        stringResource(R.string.status_stopped) to MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = "● $statusLabel",
                    color = statusTint,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Button(
                    onClick = { if (uiState.running) onStopServer() else onStartServer() },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = if (uiState.running) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Text(
                        text = if (uiState.running) stringResource(R.string.btn_stop_server) else stringResource(R.string.btn_start_server),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // Connection Details Card
        val address = "${if (uiState.running) uiState.localIp else DriveSyncService.findLocalIpv4()}:${uiState.port}"
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("DriveSync Address", address))
                            copied = true
                        },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(stringResource(R.string.label_address), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                    }
                    Text(
                        text = if (copied) stringResource(R.string.label_copied) else stringResource(R.string.label_tap_to_copy),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.label_connected_pc), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = uiState.connectedClients.ifEmpty { listOf(stringResource(R.string.label_none)) }.joinToString(", "),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.label_transfer_speed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = stringResource(R.string.notif_speed, formatRate(uiState.readBytesPerSec), formatRate(uiState.writeBytesPerSec)),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.label_readonly_mode), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(stringResource(R.string.label_readonly_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = uiState.readOnly, onCheckedChange = onToggleReadOnly)
                }
            }
        }

        // Pair New PC Card / Button
        if (uiState.pairing.active && uiState.pairing.pin != null) {
            val secsLeft = ((uiState.pairing.expiresAtMs - nowMs).coerceAtLeast(0L) / 1000L)
            val timerStr = String.format("%d:%02d", secsLeft / 60, secsLeft % 60)
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.pairing_pin_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = uiState.pairing.pin.chunked(3).joinToString(" "),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(stringResource(R.string.pairing_pin_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.pairing_expires_in, timerStr), style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                        OutlinedButton(onClick = onCancelPairing, shape = RoundedCornerShape(12.dp)) {
                            Text(stringResource(R.string.btn_cancel))
                        }
                    }
                }
            }
        } else {
            OutlinedButton(
                onClick = onStartPairing,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(stringResource(R.string.btn_pair_new_pc), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private fun formatRate(bytes: Long): String = when {
    bytes >= 1_048_576L -> String.format("%.1f MB", bytes / 1_048_576.0)
    bytes >= 1_024L -> String.format("%.1f KB", bytes / 1_024.0)
    else -> "$bytes B"
}

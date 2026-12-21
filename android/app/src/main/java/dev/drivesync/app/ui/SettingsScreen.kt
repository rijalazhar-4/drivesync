package dev.drivesync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.drivesync.app.R
import dev.drivesync.app.BuildConfig
import dev.drivesync.app.config.AppConfig
import dev.drivesync.app.config.TrustedPeer
import dev.drivesync.app.clipboard.ClipboardBridge

@Composable
fun SettingsScreen(
    config: AppConfig,
    onLanguageSelected: (String) -> Unit,
    onRemoveDevice: (String) -> Unit,
) {
    var selectedLang by remember { mutableStateOf(config.language) }
    var deviceName by remember { mutableStateOf(config.deviceName) }
    var portText by remember { mutableStateOf(config.port.toString()) }
    var peers by remember { mutableStateOf(config.listTrustedPeers()) }
    var deviceToRemove by remember { mutableStateOf<TrustedPeer?>(null) }
    var hiddenFolders by remember { mutableStateOf(config.hiddenFolders.sorted()) }
    var newHidden by remember { mutableStateOf("") }
    var clipboardSend by remember { mutableStateOf(config.clipboardSend) }
    var clipboardReceive by remember { mutableStateOf(config.clipboardReceive) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Language
        Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_language), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("auto" to R.string.lang_auto, "en" to R.string.lang_en, "id" to R.string.lang_id).forEach { (code, resId) ->
                        FilterChip(
                            selected = selectedLang == code,
                            onClick = {
                                selectedLang = code
                                onLanguageSelected(code)
                            },
                            label = { Text(stringResource(resId)) },
                        )
                    }
                }
            }
        }

        // Device Name & Port
        Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    label = { Text(stringResource(R.string.settings_device_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.settings_server_port)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        if (deviceName.isNotBlank()) config.deviceName = deviceName
                        portText.toIntOrNull()?.let { config.port = it }
                        portText = config.port.toString()
                    },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.btn_save))
                }
            }
        }

        Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.clipboard_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.clipboard_hint), style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.clipboard_phone_to_pc), Modifier.weight(1f))
                    Switch(clipboardSend, onCheckedChange = {
                        config.clipboardSend = it
                        clipboardSend = it
                        ClipboardBridge.resetOutgoing()
                    })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.clipboard_pc_to_phone), Modifier.weight(1f))
                    Switch(clipboardReceive, onCheckedChange = {
                        config.clipboardReceive = it
                        clipboardReceive = it
                        if (!it) ClipboardBridge.clearFallback()
                    })
                }
            }
        }

        // Paired PCs
        Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_paired_pcs), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (peers.isEmpty()) {
                    Text(stringResource(R.string.settings_no_paired_pcs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    peers.forEach { peer ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(peer.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(peer.certSha256.take(16) + "…", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(
                                onClick = { deviceToRemove = peer },
                            ) {
                                Text(stringResource(R.string.btn_remove_device), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }

        // Hidden Folders
        Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_hidden_folders), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.settings_hidden_default_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newHidden,
                        onValueChange = { newHidden = it },
                        placeholder = { Text(stringResource(R.string.settings_hidden_placeholder)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            val clean = newHidden.trim()
                            if (clean.isNotEmpty()) {
                                val norm = if (clean.startsWith("/")) clean else "/$clean"
                                config.hiddenFolders = config.hiddenFolders + norm
                                hiddenFolders = config.hiddenFolders.sorted()
                                newHidden = ""
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.btn_add))
                    }
                }
                hiddenFolders.forEach { folder ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(folder, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        TextButton(
                            onClick = {
                                config.hiddenFolders = config.hiddenFolders - folder
                                hiddenFolders = config.hiddenFolders.sorted()
                            },
                        ) {
                            Text(stringResource(R.string.btn_remove))
                        }
                    }
                }
            }
        }

        Text(
            text = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }

    deviceToRemove?.let { peer ->
        AlertDialog(
            onDismissRequest = { deviceToRemove = null },
            title = { Text(stringResource(R.string.btn_remove_device)) },
            text = { Text(stringResource(R.string.settings_remove_device_confirm, peer.name)) },
            confirmButton = {
                TextButton(onClick = {
                    onRemoveDevice(peer.certSha256)
                    peers = config.listTrustedPeers()
                    deviceToRemove = null
                }) {
                    Text(stringResource(R.string.btn_remove_device), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deviceToRemove = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

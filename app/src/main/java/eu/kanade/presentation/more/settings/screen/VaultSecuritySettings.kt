package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.authenticate
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.vault.VaultAuditEvent
import eu.kanade.tachiyomi.util.vault.VaultMediaRecord
import eu.kanade.tachiyomi.util.vault.VaultSecurity
import com.hippo.unifile.UniFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import java.text.DateFormat
import java.util.Date

/** Self-contained controls embedded in More > Settings > Security. */
@Composable
internal fun vaultSecurityPreference(): Preference.PreferenceItem.CustomPreference {
    val context = LocalContext.current
    val security = remember(context) { VaultSecurity(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf("") }
    var logLines by remember { mutableStateOf<List<VaultAuditEvent>>(emptyList()) }
    var biometric by remember { mutableStateOf(security.biometricEnabled()) }

    var vaultDownloadsOpen by remember { mutableStateOf(false) }
    var vaultDownloadsUnlocked by remember { mutableStateOf(false) }
    var vaultDownloadsPin by remember { mutableStateOf("") }
    var vaultDownloadsError by remember { mutableStateOf("") }
    var vaultRecords by remember { mutableStateOf<List<VaultMediaRecord>>(emptyList()) }
    var exportingEpisodeId by remember { mutableStateOf<Long?>(null) }
    var pendingExport by remember { mutableStateOf<VaultMediaRecord?>(null) }

    fun unlockVaultDownloads() {
        if (security.unlock(vaultDownloadsPin.toCharArray())) {
            vaultDownloadsUnlocked = true
            vaultRecords = security.vaultRecords()
                .sortedWith(compareBy({ it.animeTitle.lowercase() }, { it.episodeId }))
            vaultDownloadsPin = ""
            vaultDownloadsError = ""
        } else {
            vaultDownloadsError = "Incorrect PIN. Failed attempt recorded."
        }
    }

    fun closeVaultDownloads() {
        if (exportingEpisodeId != null) return // cannot lock while an export is in flight
        security.lock()
        vaultDownloadsUnlocked = false
        vaultDownloadsOpen = false
        vaultDownloadsPin = ""
        vaultDownloadsError = ""
        vaultRecords = emptyList()
    }

    fun playRecord(record: VaultMediaRecord) {
        // Release the session to the player; the player locks the Vault on exit.
        vaultDownloadsOpen = false
        vaultDownloadsPin = ""
        vaultDownloadsError = ""
        scope.launch {
            MainActivity.startPlayerActivity(
                context,
                record.animeId,
                record.episodeId,
                extPlayer = false,
            )
        }
    }

    fun exportRecord(record: VaultMediaRecord) {
        if (exportingEpisodeId != null) return
        exportingEpisodeId = record.episodeId
        vaultDownloadsError = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val downloads = context.appGraph.storageManager.getDownloadsDirectory()
                        ?: throw IllegalStateException("Downloads directory is unavailable")
                    val extension = record.originalExtension.ifBlank { "mp4" }
                    val animePart = record.animeTitle.ifBlank { record.episodeTitle }
                    val baseName = DiskUtil.buildValidFilename("$animePart - ${record.episodeTitle}")
                    var attempt = 1
                    var outcome: UniFile? = null
                    while (attempt <= 100) {
                        val name = if (attempt == 1) "$baseName.$extension" else "$baseName ($attempt).$extension"
                        if (downloads.findFile(name) == null) {
                            outcome = downloads.createFile(name)
                                ?: throw IllegalStateException("Could not create a unique export file")
                            break
                        }
                        attempt++
                    }
                    val outFile = outcome ?: error("Could not allocate a unique export file name")
                    outFile.openOutputStream().use { stream ->
                        try {
                            security.exportVaultMedia(record, stream)
                        } catch (exportError: Exception) {
                            runCatching { outFile.delete() }
                            throw exportError
                        }
                    }
                }
                pendingExport = record
            } catch (e: Exception) {
                vaultDownloadsError = e.message ?: "Export failed"
            } finally {
                exportingEpisodeId = null
            }
        }
    }

    return Preference.PreferenceItem.CustomPreference(title = "Privacy Vault") {
        Column(Modifier.fillMaxWidth()) {
            TextPreferenceWidget(
                title = if (security.hasPin()) "Change Privacy Vault PIN" else "Set up Privacy Vault PIN",
                subtitle = "Use a four-to-six digit PIN to unlock private categories.",
                onPreferenceClick = { current = ""; replacement = ""; feedback = ""; dialog = true },
            )
            TextPreferenceWidget(
                title = if (biometric) "Biometric unlock enabled" else "Enable biometric unlock",
                subtitle = "Uses Android BiometricPrompt or device credential after PIN setup.",
                onPreferenceClick = {
                    scope.launch {
                        val authenticated = (context as? FragmentActivity)?.authenticate("Privacy Vault") ?: false
                        if (authenticated && security.hasPin()) {
                            biometric = !biometric
                            security.setBiometricEnabled(biometric)
                        } else if (!security.hasPin()) feedback = "Set a Vault PIN first."
                    }
                },
            )
            TextPreferenceWidget(
                title = "View Vault access log",
                subtitle = "PIN required to reveal encrypted audit events.",
                onPreferenceClick = { current = ""; showLog = true; feedback = "" },
            )
            TextPreferenceWidget(
                title = "Vault Downloads",
                subtitle = "List, play, and decrypt .avlt Vault copies.",
                onPreferenceClick = {
                    vaultDownloadsPin = ""
                    vaultDownloadsError = ""
                    vaultDownloadsUnlocked = false
                    vaultDownloadsOpen = true
                },
            )
            if (security.hasPin()) {
                TextPreferenceWidget(
                    title = "Disable Privacy Vault PIN",
                    subtitle = "This removes access protection and the encrypted audit log.",
                    onPreferenceClick = { current = ""; replacement = ""; feedback = "disable"; dialog = true },
                )
            }
            if (feedback.isNotBlank() && feedback != "disable") Text(feedback, Modifier.padding(horizontal = 16.dp))
            if (dialog) {
                AlertDialog(
                    onDismissRequest = { dialog = false },
                    title = { Text(if (feedback == "disable") "Disable Privacy Vault" else "Privacy Vault PIN") },
                    text = {
                        Column {
                            if (security.hasPin()) {
                                OutlinedTextField(
                                    value = current,
                                    onValueChange = { current = it.filter(Char::isDigit).take(6) },
                                    label = { Text("Current PIN") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                    singleLine = true,
                                )
                            }
                            if (feedback != "disable") {
                                OutlinedTextField(
                                    value = replacement,
                                    onValueChange = { replacement = it.filter(Char::isDigit).take(6) },
                                    label = { Text("New PIN (4–6 digits)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                    singleLine = true,
                                )
                            }
                            if (feedback.isNotBlank() && feedback != "disable") Text(feedback)
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (security.hasPin() && !security.unlock(current.toCharArray())) {
                                feedback = "Current PIN is incorrect."
                            } else if (feedback == "disable") {
                                security.disablePin(); biometric = false; dialog = false; feedback = ""
                            } else if (replacement.length !in 4..6) {
                                feedback = "PIN must contain four to six digits."
                            } else {
                                security.setPin(replacement.toCharArray())
                                security.lock(); dialog = false; feedback = "PIN saved."
                            }
                        }) { Text(if (feedback == "disable") "Disable" else "Save") }
                    },
                    dismissButton = { TextButton(onClick = { dialog = false }) { Text("Cancel") } },
                )
            }
            if (showLog) {
                AlertDialog(
                    onDismissRequest = { showLog = false },
                    title = { Text("Vault access log") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            OutlinedTextField(
                                value = current,
                                onValueChange = { current = it.filter(Char::isDigit).take(6) },
                                label = { Text("Vault PIN") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                singleLine = true,
                            )
                            TextButton(onClick = {
                                if (security.unlock(current.toCharArray())) {
                                    logLines = security.readAudit()
                                    security.lock()
                                    current = ""
                                } else feedback = "Incorrect PIN. Failed attempt recorded."
                            }) { Text("Unlock log") }
                            logLines.forEach { item ->
                                Text("${DateFormat.getDateTimeInstance().format(Date(item.timestampMillis))} · ${item.type}")
                            }
                            if (feedback.isNotBlank()) Text(feedback)
                        }
                    },
                    confirmButton = { TextButton(onClick = { showLog = false; logLines = emptyList() }) { Text("Close") } },
                )
            }
            if (vaultDownloadsOpen) {
                AlertDialog(
                    onDismissRequest = { closeVaultDownloads() },
                    title = { Text("Vault Downloads") },
                    text = {
                        if (!vaultDownloadsUnlocked) {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                OutlinedTextField(
                                    value = vaultDownloadsPin,
                                    onValueChange = { vaultDownloadsPin = it.filter(Char::isDigit).take(6) },
                                    label = { Text("Vault PIN") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                    singleLine = true,
                                )
                                TextButton(onClick = { unlockVaultDownloads() }) { Text("Unlock") }
                                if (vaultDownloadsError.isNotBlank()) Text(vaultDownloadsError)
                            }
                        } else {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                if (vaultRecords.isEmpty()) {
                                    Text("No Vault videos yet.")
                                } else {
                                    vaultRecords.forEach { record ->
                                        val isExporting = exportingEpisodeId == record.episodeId
                                        Column(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 8.dp),
                                        ) {
                                            Text(
                                                text = record.episodeTitle,
                                                maxLines = 1,
                                                style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                                            )
                                            Text(
                                                text = if (record.animeTitle.isBlank()) "Vault copy · ${formatSize(record.fileSize)}" else "${record.animeTitle} · ${formatSize(record.fileSize)}",
                                                maxLines = 2,
                                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(onClick = { playRecord(record) }, enabled = exportingEpisodeId == null) {
                                                    Text("Play")
                                                }
                                                TextButton(onClick = { exportRecord(record) }, enabled = !isExporting) {
                                                    Text(if (isExporting) "Exporting…" else "Decrypt & Export")
                                                }
                                            }
                                        }
                                    }
                                }
                                if (vaultDownloadsError.isNotBlank()) Text(vaultDownloadsError)
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { closeVaultDownloads() }) { Text("Lock & Close") }
                    },
                )
            }
            pendingExport?.let { record ->
                AlertDialog(
                    onDismissRequest = { pendingExport = null },
                    title = { Text("Export complete") },
                    text = { Text("“${record.episodeTitle}” is saved in your Downloads directory as a normal video. Remove the encrypted copy from the Vault?") },
                    confirmButton = {
                        TextButton(onClick = {
                            val deleted = runCatching { security.deleteVaultMedia(record) }.getOrDefault(false)
                            if (deleted) {
                                vaultRecords = security.vaultRecords()
                                    .sortedWith(compareBy({ it.animeTitle.lowercase() }, { it.episodeId }))
                                context.toast("Vault copy deleted")
                            } else {
                                context.toast("Could not delete the Vault copy")
                            }
                            pendingExport = null
                        }) { Text("Delete Vault copy") }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingExport = null }) { Text("Keep Vault copy") }
                    },
                )
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024L
    if (kb < 1024L) return "$kb KB"
    val mb = kb / 1024L
    if (mb < 1024L) return "$mb MB"
    return "${mb / 1024L} GB"
}

package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Column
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
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.authenticate
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.isAuthenticationSupported
import eu.kanade.tachiyomi.util.vault.VaultAuditEvent
import eu.kanade.tachiyomi.util.vault.VaultSecurity
import kotlinx.coroutines.launch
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
        }
    }
}

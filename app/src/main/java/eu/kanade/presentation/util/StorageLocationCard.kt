package eu.kanade.presentation.util

import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.system.launchOrToast
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.ChevronRight
import mihon.icons.materialsymbols.rounded.Folder
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.animiru.AMMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * One-tap storage selector shown at the top of the Download Queue and Settings > Downloads.
 * Tapping the card opens the system folder picker; the chosen directory is persisted with
 * a persistent URI permission.
 */
@Composable
fun StorageLocationCard(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val storagePreferences = remember { context.appGraph.storagePreferences }
    val storageDir by storagePreferences.baseStorageDirectory.collectAsState()

    val pickStorageLocation = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION

            // Some devices (e.g. InkBook) do not implement the SAF properly. Persistable URI grants do not
            // work. However, simply retrieving the URI and using it works fine for these devices.
            try {
                context.contentResolver.takePersistableUriPermission(uri, flags)
            } catch (e: SecurityException) {
                context.logcat(LogPriority.ERROR, e)
                context.toast(MR.strings.file_picker_uri_permission_unsupported)
            }

            UniFile.fromUri(context, uri)?.let {
                storagePreferences.baseStorageDirectory.set(it.uri.toString())
            }
        }
    }

    val rawPath = remember(storageDir) {
        UniFile.fromUri(context, storageDir.toUri())?.displayablePath
    }
    val displayablePath = when {
        storageDir == storagePreferences.baseStorageDirectory.defaultValue() ->
            stringResource(AMMR.strings.am_pref_download_storage_location_default)

        rawPath != null -> rawPath
        else -> stringResource(MR.strings.invalid_location, storageDir)
    }

    val freeSpace by produceState(initialValue = -1L, storageDir) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                UniFile.fromUri(context, storageDir.toUri())?.let { DiskUtil.getAvailableStorageSpace(it) } ?: -1L
            }.getOrElse { -1L }
        }
    }
    val freeSpaceText = remember(freeSpace) {
        if (freeSpace > 0) Formatter.formatFileSize(context, freeSpace) else null
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable { pickStorageLocation.launchOrToast(context, null) },
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Folder,
                contentDescription = stringResource(AMMR.strings.am_pref_download_storage_location),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(AMMR.strings.am_pref_download_storage_location),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = displayablePath,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (freeSpaceText != null) {
                    Text(
                        text = stringResource(AMMR.strings.am_pref_download_storage_location_free_space, freeSpaceText),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = MaterialSymbols.Rounded.ChevronRight,
                contentDescription = stringResource(AMMR.strings.am_pref_download_storage_location_tap_to_change),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

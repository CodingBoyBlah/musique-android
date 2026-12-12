package app.musique.ui.screens.settings

import android.text.format.Formatter
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.musique.R
import app.musique.core.downloads.DownloadQuality
import app.musique.core.downloads.ItemDownloadState
import app.musique.ui.components.DropdownOption
import app.musique.ui.components.DropdownPreferenceEntry
import app.musique.ui.components.PreferenceEntry
import app.musique.ui.components.SettingsActionRow
import app.musique.ui.components.SettingsDefaults
import app.musique.ui.components.SettingsSection
import app.musique.ui.components.SettingsValueText
import app.musique.ui.components.SwitchPreferenceEntry
import app.musique.ui.components.musique.DownloadRemovalDialog
import app.musique.ui.components.musique.rememberDownloadManager
import kotlinx.coroutines.launch

@Composable
internal fun DownloadsSettingsSection() {
    val manager = rememberDownloadManager()
    val settings = manager.settings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val quality by settings.quality.collectAsState(initial = DownloadQuality.HIGH)
    val cellular by settings.useCellular.collectAsState(initial = false)
    val offline by manager.offlineMode.collectAsState()
    val storageUsed by manager.storageUsed.collectAsState()
    val downloaded by manager.downloaded.collectAsState()
    val collections by manager.collections.collectAsState()
    val pending by manager.pending.collectAsState()
    val failed = pending.values.count { it is ItemDownloadState.Failed }
    var confirmRemoval by remember { mutableStateOf(false) }

    SettingsSection(
        title = stringResource(R.string.downloads_settings_title),
        dividerInset = SettingsDefaults.rowHorizontalPadding,
    ) {
        entry {
            DropdownPreferenceEntry(
                title = { Text(stringResource(R.string.downloads_section_audio)) },
                description = stringResource(R.string.downloads_quality_note),
                selectedValue = quality,
                options = listOf(
                    DropdownOption(DownloadQuality.NORMAL, stringResource(R.string.downloads_quality_normal)),
                    DropdownOption(DownloadQuality.HIGH, stringResource(R.string.downloads_quality_high)),
                    DropdownOption(DownloadQuality.VERY_HIGH, stringResource(R.string.downloads_quality_very_high)),
                ),
                onValueChange = { scope.launch { settings.setQuality(it) } },
            )
        }
        entry {
            SwitchPreferenceEntry(
                title = { Text(stringResource(R.string.downloads_cellular_title)) },
                isChecked = cellular,
                onCheckedChange = { scope.launch { settings.setUseCellular(it) } },
            )
        }
        entry {
            SwitchPreferenceEntry(
                title = { Text(stringResource(R.string.downloads_offline_mode)) },
                description = stringResource(R.string.downloads_offline_message),
                isChecked = offline,
                onCheckedChange = { scope.launch { settings.setOfflineMode(it) } },
            )
        }
        entry {
            PreferenceEntry(
                title = { Text(stringResource(R.string.downloads_section_storage)) },
                description = stringResource(R.string.downloads_storage_items, downloaded.size),
                trailingContent = { SettingsValueText(Formatter.formatFileSize(context, storageUsed)) },
            )
        }
        if (failed > 0) entry {
            SettingsActionRow(
                text = stringResource(R.string.downloads_retry_failed),
                onClick = manager::retryFailed,
            )
        }
        entry {
            SettingsActionRow(
                text = stringResource(R.string.downloads_remove_all),
                onClick = { confirmRemoval = true },
                destructive = true,
                enabled = collections.isNotEmpty() || storageUsed > 0,
            )
        }
    }

    if (confirmRemoval) DownloadRemovalDialog(
        onDismiss = { confirmRemoval = false },
        onRemove = manager::removeAll,
        all = true,
    )
}

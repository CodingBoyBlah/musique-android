package app.musique.core.downloads

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.downloadSettingsStore: DataStore<Preferences> by preferencesDataStore(name = "downloads")

/** Settings → Storage: download quality and "Download using cellular" (off by default, like Spotify). */
@Singleton
class DownloadSettings @Inject constructor(@ApplicationContext private val context: Context) {
    private val store get() = context.downloadSettingsStore

    val quality: Flow<DownloadQuality> = store.data.map { prefs ->
        prefs[QUALITY]?.let { name -> DownloadQuality.entries.firstOrNull { it.name == name } } ?: DownloadQuality.HIGH
    }

    val useCellular: Flow<Boolean> = store.data.map { it[CELLULAR] ?: false }
    val offlineMode: Flow<Boolean> = store.data.map { it[OFFLINE] ?: false }

    suspend fun setQuality(quality: DownloadQuality) {
        store.edit { it[QUALITY] = quality.name }
    }

    suspend fun setUseCellular(enabled: Boolean) {
        store.edit { it[CELLULAR] = enabled }
    }

    suspend fun setOfflineMode(enabled: Boolean) {
        store.edit { it[OFFLINE] = enabled }
    }

    private companion object {
        val QUALITY = stringPreferencesKey("download_quality")
        val CELLULAR = booleanPreferencesKey("download_using_cellular")
        val OFFLINE = booleanPreferencesKey("offline_mode")
    }
}

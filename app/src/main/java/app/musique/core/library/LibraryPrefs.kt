package app.musique.core.library

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.musique.data.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** Your Library view choices (sort, list or grid, filters), remembered like Spotify does. */
@Singleton
class LibraryPrefs @Inject constructor(private val settings: SettingsRepository) {
    data class View(val sort: String?, val grid: Boolean, val filters: List<String>)

    suspend fun load(): View {
        val prefs = settings.dataStore.data.first()
        return View(
            sort = prefs[SORT]?.takeIf { it.isNotBlank() },
            grid = prefs[GRID] ?: false,
            filters = prefs[FILTERS].orEmpty().split('\u001F').filter { it.isNotBlank() },
        )
    }

    suspend fun save(view: View) {
        settings.dataStore.edit { prefs ->
            prefs[SORT] = view.sort.orEmpty()
            prefs[GRID] = view.grid
            prefs[FILTERS] = view.filters.joinToString("\u001F")
        }
    }

    private companion object {
        val SORT = stringPreferencesKey("library_v3_sort")
        val GRID = booleanPreferencesKey("library_v3_grid")
        val FILTERS = stringPreferencesKey("library_v3_filters")
    }
}

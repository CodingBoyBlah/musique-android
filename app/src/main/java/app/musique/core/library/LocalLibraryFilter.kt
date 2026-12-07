package app.musique.core.library

import androidx.annotation.StringRes
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import kotlinx.coroutines.flow.Flow

/**
 * A filter chip Musique adds next to Spotify's own in Your Library (e.g. "Downloaded"), applied on
 * the device over the libraryV3 results. Provide one with `@Binds @IntoSet` in any Hilt module.
 */
interface LocalLibraryFilter {
    /** Stable id, distinct from Spotify's filter ids (prefix it, e.g. "local:downloaded"). */
    val id: String

    @get:StringRes
    val label: Int

    /** Library uris that pass the filter (playlist, album, show... or spotify:collection:tracks), kept live. */
    fun passingUris(): Flow<Set<String>>
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LocalLibraryFilterModule {
    @Multibinds
    abstract fun localLibraryFilters(): Set<LocalLibraryFilter>
}

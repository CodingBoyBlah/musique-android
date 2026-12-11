package app.musique.core.downloads

import app.musique.R
import app.musique.core.library.LocalLibraryFilter
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject

class DownloadedLibraryFilter @Inject constructor(private val manager: DownloadManager) : LocalLibraryFilter {
    override val id = ID
    override val label = R.string.library_filter_downloaded

    override fun passingUris(): Flow<Set<String>> = combine(manager.collections, manager.downloaded) { collections, items ->
        collections.filter { collection -> collection.wantedItems.any { it in items } }
            .mapTo(mutableSetOf()) { it.uri }
    }

    companion object {
        const val ID = "local:downloaded"
        const val YOUR_EPISODES = "spotify:collection:your-episodes"
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DownloadedLibraryFilterModule {
    @Binds
    @IntoSet
    abstract fun bindDownloadFilter(filter: DownloadedLibraryFilter): LocalLibraryFilter
}

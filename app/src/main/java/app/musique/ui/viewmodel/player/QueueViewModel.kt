package app.musique.ui.viewmodel.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.model.PlayableAudio
import app.musique.core.model.toPlayableAudio
import app.musique.core.spirc.QueueTrackDto
import app.musique.core.spirc.SpircWrapper
import app.musique.data.dao.LikedDao
import app.musique.data.metadata.Metadata
import app.musique.data.queue.SavedQueue
import app.musique.data.repository.SavedQueueRepository
import app.musique.data.repository.SettingsRepository
import app.musique.playback.PlaybackStateHolder
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.RepeatMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.math.max
import kotlin.math.min

/**
 * @param isQueue whether this entry was inserted by user manually (true) or if it's from context (false)
 */
data class QueueEntry(val id: Long, val audio: PlayableAudio, val isQueue: Boolean)

@HiltViewModel
class QueueViewModel @Inject constructor(
    val metadata: Metadata,
    val json: Json,
    private val playbackStateHolder: PlaybackStateHolder,
    val spirc: SpircWrapper,
    private val likedDao: LikedDao,
    private val savedQueueRepository: SavedQueueRepository,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    val currentAudio: StateFlow<PlayableAudio?> = playbackStateHolder.state
        .map { it.currentAudio }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val flipQueueGestures: StateFlow<Boolean> = settingsRepository.interfaceSettings
        .map { it.flipQueueGestures }
        .stateIn(viewModelScope, SharingStarted.Lazily, false)

    val isPlaying: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.isPlaying }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false
        )

    val isShuffling: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.shuffleEnabled }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false
        )

    val repeatMode: StateFlow<RepeatMode> = playbackStateHolder.state
        .map { it.repeatMode }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = RepeatMode.NONE
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val playbackContextLabel: StateFlow<PlaybackContextLabel?> = combine(
        settingsRepository.lastContextUri.distinctUntilChanged(),
        playbackStateHolder.state.map { Triple(it.currentAudio, it.owner, it.remoteContextUri) }.distinctUntilChanged(),
    ) { contextUri, (audio, owner, remoteContext) ->
        val remote = owner == PlaybackOwner.REMOTE
        Triple(if (remote) remoteContext else contextUri, audio, remote)
    }.flatMapLatest { (contextUri, audio, remote) ->
        flow {
            emit(resolvePlaybackContextLabel(contextUri, audio, remote, metadata))
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    val likedTrackIds: StateFlow<Set<String>> =
        likedDao.observeLikedIds()
            .map { it.toHashSet() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    companion object {
        private const val INITIAL_LOAD_SIZE = 20
        private const val PAGE_SIZE = 15
        private const val PREFETCH_THRESHOLD = 5

        private val uidCounter = AtomicLong(0L)
        private fun nextId(): Long = uidCounter.incrementAndGet()
    }

    private val _queueState = MutableStateFlow(QueueState())
    val queueState: StateFlow<QueueState> = _queueState.asStateFlow()

    // 2. Updated to hold QueueTrackDto instead of plain String URIs
    private var allPreviousUris: List<QueueTrackDto> = emptyList()
    private var allNextUris: List<QueueTrackDto> = emptyList()

    private var unloadedPreviousHead: List<QueueTrackDto> = emptyList()
    private var unloadedNextTail: List<QueueTrackDto> = emptyList()

    private var previousLoadJob: Job? = null
    private var nextLoadJob: Job? = null

    fun toggleShuffle() {
        viewModelScope.launch {
            if (!playbackStateHolder.localPlaybackAllowed) {
                spirc.shuffle(!playbackStateHolder.state.value.shuffleEnabled)
                return@launch
            }
            val newValue = !isShuffling.value
            settingsRepository.setShuffle(newValue)
            spirc.shuffle(newValue)
            loadQueue(currentAudio.value)
        }
    }

    fun toggleRepeat() {
        viewModelScope.launch {
            if (!playbackStateHolder.localPlaybackAllowed) {
                val next = playbackStateHolder.state.value.repeatMode.next()
                spirc.repeat(next.repeat, next.repeatTrack)
                return@launch
            }
            val current = settingsRepository.repeatMode.first()
            val next = current.next()
            settingsRepository.setRepeat(next.repeat)
            settingsRepository.setRepeatTrack(next.repeatTrack)
            spirc.repeat(next.repeat, next.repeatTrack)
        }
    }

    fun clearManualQueue() {
        val state = _queueState.value
        val activeUri = currentAudio.value?.uri
        val actualCurrentIdx = activeUri?.let { uri -> state.tracks.indexOfFirst { it.audio.uri == uri } } ?: -1
        val kept = state.tracks.filterIndexed { index, entry ->
            (actualCurrentIdx >= 0 && index <= actualCurrentIdx) || !entry.isQueue
        }
        unloadedNextTail = unloadedNextTail.filterNot { it.isQueue }
        setQueueEntries(kept, if (actualCurrentIdx >= 0) actualCurrentIdx else 0)
        debouncedSaveToRepository(kept)
    }

    val currentTrackEntry: QueueEntry?
        get() = _queueState.value.tracks.getOrNull(_queueState.value.currentIndex)

    suspend fun loadQueue(currentAudio: PlayableAudio?) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                _queueState.update { it.copy(isLoading = true, error = null) }

                allPreviousUris = loadPreviousUris()
                allNextUris = loadNextUris()

                val currentIndex = allPreviousUris.size
                val total =
                    allPreviousUris.size + (if (currentAudio != null) 1 else 0) + allNextUris.size

                val half = INITIAL_LOAD_SIZE / 2
                val startIndex = max(0, currentIndex - half)
                val endIndex = min(total, currentIndex + half + 1)

                val initialEntries = loadAudioInRange(startIndex, endIndex, currentAudio)

                unloadedPreviousHead = allPreviousUris.take(startIndex)
                val loadedNextCount = max(0, endIndex - allPreviousUris.size - 1)
                unloadedNextTail = allNextUris.drop(loadedNextCount)

                _queueState.update {
                    it.copy(
                        tracks = initialEntries,
                        currentIndex = initialEntries
                            .indexOfFirst { entry -> currentAudio != null && entry.audio.uri == currentAudio.uri }
                            .let { idx -> if (idx >= 0) idx else 0 },
                        totalSize = total,
                        loadedRange = startIndex until endIndex,
                        isLoading = false,
                        isLoadingPrevious = false,
                        isLoadingNext = false,
                        error = null
                    )
                }
            } catch (e: Exception) {
                _queueState.update { it.copy(isLoading = false, error = e.message) }
            }
        }.join()
    }

    fun onScrollPositionChanged(
        firstVisibleIndex: Int,
        lastVisibleIndex: Int,
        currentAudio: PlayableAudio?
    ) {
        val state = _queueState.value
        if (state.isLoading || state.tracks.isEmpty()) return
        if (state.isLoadingPrevious || state.isLoadingNext) return

        val loadedRange = state.loadedRange
        val canonicalFirst = loadedRange.first + firstVisibleIndex
        val canonicalLast = loadedRange.first + lastVisibleIndex

        if (canonicalFirst < loadedRange.first + PREFETCH_THRESHOLD && loadedRange.first > 0) {
            loadPreviousPage(currentAudio)
        } else if (canonicalLast > loadedRange.last - PREFETCH_THRESHOLD && loadedRange.last + 1 < state.totalSize) {
            loadNextPage(currentAudio)
        }
    }

    private fun loadPreviousPage(currentAudio: PlayableAudio?) {
        if (previousLoadJob?.isActive == true) return
        previousLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val state = _queueState.value
                val currentRange = state.loadedRange
                val newStartIndex = max(0, currentRange.first - PAGE_SIZE)
                if (newStartIndex >= currentRange.first) return@launch

                _queueState.update { it.copy(isLoadingPrevious = true, error = null) }

                val newEntries = loadAudioInRange(newStartIndex, currentRange.first, currentAudio)

                unloadedPreviousHead = unloadedPreviousHead.drop(newEntries.size)

                _queueState.update { current ->
                    current.copy(
                        tracks = newEntries + current.tracks,
                        currentIndex = current.currentIndex + newEntries.size,
                        loadedRange = newStartIndex until current.loadedRange.last,
                        isLoadingPrevious = false
                    )
                }
            } catch (e: Exception) {
                _queueState.update { it.copy(isLoadingPrevious = false, error = e.message) }
            }
        }
    }

    private fun loadNextPage(currentAudio: PlayableAudio?) {
        if (nextLoadJob?.isActive == true) return
        nextLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val state = _queueState.value
                val currentRange = state.loadedRange
                val newEndIndex = min(state.totalSize, currentRange.last + PAGE_SIZE)
                if (newEndIndex <= currentRange.last + 1) return@launch

                _queueState.update { it.copy(isLoadingNext = true, error = null) }

                val newEntries = loadAudioInRange(currentRange.last, newEndIndex, currentAudio)

                unloadedNextTail = unloadedNextTail.drop(newEntries.size)

                _queueState.update { current ->
                    current.copy(
                        tracks = current.tracks + newEntries,
                        loadedRange = current.loadedRange.first until newEndIndex,
                        isLoadingNext = false
                    )
                }
            } catch (e: Exception) {
                _queueState.update { it.copy(isLoadingNext = false, error = e.message) }
            }
        }
    }

    private suspend fun loadAudioInRange(
        startIndex: Int,
        endIndex: Int,
        currentAudio: PlayableAudio?
    ): List<QueueEntry> = withContext(Dispatchers.IO) {

        // 3. Keep track of the full DTO to preserve the isQueue value
        val urisToLoad = mutableListOf<Pair<Int, QueueTrackDto>>()
        val currentTrackIndex = allPreviousUris.size

        for (i in startIndex until endIndex) {
            when {
                i < allPreviousUris.size -> {
                    urisToLoad += i to allPreviousUris[i]
                }

                i == currentTrackIndex && currentAudio != null -> {
                    // Current audio is already loaded.
                }

                i > currentTrackIndex -> {
                    val nextIndex = i - currentTrackIndex - 1

                    if (nextIndex < allNextUris.size) {
                        urisToLoad += i to allNextUris[nextIndex]
                    }
                }
            }
        }

        // 4. Extract the string URI from the DTO for metadata fetching
        val trackUris = urisToLoad
            .filter { (_, dto) -> dto.uri.startsWith("spotify:track:") }
            .map { (_, dto) -> dto.uri }

        val episodeUris = urisToLoad
            .filter { (_, dto) -> !dto.uri.startsWith("spotify:track:") }
            .map { (_, dto) -> dto.uri }

        val tracks = runCatching {
            metadata.getTrackMetadata(trackUris)
        }.getOrDefault(emptyList())

        val episodes = runCatching {
            metadata.getEpisodeMetadata(episodeUris)
        }.getOrDefault(emptyList())

        val tracksByUri = tracks.associateBy { it.uri }

        val episodesByUri = episodes
            .mapIndexedNotNull { index, episode ->
                episodeUris.getOrNull(index)?.let { uri ->
                    uri to episode
                }
            }
            .toMap()

        buildList {
            for (i in startIndex until endIndex) {
                when {
                    i < allPreviousUris.size -> {
                        val dto = allPreviousUris[i]

                        // 5. Pass dto.isQueue down to QueueEntry
                        tracksByUri[dto.uri]?.let {
                            add(QueueEntry(nextId(), it.toPlayableAudio(), dto.isQueue))
                        }

                        episodesByUri[dto.uri]?.let {
                            add(QueueEntry(nextId(), it.toPlayableAudio(), dto.isQueue))
                        }
                    }

                    i == currentTrackIndex -> {
                        currentAudio?.let {
                            // Current playing track usually isn't marked as "in queue"
                            add(QueueEntry(nextId(), it, false))
                        }
                    }

                    i > currentTrackIndex -> {
                        val nextIndex = i - currentTrackIndex - 1

                        if (nextIndex < allNextUris.size) {
                            val dto = allNextUris[nextIndex]

                            tracksByUri[dto.uri]?.let {
                                add(QueueEntry(nextId(), it.toPlayableAudio(), dto.isQueue))
                            }

                            episodesByUri[dto.uri]?.let {
                                add(QueueEntry(nextId(), it.toPlayableAudio(), dto.isQueue))
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun syncQueueToSpirc() = withContext(Dispatchers.IO) {
        val state = _queueState.value

        // 6. Map the loaded tracks back into QueueTrackDtos so pagination retains the isQueue flag
        val loadedPreviousUris = state.tracks.take(state.currentIndex).map { QueueTrackDto(it.audio.uri, it.isQueue) }
        val loadedNextUris = state.tracks.drop(state.currentIndex + 1).map { QueueTrackDto(it.audio.uri, it.isQueue) }

        val newPreviousUris = unloadedPreviousHead + loadedPreviousUris
        val newNextUris = loadedNextUris + unloadedNextTail

        // Keep local caches in sync so pagination still works correctly
        allPreviousUris = newPreviousUris
        allNextUris = newNextUris

        try {
            // 7. Strip the DTO down to raw URIs for Spirc (assuming it still only takes Array<String>)
            spirc.setQueue(newNextUris.map { it.uri }.toTypedArray(), currentTrackEntry?.audio?.uri)
        } catch (e: Exception) {
            _queueState.update { it.copy(error = e.message) }
        }
    }

    fun setQueueEntries(
        entries: List<QueueEntry>,
        startIndex: Int = _queueState.value.currentIndex
    ) {
        if (entries.isEmpty()) {
            _queueState.value = QueueState()
            return
        }
        val safeIndex = startIndex.coerceIn(0, entries.size - 1)
        _queueState.value = QueueState(
            tracks = entries,
            currentIndex = safeIndex,
            totalSize = unloadedPreviousHead.size + entries.size + unloadedNextTail.size,
            loadedRange = unloadedPreviousHead.size until (unloadedPreviousHead.size + entries.size)
        )
        viewModelScope.launch { syncQueueToSpirc() }
    }

    fun debouncedSaveToRepository(entries: List<QueueEntry>) {
        viewModelScope.launch {
            val queue = SavedQueue(
                id = "current",
                name = "Current Queue",
                trackUris = entries.map { it.audio.uri },
                currentIndex = _queueState.value.currentIndex
            )
            savedQueueRepository.debouncedSaveQueue(queue)
        }
    }

    private suspend fun loadPreviousUris(): List<QueueTrackDto> = withContext(Dispatchers.IO) {
        try {
            spirc.previousTracks()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun loadNextUris(): List<QueueTrackDto> = withContext(Dispatchers.IO) {
        try {
            spirc.nextTracks()
        } catch (e: Exception) {
            emptyList()
        }
    }

    override fun onCleared() {
        super.onCleared()
        previousLoadJob?.cancel()
        nextLoadJob?.cancel()
    }
}

data class QueueState(
    val tracks: List<QueueEntry> = emptyList(),
    val currentIndex: Int = 0,
    val totalSize: Int = 0,
    val loadedRange: IntRange = 0 until 0,
    val isLoading: Boolean = false,
    val isLoadingPrevious: Boolean = false,
    val isLoadingNext: Boolean = false,
    val error: String? = null
)
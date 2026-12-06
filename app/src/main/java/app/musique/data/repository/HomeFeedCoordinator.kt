package app.musique.data.repository

import app.musique.core.home.HomeChip
import app.musique.core.home.HomeFeed
import app.musique.core.home.HomeFeedClient
import app.musique.core.home.HomeItem
import app.musique.core.home.HomeSection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Spotify's home exactly as served for one facet: chips, shortcuts grid, then every shelf in order. */
data class HomeFeedState(
    val lease: CollectionLease? = null,
    /** The chip the user picked; empty is "All". */
    val facet: String = "",
    val greeting: String = "",
    val chips: List<HomeChip> = emptyList(),
    val shortcuts: List<HomeItem> = emptyList(),
    val sections: List<HomeSection> = emptyList(),
    val refreshing: Boolean = false,
    val error: String? = null,
    val partial: Boolean = false,
) {
    val hasContent: Boolean get() = shortcuts.isNotEmpty() || sections.isNotEmpty()
}

/** Every publication, including cancelled blocking JNI results, belongs to one playback lease. */
class HomeFeedCoordinator(
    private val client: HomeFeedClient,
    private val sessions: CollectionSessionState,
    scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(HomeFeedState())
    val state = _state.asStateFlow()
    private val refreshes = MutableStateFlow(0L)
    private val facet = MutableStateFlow("")
    /** Chips stay on screen while another facet loads; Spotify sends them with every feed. */
    private var lastChips: List<HomeChip> = emptyList()
    /** The (revision, facet) already on screen after Spotify fell back from an unknown facet. */
    private var served: Pair<Long, String>? = null

    init {
        scope.launch {
            sessions.current.onEach { lease ->
                // Clear before collectLatest waits for a blocking old JNI call to unwind.
                lastChips = emptyList()
                served = null
                _state.value = HomeFeedState(lease = lease, facet = facet.value, refreshing = lease != null)
            }.collectLatest { lease ->
                if (lease == null) return@collectLatest
                combine(refreshes, facet) { revision, chip -> revision to chip }.collectLatest refresh@{ (revision, chip) ->
                    // Spotify already served this facet for this revision; do not fetch it twice.
                    if (served == (revision to chip)) return@refresh
                    publish(lease) {
                        if (it.facet == chip) it.copy(refreshing = true, error = null)
                        // A different chip replaces the shelves instead of showing the old facet under it.
                        else HomeFeedState(lease = lease, facet = chip, chips = lastChips, refreshing = true)
                    }
                    val retries = listOf(3000L, 10000L, 30000L)
                    var attempt = 0
                    while (true) {
                        try {
                            val feed: HomeFeed = client.home(lease.session, chip)
                            currentCoroutineContext().ensureActive()
                            sessions.ensureSource(lease, feed.session)
                            if (revision != refreshes.value || chip != facet.value) return@refresh
                            if (feed.chips.isNotEmpty()) lastChips = feed.chips
                            publish(lease) { HomeFeedState(
                                lease = lease,
                                // Spotify drops an unknown facet; show the chip it actually served.
                                facet = feed.facet,
                                greeting = feed.greeting,
                                chips = feed.chips.ifEmpty { lastChips },
                                shortcuts = feed.shortcuts,
                                sections = feed.sections,
                                partial = feed.warnings.isNotEmpty(),
                            ) }
                            if (feed.facet != chip) {
                                served = revision to feed.facet
                                facet.value = feed.facet
                            }
                            break
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) {
                            sessions.ensureCurrent(lease)
                            if (revision != refreshes.value || chip != facet.value) return@refresh
                            publish(lease) { it.copy(error = error.message ?: "Could not load home") }
                            if (attempt == retries.size) {
                                publish(lease) { it.copy(refreshing = false) }
                                break
                            }
                            delay(retries[attempt++])
                        }
                    }
                }
            }
        }
    }

    fun refresh() { refreshes.value += 1 }

    /** Pick a chip; picking the selected chip again goes back to "All", as on Spotify. */
    fun selectFacet(id: String) {
        facet.update { current -> if (current == id) "" else id }
    }

    private fun publish(lease: CollectionLease, transform: (HomeFeedState) -> HomeFeedState) {
        _state.update { if (it.lease == lease && sessions.current.value == lease) transform(it) else it }
    }
}

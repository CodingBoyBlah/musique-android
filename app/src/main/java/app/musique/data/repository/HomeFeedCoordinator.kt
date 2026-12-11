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
    val accountId: String? = lease?.session?.accountId,
) {
    val hasContent: Boolean get() = shortcuts.isNotEmpty() || sections.isNotEmpty()
}

/** Every publication, including cancelled blocking JNI results, belongs to one playback lease. */
class HomeFeedCoordinator(
    private val client: HomeFeedClient,
    private val sessions: CollectionSessionState,
    private val cache: LandingPageCache,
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
            var hadSession = false
            sessions.current.onEach { lease ->
                // Clear before collectLatest waits for a blocking old JNI call to unwind.
                served = null
                val previous = _state.value
                if (lease != null && previous.accountId == lease.session.accountId) {
                    _state.value = previous.copy(lease = lease)
                } else {
                    lastChips = emptyList()
                    _state.value = HomeFeedState(lease = lease, facet = facet.value, refreshing = lease != null)
                }
            }.collectLatest { lease ->
                if (lease == null) {
                    if (!hadSession) {
                        val account = cache.startupAccount() ?: return@collectLatest
                        val cached = cache.home(account, facet.value) ?: return@collectLatest
                        if (sessions.current.value == null) {
                            lastChips = cached.chips
                            _state.value = cached.toState(null)
                        }
                    }
                    return@collectLatest
                }
                hadSession = true
                combine(refreshes, facet) { revision, chip -> revision to chip }.collectLatest refresh@{ (revision, chip) ->
                    // Spotify already served this facet for this revision; do not fetch it twice.
                    if (served == (revision to chip)) return@refresh
                    publish(lease) {
                        if (it.facet == chip) it.copy(refreshing = true, error = null)
                        // A different chip replaces the shelves instead of showing the old facet under it.
                        else HomeFeedState(lease = lease, facet = chip, chips = lastChips, refreshing = true)
                    }
                    if (!_state.value.hasContent) {
                        val cached = cache.home(lease.session.accountId, chip)
                        if (cached != null) {
                            lastChips = cached.chips.ifEmpty { lastChips }
                            publish(lease) { cached.toState(lease) }
                        }
                    } else if (revision == 0L) {
                        publish(lease) { it.copy(refreshing = false) }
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
                            publish(lease) { feed.toState(lease) }
                            if (feed.warnings.isEmpty()) cache.saveHome(feed)
                            if (feed.facet != chip && revision == refreshes.value && chip == facet.value) {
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

    private fun HomeFeed.toState(lease: CollectionLease?) = HomeFeedState(
        lease = lease,
        facet = facet,
        greeting = greeting,
        chips = chips.ifEmpty { lastChips },
        shortcuts = shortcuts,
        sections = sections,
        partial = warnings.isNotEmpty(),
        accountId = session.accountId,
    )

    fun refresh() { refreshes.value += 1 }

    /** Pick a chip; picking the selected chip again goes back to "All", as on Spotify. */
    fun selectFacet(id: String) {
        facet.update { current -> if (current == id) "" else id }
    }

    private fun publish(lease: CollectionLease, transform: (HomeFeedState) -> HomeFeedState) {
        _state.update { if (it.lease == lease && sessions.current.value == lease) transform(it) else it }
    }
}

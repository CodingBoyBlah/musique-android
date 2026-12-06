package app.musique.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.home.HomeItem
import app.musique.core.home.HomeSectionClient
import app.musique.core.home.playHomeItem
import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.CollectionLease
import app.musique.data.repository.CollectionSessionState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HomeSectionUiState(
    val lease: CollectionLease? = null,
    val title: String = "",
    val subtitle: String = "",
    val items: List<HomeItem> = emptyList(),
    val nextOffset: Int? = 0,
    val loading: Boolean = false,
    val error: Boolean = false,
)

/** A home shelf's "Show all" page, paged from Spotify exactly as the web player pages it. */
@HiltViewModel
class HomeSectionViewModel @Inject constructor(
    private val client: HomeSectionClient,
    private val sessions: CollectionSessionState,
    private val spirc: SpircWrapper,
) : ViewModel() {
    private val _state = MutableStateFlow(HomeSectionUiState())
    val state = _state.asStateFlow()
    private var uri: String? = null
    private var job: Job? = null

    fun load(sectionUri: String, title: String) {
        if (uri == sectionUri) return
        uri = sectionUri
        job?.cancel()
        _state.value = HomeSectionUiState(lease = sessions.current.value, title = title)
        loadMore()
    }

    fun retry() {
        _state.update { it.copy(error = false, lease = sessions.current.value) }
        loadMore()
    }

    fun loadMore() {
        val sectionUri = uri ?: return
        val current = _state.value
        val offset = current.nextOffset ?: return
        if (current.loading || current.error) return
        val lease = sessions.current.value ?: run {
            _state.update { it.copy(error = true) }
            return
        }
        _state.update { it.copy(loading = true, lease = lease) }
        job = viewModelScope.launch {
            try {
                val page = client.page(lease.session, sectionUri, offset)
                sessions.ensureSource(lease, page.session)
                _state.update { state ->
                    if (state.lease != lease) return@update state
                    state.copy(
                        title = page.section.title.ifBlank { state.title },
                        subtitle = page.section.subtitle,
                        items = state.items + page.section.items,
                        // Stop when Spotify sends no more, or repeats itself.
                        nextOffset = page.nextOffset?.toInt()?.takeIf { it > offset && page.section.items.isNotEmpty() },
                        loading = false,
                    )
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(loading = false) }
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(loading = false, error = true) }
            }
        }
    }

    fun play(item: HomeItem) {
        if (_state.value.lease == null || sessions.current.value != _state.value.lease) return
        spirc.playHomeItem(item)
    }
}

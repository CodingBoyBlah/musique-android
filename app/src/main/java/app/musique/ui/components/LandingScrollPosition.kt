package app.musique.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember

@Composable
internal fun KeepLandingScrollPosition(listState: LazyListState, itemKeys: List<String>?) {
    val previous = remember(listState) { LandingItemOrder() }
    SideEffect {
        if (itemKeys != null && previous.keys != null && itemKeys != previous.keys) {
            val index = listState.firstVisibleItemIndex
            val anchor = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
            val newIndex = anchor?.let(itemKeys::indexOf) ?: -1
            if (newIndex >= 0 && newIndex != index) {
                // Override Compose's key-based scroll anchoring for the incoming layout.
                listState.requestScrollToItem(index, listState.firstVisibleItemScrollOffset)
            }
        }
        previous.keys = itemKeys
    }
}

private class LandingItemOrder(var keys: List<String>? = null)

/** Preserve distinct keys if Spotify repeats a section or omits its URI. */
internal fun <T> List<T>.landingItemKeys(identity: (T) -> String): List<String> {
    val occurrences = mutableMapOf<String, Int>()
    return map { item ->
        val id = identity(item)
        val occurrence = occurrences.getOrDefault(id, 0)
        occurrences[id] = occurrence + 1
        "$id#$occurrence"
    }
}

package se.martin.hinna.ui.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import se.martin.hinna.Container
import se.martin.hinna.container
import se.martin.hinna.model.Stop
import se.martin.hinna.ui.common.ErrorBanner

data class SearchState(val results: List<Stop> = emptyList(), val loading: Boolean = false, val error: String? = null)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class SearchViewModel(private val c: Container) : ViewModel() {
    val query = MutableStateFlow("")
    val state = query.debounce(250).flatMapLatest { q ->   // flatMapLatest cancels the previous request
        flow {
            if (q.trim().length < 2) { emit(SearchState()); return@flow }
            emit(SearchState(loading = true))
            emit(runCatching { SearchState(c.backend.searchStops(q.trim())) }.getOrElse { SearchState(error = it.message) })
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchState())

    fun toggle(s: Stop) = viewModelScope.launch { c.favorites.toggle(s) }
}

@Composable
fun SearchScreen(onStop: (Stop) -> Unit) {
    val c = LocalContext.current.container
    val vm: SearchViewModel = viewModel { SearchViewModel(c) }
    val q by vm.query.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val favs by c.favorites.favorites.collectAsStateWithLifecycle(emptyList())
    val favKeys = favs.map { it.key() }.toSet()

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        OutlinedTextField(
            value = q, onValueChange = { vm.query.value = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), leadingIcon = { Icon(Icons.Default.Search, null) },
            placeholder = { Text("Search stops in Sweden and Norway") },
        )
        state.error?.let { ErrorBanner(it, Modifier.padding(top = 8.dp)) }
        val list = if (q.isBlank()) favs else state.results
        if (q.isBlank() && favs.isNotEmpty()) Text("★ Favorites", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            items(list, key = { it.key() }) { s ->
                Row(Modifier.fillMaxWidth().clickable { onStop(s) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${s.flag} ${s.name}")
                        Text(s.modeSet.joinToString(" ") { it.emoji }, style = MaterialTheme.typography.bodySmall)
                    }
                    val fav = s.key() in favKeys
                    IconButton(onClick = { vm.toggle(s) }) {
                        Icon(Icons.Default.Star, if (fav) "Remove favorite" else "Add favorite", tint = if (fav) Color(0xFFFFB300) else Color.Gray)
                    }
                }
                HorizontalDivider()
            }
            if (!state.loading && q.trim().length >= 2 && state.results.isEmpty() && state.error == null) item {
                Text("No stops found", Modifier.padding(16.dp), color = Color.Gray)
            }
        }
    }
}

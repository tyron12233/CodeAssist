package dev.ide.core.backend

import dev.ide.core.BackendContext
import dev.ide.ui.backend.IndexUiStatus
import dev.ide.ui.backend.SearchService
import dev.ide.ui.backend.SymbolHit
import dev.ide.ui.backend.UiSearchOptions
import dev.ide.ui.backend.UiTextMatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** [SearchService] over the engine's index: live status + go-to-symbol / member / full-text search. */
internal class SearchBackend(private val ctx: BackendContext) : SearchService {
    override val indexStatus: StateFlow<IndexUiStatus> =
        ctx.engineFlow(IndexUiStatus()) { it.indexStatus }

    override fun reindex() = ctx.services.reindex()

    // Both query on-disk index segments: off the caller's dispatcher, which is the UI's for the command palette.
    // The language servers are asked at the same time on IO (they block on another process), and a query the
    // palette drops cancels their requests rather than holding a thread until the budget runs out.
    override suspend fun searchSymbols(query: String, limit: Int): List<SymbolHit> = coroutineScope {
        val search = ctx.services.search
        val job = coroutineContext[Job]
        val cancel = { job?.ensureActive() ?: Unit }
        val served = async(Dispatchers.IO) { runCatching { search.serverSymbols(query, limit, cancel) }.getOrDefault(emptyList()) }
        val indexed = withContext(Dispatchers.Default) { search.indexedSymbols(query, limit) }
        search.mergeSymbols(query, indexed, served.await(), limit).map {
            SymbolHit(it.name, it.container ?: it.kind, it.kind, it.path, it.offset)
        }
    }

    override suspend fun searchMembers(query: String, limit: Int): List<SymbolHit> = withContext(Dispatchers.Default) {
        ctx.services.search.searchMembers(query, limit).map {
            SymbolHit(it.name, it.owner.substringAfterLast('.'), it.kind, null, null)
        }
    }

    // Walks/reads files — keep off the caller's (possibly UI) dispatcher.
    override suspend fun findInFiles(
        query: String,
        options: UiSearchOptions,
        limit: Int
    ): List<UiTextMatch> =
        withContext(Dispatchers.IO) { ctx.services.search.findInFiles(query, options, limit) }
}

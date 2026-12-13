package dev.ide.ui.backend

import kotlinx.coroutines.flow.StateFlow

/** The workspace index status + symbol/member/text search. */
interface SearchService {
    /** Live indexing status, for the status chip + console detail. */
    val indexStatus: StateFlow<IndexUiStatus>

    /** Go-to-symbol over project declarations (navigable: filePath + offset). */
    suspend fun searchSymbols(query: String, limit: Int = 50): List<SymbolHit>

    /** Member search across the classpath (informational; owner in [SymbolHit.detail]). */
    suspend fun searchMembers(query: String, limit: Int = 50): List<SymbolHit>

    /** Full-text find-in-files across the workspace's source/resource files. */
    suspend fun findInFiles(query: String, options: UiSearchOptions = UiSearchOptions(), limit: Int = 200): List<UiTextMatch> = emptyList()

    /** Re-invalidate and rebuild the workspace indexes from scratch (the "Re-index" action). */
    fun reindex() {}
}

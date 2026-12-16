package com.mrndstvndv.search.provider

import com.mrndstvndv.search.provider.model.ProviderResult
import com.mrndstvndv.search.provider.model.Query
import com.mrndstvndv.search.provider.model.SearchTrigger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

interface Provider {
    /** Unique provider identifier (e.g., "app-list"). */
    val id: String

    /** Human readable name shown in settings or logs. */
    val displayName: String

    /**
     * Optional flow that emits when results should be refreshed.
     * Providers can emit to this flow to signal that the UI should re-query.
     */
    val refreshSignal: SharedFlow<Unit>
        get() = MutableSharedFlow() // Default: never emits

    /** Trigger entries exposed by this provider. */
    val triggers: List<SearchTrigger>
        get() = emptyList()

    /**
     * Whether this provider executes purely in memory (< ~1 ms) and can run on the fast lane
     * with 0 ms debounce. Slow I/O/SQLite/IPC providers return false.
     */
    val isInMemoryFast: Boolean
        get() = true

    /** Optional initialization hook for heavy setup. */
    fun initialize() {}

    /** Returns true when this provider is interested in the current query. */
    fun canHandle(query: Query): Boolean

    /** Resolves zero or more results for the current query. */
    suspend fun query(query: Query): List<ProviderResult>

    /** Cleanup hook for disposing resources, if needed. */
    fun dispose() {}
}

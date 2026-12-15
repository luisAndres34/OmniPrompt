package com.mrndstvndv.search.provider.apps

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.os.UserManager
import android.util.Log
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import com.mrndstvndv.search.BuildConfig
import com.mrndstvndv.search.R
import com.mrndstvndv.search.alias.AliasEntry
import com.mrndstvndv.search.alias.AliasRepository
import com.mrndstvndv.search.alias.AppLaunchAliasTarget
import com.mrndstvndv.search.provider.Provider
import com.mrndstvndv.search.provider.ProviderRankingRepository
import com.mrndstvndv.search.provider.apps.models.AppInfo
import com.mrndstvndv.search.provider.model.ProviderResult
import com.mrndstvndv.search.provider.model.Query
import com.mrndstvndv.search.provider.settings.AppSearchSettings
import com.mrndstvndv.search.provider.settings.ProviderSettingsRepository
import com.mrndstvndv.search.util.FuzzyMatcher
import com.mrndstvndv.search.util.TypoFallbackMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withContext

class AppListProvider(
    private val context: Context,
    private val settingsRepository: ProviderSettingsRepository<AppSearchSettings>,
    private val appListRepository: AppListRepository,
    private val scope: CoroutineScope,
    private val recentAppsRepository: RecentAppsRepository,
    private val aliasRepository: AliasRepository,
    private val rankingRepository: ProviderRankingRepository,
) : Provider {
    override val id: String = "app-list"
    override val displayName: String = context.getString(R.string.provider_applications)
    override val refreshSignal: SharedFlow<Unit> =
        appListRepository
            .catalog
            .drop(1)
            .map { Unit }
            .shareIn(
                scope = scope,
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
                replay = 0,
            )

    private val packageManager = context.packageManager
    private val userManager = context.getSystemService(Context.USER_SERVICE) as UserManager
    private val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
    private val queryCacheLock = Any()
    private var queryCache: AppQueryCacheState? = null
    private val aliasCacheLock = Any()
    private var cachedAliasEntries: List<AliasEntry>? = null
    private var cachedAliasNames: AppAliasNames = emptyMap()

    override fun canHandle(query: Query): Boolean = !query.isBlank

    override suspend fun query(query: Query): List<ProviderResult> {
        val queryStartNs = if (BuildConfig.DEBUG) System.nanoTime() else 0L
        val normalized = query.trimmedText
        val catalog = appListRepository.catalog.value
        val allApps = catalog.apps
        val settings = settingsRepository.value
        val includePackageName = settings.includePackageName
        val aiEnabled = settings.aiAssistantQueriesEnabled

        val installedPackages = catalog.packageNames

        // Check for "ask <assistant> <query>" OR "<assistant> <query>" pattern
        val askMatch =
            if (aiEnabled) {
                parseAskQuery(normalized, installedPackages)
                    ?: parseDirectAiQuery(normalized, installedPackages)
            } else {
                null
            }

        val matches: List<ScoredApp> =
            if (normalized.isBlank()) {
                clearQueryCache()
                // No query - return all apps with zero score
                allApps.map {
                    ScoredApp(
                        it,
                        0,
                        emptyList(),
                        emptyList(),
                    )
                }
            } else if (askMatch != null) {
                clearQueryCache()
                // When "ask <assistant>" is detected, only show that assistant's app
                allApps.filter { it.packageName == askMatch.assistant.packageName }.map {
                    ScoredApp(it, 100, emptyList(), emptyList())
                }
            } else {
                val queryLower = normalized.lowercase()
                scoreWithIncrementalNarrowing(
                    queryLower = queryLower,
                    includePackageName = includePackageName,
                    catalog = catalog,
                )
            }

        val limited = matches.take(MAX_RESULTS)
        val results = mutableListOf<ProviderResult>()

        for (scoredApp in limited) {
            val entry = scoredApp.app

            // Check if this app should be transformed into an AI query result
            val isAiQueryResult =
                askMatch != null && entry.packageName == askMatch.assistant.packageName

            // Determine title, subtitle, and action based on whether this is an AI query
            val title: String
            val subtitle: String
            val action: suspend () -> Unit

            if (isAiQueryResult && askMatch!!.query.isNotEmpty()) {
                // "ask gemini <query>" - send query to AI
                title = context.getString(R.string.app_search_ai_result_title, askMatch.query)
                subtitle = askMatch.assistant.displayName
                action = {
                    withContext(Dispatchers.Main) {
                        val intent = buildAiQueryIntent(askMatch.assistant, askMatch.query)
                        context.startActivity(
                            intent.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                        )
                    }
                }
            } else {
                // Normal app launch (or "ask gemini" with no query)
                title = entry.label
                subtitle =
                    scoredApp.matchedAlias?.let { context.getString(R.string.alias_app_subtitle, it) }
                        ?: entry.packageName
                action = {
                    recentAppsRepository.recordLaunch(entry.packageName, entry.userSerialNumber)
                    withContext(Dispatchers.Main) {
                        val userHandle =
                            userManager.getUserForSerialNumber(entry.userSerialNumber)
                                ?: android.os.Process.myUserHandle()
                        val activities = launcherApps.getActivityList(entry.packageName, userHandle)
                        val activityInfo = activities.firstOrNull()
                        if (activityInfo != null) {
                            launcherApps.startMainActivity(
                                activityInfo.componentName,
                                userHandle,
                                null,
                                null,
                            )
                        } else {
                            val launchIntent =
                                packageManager.getLaunchIntentForPackage(entry.packageName)
                            if (launchIntent != null) {
                                context.startActivity(
                                    launchIntent.apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            val cachedIcon = appListRepository.getCachedIcon(entry.packageName, entry.userSerialNumber)
            results +=
                ProviderResult(
                    id = "$id:${entry.packageName}:${entry.userSerialNumber}",
                    title = title,
                    subtitle = subtitle,
                    icon = cachedIcon,
                    defaultVectorIcon = Icons.Outlined.Android,
                    iconLoader =
                        if (cachedIcon != null) {
                            null
                        } else {
                            {
                                appListRepository.getIcon(entry.packageName, entry.userSerialNumber)
                            }
                        },
                    providerId = id,
                    extras = mapOf(EXTRA_PACKAGE_NAME to entry.packageName),
                    onSelect = action,
                    aliasTarget =
                        AppLaunchAliasTarget(
                            entry.packageName,
                            entry.label,
                            entry.userSerialNumber,
                        ),
                    isAlias = scoredApp.matchedAlias != null,
                    keepOverlayUntilExit = true,
                    matchedTitleIndices =
                        if (isAiQueryResult) {
                            emptyList()
                        } else {
                            scoredApp.matchedTitleIndices
                        },
                    matchedSubtitleIndices =
                        if (isAiQueryResult) {
                            emptyList()
                        } else {
                            scoredApp.matchedSubtitleIndices
                        },
                )
        }
        if (BuildConfig.DEBUG) {
            val elapsedUs = (System.nanoTime() - queryStartNs) / 1_000L
            Log.d("SearchPerf", "AppListProvider.query len=${normalized.length} apps=${allApps.size} results=${results.size} took=${elapsedUs}us")
        }
        return results
    }

    private fun getCachedAliasNames(): AppAliasNames {
        val currentAliases = aliasRepository.aliases.value
        synchronized(aliasCacheLock) {
            val cachedEntries = cachedAliasEntries
            if (cachedEntries === currentAliases || cachedEntries == currentAliases) {
                return cachedAliasNames
            }
            return buildAppAliasNames(currentAliases).also {
                cachedAliasEntries = currentAliases
                cachedAliasNames = it
            }
        }
    }

    private suspend fun scoreWithIncrementalNarrowing(
        queryLower: String,
        includePackageName: Boolean,
        catalog: AppCatalog,
    ): List<ScoredApp> {
        val aliasNames = getCachedAliasNames()
        val previousCache = synchronized(queryCacheLock) { queryCache }
        val candidateApps =
            selectAppSearchCandidates(
                queryLower = queryLower,
                includePackageName = includePackageName,
                catalog = catalog,
                previousCache = previousCache,
                aliasNames = aliasNames,
            )

        // Subsequence matching is prefix-monotonic: extending a query cannot revive a prior miss.
        val coroutineContext = currentCoroutineContext()
        val scoreResult =
            scoreTopApps(
                apps = candidateApps,
                queryLower = queryLower,
                includePackageName = includePackageName,
                aliasNames = aliasNames,
                limit = MAX_RESULTS,
                onEachCandidate = { coroutineContext.ensureActive() },
            )

        synchronized(queryCacheLock) {
            queryCache =
                AppQueryCacheState(
                    generation = catalog.generation,
                    includePackageName = includePackageName,
                    queryLower = queryLower,
                    matchedApps = scoreResult.allMatchedApps,
                    aliasNames = aliasNames,
                )
        }

        if (scoreResult.topScored.isNotEmpty()) return scoreResult.topScored

        // Nothing at all from the fast, strict-subsequence path — try a
        // typo-tolerant fallback over the full catalog before giving up.
        // Only runs when there's nothing else to show, so it never slows
        // down the common case.
        return TypoFallbackMatcher.match(
            queryLower = queryLower,
            candidates = catalog.apps,
            labelOf = { it.labelLower },
            frequencyOf = { app -> rankingRepository.getGlobalResultFrequency(appFrequencyId(app)) },
        ).map { candidate ->
            ScoredApp(
                app = candidate.item,
                // Only ever sorted/displayed as a standalone fallback list
                // (never merged with real FuzzyMatcher scores), so the exact
                // scale doesn't matter — only relative ordering, which
                // TypoFallbackMatcher already computed correctly.
                score = -candidate.distance,
                matchedTitleIndices = emptyList(),
                matchedSubtitleIndices = emptyList(),
            )
        }
    }

    /** Must match the id format used for the real ProviderResult built for this app, below. */
    private fun appFrequencyId(app: AppInfo): String = "$id:${app.packageName}:${app.userSerialNumber}"

    private fun clearQueryCache() {
        synchronized(queryCacheLock) { queryCache = null }
    }

    /**
     * Parses "ask <assistant> <query>" pattern. Returns null if pattern doesn't match or assistant
     * app isn't installed.
     */
    private fun parseAskQuery(
        query: String,
        installedPackages: Set<String>,
    ): AskMatch? {
        if (!query.startsWith("ask ", ignoreCase = true)) return null
        val afterAsk = query.drop(4).trimStart() // Remove "ask "
        if (afterAsk.isBlank()) return null

        val triggerToken = afterAsk.takeWhile { !it.isWhitespace() }

        for (assistant in AI_ASSISTANTS) {
            // Skip if app not installed
            if (assistant.packageName !in installedPackages) continue

            val match = FuzzyMatcher.match(triggerToken, assistant.triggerName)
            if (match != null && match.score >= ASK_TRIGGER_MIN_SCORE) {
                val remainingQuery = afterAsk.drop(triggerToken.length).trimStart()
                return AskMatch(assistant, remainingQuery)
            }
        }
        return null
    }

    /**
     * Parses "<assistant> <query>" pattern (without "ask" prefix). Returns null if pattern doesn't
     * match, no query content after trigger, or assistant app isn't installed.
     */
    private fun parseDirectAiQuery(
        query: String,
        installedPackages: Set<String>,
    ): AskMatch? {
        if (query.isBlank()) return null

        val triggerToken = query.takeWhile { !it.isWhitespace() }
        val remainingQuery = query.drop(triggerToken.length).trimStart()

        // Only match if there's actual query content after the trigger
        if (remainingQuery.isBlank()) return null

        for (assistant in AI_ASSISTANTS) {
            // Skip if app not installed
            if (assistant.packageName !in installedPackages) continue

            val match = FuzzyMatcher.match(triggerToken, assistant.triggerName)
            if (match != null && match.score >= ASK_TRIGGER_MIN_SCORE) {
                return AskMatch(assistant, remainingQuery)
            }
        }
        return null
    }

    /** Builds an ACTION_SEND intent to send a query to an AI assistant. */
    private fun buildAiQueryIntent(
        assistant: AiAssistant,
        query: String,
    ): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage(assistant.packageName)
            putExtra(Intent.EXTRA_TEXT, query)
        }

    /** Definition of a supported AI assistant app */
    private data class AiAssistant(
        val id: String,
        val packageName: String,
        val displayName: String,
        val triggerName: String,
    )

    /** Result of parsing an "ask <assistant> <query>" pattern */
    private data class AskMatch(
        val assistant: AiAssistant,
        val query: String,
    )

    private companion object {
        const val MAX_RESULTS = 40
        private const val EXTRA_PACKAGE_NAME = "packageName"

        /** Minimum fuzzy match score for "ask <trigger>" pattern */
        private const val ASK_TRIGGER_MIN_SCORE = 40

        /** Supported AI assistant apps */
        private val AI_ASSISTANTS =
            listOf(
                AiAssistant(
                    id = "gemini",
                    packageName = "com.google.android.apps.bard",
                    displayName = "Gemini",
                    triggerName = "gemini",
                ),
                AiAssistant(
                    id = "chatgpt",
                    packageName = "com.openai.chatgpt",
                    displayName = "ChatGPT",
                    triggerName = "chatgpt",
                ),
            )
    }
}

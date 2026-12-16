package com.mrndstvndv.search.provider.apps

import com.mrndstvndv.search.alias.AliasEntry
import com.mrndstvndv.search.alias.AppLaunchAliasTarget
import com.mrndstvndv.search.provider.apps.models.AppInfo
import com.mrndstvndv.search.util.FuzzyMatcher
import org.junit.Assert.assertEquals
import org.junit.Test

class AppSearchScoringEquivalenceTest {
    private fun referenceScoreApp(
        app: AppInfo,
        queryLower: String,
        includePackageName: Boolean,
        aliasNames: List<String>,
    ): ScoredApp? {
        val labelMatch = FuzzyMatcher.match(queryLower, app.label, app.labelLower)
        val packageMatch =
            if (includePackageName) {
                FuzzyMatcher.match(queryLower, app.packageName, app.packageNameLower)
            } else {
                null
            }
        val aliasMatch =
            aliasNames
                .mapNotNull { alias -> FuzzyMatcher.match(queryLower, alias, alias)?.let { alias to it } }
                .maxByOrNull { (_, match) -> match.score }

        val packageScoreWithPenalty = packageMatch?.let { it.score - 10 }
        val bestScore =
            listOfNotNull(labelMatch?.score, packageScoreWithPenalty, aliasMatch?.second?.score).maxOrNull()
                ?: return null

        return when {
            labelMatch != null && labelMatch.score == bestScore ->
                ScoredApp(
                    app = app,
                    score = bestScore,
                    matchedTitleIndices = labelMatch.matchedIndices,
                    matchedSubtitleIndices = packageMatch?.matchedIndices ?: emptyList(),
                )
            packageMatch != null && packageScoreWithPenalty == bestScore ->
                ScoredApp(
                    app = app,
                    score = bestScore,
                    matchedTitleIndices = emptyList(),
                    matchedSubtitleIndices = packageMatch.matchedIndices,
                )
            else ->
                ScoredApp(
                    app = app,
                    score = bestScore,
                    matchedTitleIndices = emptyList(),
                    matchedSubtitleIndices = emptyList(),
                    matchedAlias = aliasMatch?.first,
                )
        }
    }

    @Test
    fun topKMatchesBruteForceExactlyAcrossTieBreakersAndNarrowing() {
        val apps =
            buildList {
                // Deliberate ties on labelLower, packageNameLower, and userSerialNumber
                add(AppInfo("com.example.zeta", "Alpha", 20L))
                add(AppInfo("com.example.alpha", "Alpha", 30L))
                add(AppInfo("com.example.alpha", "Alpha", 10L))
                add(AppInfo("com.example.alpha", "alpha", 0L))
                add(AppInfo("org.forkgram.classic", "Forkgram Classic", 0L))
                add(AppInfo("com.whatsapp", "WhatsApp", 10L))
                add(AppInfo("com.whatsapp", "WhatsApp", 0L))
                add(AppInfo("com.café.app", "Café Notes", 0L))
                add(AppInfo("com.rocket.app", "🚀 Rocket", 0L))
                for (i in 0 until 120) {
                    val prefix = listOf("App", "Browser", "Camera", "Docs", "Files", "Gallery", "Mail", "Notes")[i % 8]
                    add(
                        AppInfo(
                            packageName = "com.vendor$i.${prefix.lowercase()}.tool",
                            label = "$prefix Tool $i",
                            userSerialNumber = if (i % 5 == 0) 10L else 0L,
                        ),
                    )
                }
            }

        val aliases =
            listOf(
                AliasEntry("telegram", AppLaunchAliasTarget("org.forkgram.classic", "Forkgram Classic", 0L)),
                AliasEntry("tg", AppLaunchAliasTarget("org.forkgram.classic", "Forkgram Classic", 0L)),
                AliasEntry("chat", AppLaunchAliasTarget("com.whatsapp", "WhatsApp", 10L)),
            )
        val aliasNames = buildAppAliasNames(aliases)
        val catalog =
            AppCatalog(
                generation = 1L,
                apps = apps,
                packageNames = apps.map { it.packageName }.toSet(),
            )

        val queries = listOf("a", "al", "alp", "alpha", "t", "tg", "tel", "com", "ven", "caf", "🚀", "tool", "br", "nomatchxyz")
        for (includePackageName in listOf(false, true)) {
            var cache: AppQueryCacheState? = null
            for (queryLower in queries) {
                val expected =
                    apps
                        .mapNotNull { app ->
                            referenceScoreApp(
                                app = app,
                                queryLower = queryLower,
                                includePackageName = includePackageName,
                                aliasNames = aliasNames[app.packageName to app.userSerialNumber].orEmpty(),
                            )
                        }.sortedForAppSearch()
                        .take(40)

                val candidates =
                    selectAppSearchCandidates(
                        queryLower = queryLower,
                        includePackageName = includePackageName,
                        catalog = catalog,
                        previousCache = cache,
                        aliasNames = aliasNames,
                    )
                val actual =
                    scoreTopApps(
                        apps = candidates,
                        queryLower = queryLower,
                        includePackageName = includePackageName,
                        aliasNames = aliasNames,
                        limit = 40,
                    )
                cache =
                    AppQueryCacheState(
                        generation = catalog.generation,
                        includePackageName = includePackageName,
                        queryLower = queryLower,
                        matchedApps = actual.allMatchedApps,
                        aliasNames = aliasNames,
                    )

                assertEquals(
                    "Mismatch for query='$queryLower' includePkg=$includePackageName",
                    expected,
                    actual.topScored,
                )
            }
        }
    }
}

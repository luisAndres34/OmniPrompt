package com.mrndstvndv.search.provider.apps

import com.mrndstvndv.search.alias.AliasEntry
import com.mrndstvndv.search.alias.AppLaunchAliasTarget
import com.mrndstvndv.search.provider.apps.models.AppInfo
import com.mrndstvndv.search.util.FuzzyMatcher
import java.util.PriorityQueue

/** Lowercase alias names keyed by the (packageName, userSerialNumber) they launch. */
internal typealias AppAliasNames = Map<Pair<String, Long>, List<String>>

internal data class ScoredApp(
    val app: AppInfo,
    val score: Int,
    val matchedTitleIndices: List<Int>,
    val matchedSubtitleIndices: List<Int>,
    /** Set when an alias outscored the label and package name; the alias text then replaces the subtitle. */
    val matchedAlias: String? = null,
)

internal data class TopAppScoreResult(
    val topScored: List<ScoredApp>,
    val allMatchedApps: List<AppInfo>,
)

internal data class AppQueryCacheState(
    val generation: Long,
    val includePackageName: Boolean,
    val queryLower: String,
    val matchedApps: List<AppInfo>,
    val aliasNames: AppAliasNames = emptyMap(),
)

internal fun selectAppSearchCandidates(
    queryLower: String,
    includePackageName: Boolean,
    catalog: AppCatalog,
    previousCache: AppQueryCacheState?,
    aliasNames: AppAliasNames = emptyMap(),
): List<AppInfo> {
    val canNarrow =
        previousCache != null &&
            previousCache.generation == catalog.generation &&
            previousCache.includePackageName == includePackageName &&
            previousCache.aliasNames == aliasNames &&
            queryLower.startsWith(previousCache.queryLower) &&
            queryLower.length > previousCache.queryLower.length

    return if (canNarrow) previousCache!!.matchedApps else catalog.apps
}

internal fun buildAppAliasNames(aliases: List<AliasEntry>): AppAliasNames {
    val names = mutableMapOf<Pair<String, Long>, MutableList<String>>()
    for (entry in aliases) {
        val target = entry.target as? AppLaunchAliasTarget ?: continue
        names.getOrPut(target.packageName to target.userSerialNumber) { mutableListOf() }
            .add(entry.alias.lowercase())
    }
    return names
}

private data class AppScoreEntry(
    val app: AppInfo,
    val score: Int,
)

/**
 * Min-heap ordering ("worst" candidate at the head of the queue) — exact inverse of [sortedForAppSearch].
 */
private val WORST_FIRST_COMPARATOR: Comparator<AppScoreEntry> =
    Comparator { a, b ->
        if (a.score != b.score) return@Comparator a.score.compareTo(b.score)
        val labelCmp = b.app.labelLower.compareTo(a.app.labelLower)
        if (labelCmp != 0) return@Comparator labelCmp
        val pkgCmp = b.app.packageNameLower.compareTo(a.app.packageNameLower)
        if (pkgCmp != 0) return@Comparator pkgCmp
        b.app.userSerialNumber.compareTo(a.app.userSerialNumber)
    }

internal fun scoreAppFast(
    app: AppInfo,
    queryLower: String,
    queryMask: Long,
    includePackageName: Boolean,
    aliasNames: List<String> = emptyList(),
): Int {
    val labelScore =
        if ((app.labelMask and queryMask) == queryMask) {
            FuzzyMatcher.matchScoreOnly(queryLower, app.label, app.labelLower)
        } else {
            Int.MIN_VALUE
        }

    val packageScoreWithPenalty =
        if (includePackageName && (app.packageNameMask and queryMask) == queryMask) {
            val raw = FuzzyMatcher.matchScoreOnly(queryLower, app.packageName, app.packageNameLower)
            if (raw != Int.MIN_VALUE) raw - PACKAGE_NAME_PENALTY else Int.MIN_VALUE
        } else {
            Int.MIN_VALUE
        }

    var bestAliasScore = Int.MIN_VALUE
    for (i in 0 until aliasNames.size) {
        val alias = aliasNames[i]
        val score = FuzzyMatcher.matchScoreOnly(queryLower, alias, alias)
        if (score > bestAliasScore) {
            bestAliasScore = score
        }
    }

    var bestScore = labelScore
    if (packageScoreWithPenalty > bestScore) bestScore = packageScoreWithPenalty
    if (bestAliasScore > bestScore) bestScore = bestAliasScore
    return bestScore
}

/**
 * Two-pass Top-K scorer:
 * 1. Scores every candidate with zero-allocation bitmask + [FuzzyMatcher.matchScoreOnly] while keeping
 *    a bounded min-heap of size [limit] and collecting all matching [AppInfo]s for incremental narrowing.
 * 2. Computes full matched character indices only for the [limit] winning apps.
 */
internal fun scoreTopApps(
    apps: List<AppInfo>,
    queryLower: String,
    includePackageName: Boolean,
    aliasNames: AppAliasNames,
    limit: Int,
    onEachCandidate: () -> Unit = {},
): TopAppScoreResult {
    if (apps.isEmpty()) {
        return TopAppScoreResult(topScored = emptyList(), allMatchedApps = emptyList())
    }
    val queryMask = FuzzyMatcher.computeQueryMask(queryLower)
    val allMatchedApps = ArrayList<AppInfo>(minOf(apps.size, 64))
    val heap = if (limit > 0) PriorityQueue(limit + 1, WORST_FIRST_COMPARATOR) else null

    for (i in 0 until apps.size) {
        onEachCandidate()
        val app = apps[i]
        val appAliases = aliasNames[app.packageName to app.userSerialNumber].orEmpty()
        val score = scoreAppFast(app, queryLower, queryMask, includePackageName, appAliases)
        if (score == Int.MIN_VALUE) continue

        allMatchedApps.add(app)
        if (heap != null) {
            val entry = AppScoreEntry(app, score)
            if (heap.size < limit) {
                heap.offer(entry)
            } else if (WORST_FIRST_COMPARATOR.compare(entry, heap.peek()) > 0) {
                heap.poll()
                heap.offer(entry)
            }
        }
    }

    if (heap == null || heap.isEmpty()) {
        return TopAppScoreResult(topScored = emptyList(), allMatchedApps = allMatchedApps)
    }

    val topEntries = ArrayList<AppScoreEntry>(heap.size)
    while (heap.isNotEmpty()) {
        topEntries.add(heap.poll()!!)
    }
    topEntries.sortWith { a, b ->
        if (a.score != b.score) return@sortWith b.score.compareTo(a.score)
        val labelCmp = a.app.labelLower.compareTo(b.app.labelLower)
        if (labelCmp != 0) return@sortWith labelCmp
        val pkgCmp = a.app.packageNameLower.compareTo(b.app.packageNameLower)
        if (pkgCmp != 0) return@sortWith pkgCmp
        a.app.userSerialNumber.compareTo(b.app.userSerialNumber)
    }

    val topScored =
        topEntries.map { entry ->
            scoreApp(
                app = entry.app,
                queryLower = queryLower,
                includePackageName = includePackageName,
                aliasNames = aliasNames[entry.app.packageName to entry.app.userSerialNumber].orEmpty(),
            )!!
        }

    return TopAppScoreResult(topScored = topScored, allMatchedApps = allMatchedApps)
}

internal fun scoreApp(
    app: AppInfo,
    queryLower: String,
    includePackageName: Boolean,
    aliasNames: List<String> = emptyList(),
): ScoredApp? {
    val queryMask = FuzzyMatcher.computeQueryMask(queryLower)
    val labelMatch =
        if ((app.labelMask and queryMask) == queryMask) {
            FuzzyMatcher.match(queryLower, app.label, app.labelLower)
        } else {
            null
        }
    val packageMatch =
        if (includePackageName && (app.packageNameMask and queryMask) == queryMask) {
            FuzzyMatcher.match(queryLower, app.packageName, app.packageNameLower)
        } else {
            null
        }
    val aliasMatch =
        aliasNames
            .mapNotNull { alias -> FuzzyMatcher.match(queryLower, alias, alias)?.let { alias to it } }
            .maxByOrNull { (_, match) -> match.score }

    val packageScoreWithPenalty = packageMatch?.let { it.score - PACKAGE_NAME_PENALTY }
    val bestScore =
        listOfNotNull(labelMatch?.score, packageScoreWithPenalty, aliasMatch?.second?.score).maxOrNull()
            ?: return null

    // Label wins ties, then package name, then alias. Alias indices point into the alias text, so
    // an alias win drops highlights: the subtitle becomes the alias badge text instead.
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

internal fun List<ScoredApp>.sortedForAppSearch(): List<ScoredApp> =
    sortedWith(
        compareByDescending<ScoredApp> { it.score }
            .thenBy { it.app.labelLower }
            .thenBy { it.app.packageNameLower }
            .thenBy { it.app.userSerialNumber },
    )

private const val PACKAGE_NAME_PENALTY = 10

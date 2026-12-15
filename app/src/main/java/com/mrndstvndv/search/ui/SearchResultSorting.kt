package com.mrndstvndv.search.ui

import com.mrndstvndv.search.provider.model.ProviderResult

private data class ResultSortMetadata(
    val result: ProviderResult,
    val providerRank: Int,
    val frequencyScore: Float,
) {
    val hasFrequency: Boolean
        get() = frequencyScore > 0f
}

internal fun deduplicateSearchResults(results: List<ProviderResult>): List<ProviderResult> {
    if (results.size <= 1) return results
    val seenIds = HashSet<String>(results.size * 2)
    return results.filter { seenIds.add(it.id) }
}

internal fun sortSearchResults(
    results: List<ProviderResult>,
    providerRankMap: Map<String, Int>,
    fallbackRank: Int,
    useFrequencyRanking: Boolean,
    frequencyLookup: (resultId: String, frequencyQuery: String?) -> Float,
): List<ProviderResult> {
    if (results.size <= 1) return results
    val sortMetadata =
        results.map { result ->
            val providerRank = providerRankMap[result.providerId] ?: fallbackRank
            val frequencyScore =
                if (useFrequencyRanking) {
                    frequencyLookup(result.frequencyKey, result.frequencyQuery)
                } else {
                    0f
                }
            ResultSortMetadata(
                result = result,
                providerRank = providerRank,
                frequencyScore = frequencyScore,
            )
        }

    if (!useFrequencyRanking) {
        return sortMetadata
            .sortedBy { it.providerRank }
            .map { it.result }
    }

    return sortMetadata
        .sortedWith(
            compareBy<ResultSortMetadata>(
                { if (it.hasFrequency) 0 else 1 },
                { if (it.hasFrequency) -it.frequencyScore else it.providerRank.toFloat() },
            ),
        ).map { it.result }
}

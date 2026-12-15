package com.mrndstvndv.search.util

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs

class TypoFallbackMatcherEquivalenceTest {
    private fun referenceDistanceWithinThreshold(
        a: String,
        b: String,
        maxDistance: Int,
    ): Int? {
        if (abs(a.length - b.length) > maxDistance) return null
        var previousRow = IntArray(b.length + 1) { it }
        var currentRow = IntArray(b.length + 1)

        for (i in 1..a.length) {
            currentRow[0] = i
            var rowMin = currentRow[0]
            for (j in 1..b.length) {
                val substitutionCost = if (a[i - 1] == b[j - 1]) 0 else 1
                currentRow[j] =
                    minOf(
                        previousRow[j] + 1,
                        currentRow[j - 1] + 1,
                        previousRow[j - 1] + substitutionCost,
                    )
                if (currentRow[j] < rowMin) rowMin = currentRow[j]
            }
            if (rowMin > maxDistance) return null
            val tmp = previousRow
            previousRow = currentRow
            currentRow = tmp
        }

        val result = previousRow[b.length]
        return if (result <= maxDistance) result else null
    }

    @Test
    fun bufferReusingLevenshteinAndTypoMatcherMatchReferenceExactly() {
        val longLabel = "abcdefghijklmnopqrstuvwxyz".repeat(4) // 104 chars -> exercises buffer growth > 64
        val candidates =
            listOf(
                "gmail",
                "email",
                "maps",
                "mops",
                "chrome",
                "cinema",
                "calculator",
                "calendar",
                "settings",
                "café",
                "müller",
                "🚀 rocket",
                longLabel,
                "${longLabel}x",
            )
        val frequencies = candidates.withIndex().associate { (idx, name) -> name to (idx % 5).toFloat() }
        val queries =
            listOf(
                "gmil",
                "mups",
                "chrme",
                "calculatr",
                "setings",
                "cafe",
                "muller",
                longLabel.dropLast(2),
                "zzzzzzzzz",
            )

        for (query in queries) {
            val maxDist =
                when {
                    query.length <= 3 -> 1
                    query.length <= 6 -> 2
                    else -> 3
                }
            for (label in candidates) {
                assertEquals(
                    "Distance mismatch for '$query' vs '$label'",
                    referenceDistanceWithinThreshold(query, label, maxDist),
                    LevenshteinMatcher.distanceWithinThreshold(query, label, maxDist),
                )
            }

            val expected =
                candidates
                    .mapNotNull { label ->
                        val d = referenceDistanceWithinThreshold(query, label, maxDist) ?: return@mapNotNull null
                        TypoFallbackMatcher.Candidate(label, d, frequencies.getValue(label))
                    }.sortedWith(
                        compareBy<TypoFallbackMatcher.Candidate<String>> { it.distance }
                            .thenByDescending { it.frequency },
                    )
            val actual =
                TypoFallbackMatcher.match(
                    queryLower = query,
                    candidates = candidates,
                    labelOf = { it },
                    frequencyOf = { frequencies.getValue(it) },
                )

            assertEquals("TypoFallbackMatcher mismatch for '$query'", expected, actual)
        }
    }
}

package com.mrndstvndv.search.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FuzzyMatcherEquivalenceTest {
    private fun referenceMatch(
        queryLower: String,
        target: String,
        targetLower: String,
    ): FuzzyMatchResult? {
        if (queryLower.isEmpty()) return FuzzyMatchResult(0, emptyList())
        if (target.isEmpty()) return null

        var queryIdx = 0
        var score = 0
        val matchedIndices = mutableListOf<Int>()
        var prevMatchIdx = -1

        for (targetIdx in targetLower.indices) {
            if (queryIdx >= queryLower.length) break

            if (targetLower[targetIdx] == queryLower[queryIdx]) {
                matchedIndices.add(targetIdx)

                val isFirstChar = targetIdx == 0
                val isWordBoundary = targetIdx > 0 && referenceIsWordBoundary(target, targetIdx)
                val isConsecutive = prevMatchIdx != -1 && targetIdx == prevMatchIdx + 1

                score +=
                    when {
                        isFirstChar -> 15
                        isWordBoundary -> 10
                        isConsecutive -> 5
                        else -> 1
                    }

                if (prevMatchIdx != -1 && !isConsecutive) {
                    score -= (targetIdx - prevMatchIdx - 1).coerceAtMost(3)
                }

                prevMatchIdx = targetIdx
                queryIdx++
            }
        }

        return if (queryIdx == queryLower.length) {
            val lengthBonus = (50 - target.length).coerceIn(0, 10)
            FuzzyMatchResult(score + lengthBonus, matchedIndices)
        } else {
            null
        }
    }

    private fun referenceIsWordBoundary(
        text: String,
        index: Int,
    ): Boolean {
        if (index == 0) return true
        val prev = text[index - 1]
        val curr = text[index]
        return !prev.isLetterOrDigit() ||
            (prev.isLowerCase() && curr.isUpperCase()) ||
            (prev.isDigit() && curr.isLetter()) ||
            (prev.isLetter() && curr.isDigit())
    }

    @Test
    fun matchesReferenceImplementationAcrossDiverseCases() {
        val targets =
            listOf(
                "",
                "a",
                "Z",
                "Chrome",
                "Google Chrome",
                "com.android.chrome",
                "omniPromptSearch",
                "Omni_Prompt-2026",
                "app123test456",
                "123abc",
                "a-b_c d.e/f",
                "WhatsApp Messenger",
                "Forkgram Classic",
                "Café Müller",
                "Señor Niño",
                "Crème Brûlée",
                "日本語アプリ",
                "🚀 Rocket Launcher",
                "Emoji 🔥 Fire",
                "VeryLongApplicationLabelExceedingFiftyCharactersToTestZeroLengthBonus",
                "camelCaseWithDigit1AndSymbol-end",
            )

        val queries =
            listOf(
                "",
                "a",
                "c",
                "z",
                "gc",
                "chr",
                "chrome",
                "ops",
                "op2",
                "123",
                "a1",
                "2026",
                "caf",
                "café",
                "mül",
                "señ",
                "日本",
                "🚀",
                "🔥",
                "f",
                "abcdef",
                "com.chr",
                "nonexistent",
                "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz",
            )

        for (target in targets) {
            val targetLower = target.lowercase()
            val targetMask = FuzzyMatcher.computeCharMask(targetLower)
            for (query in queries) {
                val queryLower = query.lowercase()
                val queryMask = FuzzyMatcher.computeQueryMask(queryLower)
                val expected = referenceMatch(queryLower, target, targetLower)
                val actual = FuzzyMatcher.match(queryLower, target, targetLower)
                val actualScoreOnly = FuzzyMatcher.matchScoreOnly(queryLower, target, targetLower)

                assertEquals("Mismatch for query='$query' target='$target'", expected, actual)
                if (expected == null) {
                    assertEquals("ScoreOnly mismatch for non-match query='$query' target='$target'", Int.MIN_VALUE, actualScoreOnly)
                } else {
                    assertEquals("ScoreOnly mismatch for match query='$query' target='$target'", expected.score, actualScoreOnly)
                    assertTrue(
                        "Mask invariance failed for query='$query' target='$target'",
                        (targetMask and queryMask) == queryMask,
                    )
                }
            }
        }
    }

    @Test
    fun matchesReferenceImplementationAcrossRandomInputs() {
        val rng = Random(42)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_ .éüñ🚀"
        var checked = 0
        for (i in 0 until 250) {
            val targetLen = rng.nextInt(0, 45)
            val target = buildString(targetLen) { repeat(targetLen) { append(alphabet[rng.nextInt(alphabet.length)]) } }
            val targetLower = target.lowercase()
            val targetMask = FuzzyMatcher.computeCharMask(targetLower)

            val queryLen = rng.nextInt(0, 10)
            val queryLower =
                if (target.isNotEmpty() && rng.nextBoolean() && queryLen > 0) {
                    // Build a subsequence from target to exercise real matches + gaps
                    val indices = List(minOf(queryLen, targetLower.length)) { rng.nextInt(targetLower.length) }.sorted().distinct()
                    buildString { indices.forEach { append(targetLower[it]) } }
                } else {
                    buildString(queryLen) { repeat(queryLen) { append(alphabet[rng.nextInt(alphabet.length)].lowercaseChar()) } }
                }
            val queryMask = FuzzyMatcher.computeQueryMask(queryLower)

            val expected = referenceMatch(queryLower, target, targetLower)
            val actual = FuzzyMatcher.match(queryLower, target, targetLower)
            val scoreOnly = FuzzyMatcher.matchScoreOnly(queryLower, target, targetLower)

            assertEquals("Random mismatch #$i query='$queryLower' target='$target'", expected, actual)
            assertEquals(expected?.score ?: Int.MIN_VALUE, scoreOnly)
            if (expected != null) {
                assertTrue((targetMask and queryMask) == queryMask)
            }
            checked++
        }
        assertEquals(250, checked)
    }
}

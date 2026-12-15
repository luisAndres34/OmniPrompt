package com.mrndstvndv.search.util

/**
 * Result of a fuzzy match operation.
 * @param score The match score (higher is better)
 * @param matchedIndices The indices of matched characters in the target string (for highlighting)
 */
data class FuzzyMatchResult(
    val score: Int,
    val matchedIndices: List<Int>,
)

/**
 * Raycast-style fuzzy matcher for search functionality.
 *
 * Matches characters in order (but not necessarily contiguous) and scores based on:
 * - Position bonuses (start of string, word boundaries)
 * - Consecutive character bonuses
 * - Gap penalties
 * - Length bonuses (shorter matches are more relevant)
 */
object FuzzyMatcher {
    /**
     * Performs fuzzy matching of query against target.
     *
     * @param query The search query
     * @param target The string to match against
     * @return FuzzyMatchResult if query matches target, null otherwise
     *
     * Scoring:
     * - First character match: +15
     * - Word boundary match (camelCase, underscore, space): +10
     * - Consecutive character match: +5
     * - Non-consecutive match: +1
     * - Gap penalty: -1 per skipped character (max -3)
     * - Length bonus: up to +10 for shorter targets
     */
    /**
     * Computes a 37-bit character presence mask over [textLower]:
     * - Bits 0..25 for 'a'..'z'
     * - Bits 26..35 for '0'..'9'
     * - Bit 36 for any other character (punctuation, spaces, Unicode, emojis)
     *
     * If `queryLower` is a subsequence of `targetLower`, `(targetMask and queryMask) == queryMask`
     * is guaranteed to hold with zero false negatives.
     */
    fun computeCharMask(textLower: String): Long {
        var mask = 0L
        for (i in 0 until textLower.length) {
            val c = textLower[i]
            val bit =
                when {
                    c in 'a'..'z' -> 1L shl (c - 'a')
                    c in '0'..'9' -> 1L shl (26 + (c - '0'))
                    else -> OTHER_CHAR_MASK_BIT
                }
            mask = mask or bit
        }
        return mask
    }

    fun computeQueryMask(queryLower: String): Long = computeCharMask(queryLower)

    /**
     * Zero-allocation score-only fuzzy match.
     *
     * @return Match score, or [Int.MIN_VALUE] if [queryLower] does not match [targetLower].
     */
    fun matchScoreOnly(
        queryLower: String,
        target: String,
        targetLower: String,
    ): Int {
        val queryLen = queryLower.length
        if (queryLen == 0) return 0
        val targetLen = targetLower.length
        if (target.isEmpty() || queryLen > targetLen) return Int.MIN_VALUE

        val firstIdx = targetLower.indexOf(queryLower[0])
        if (firstIdx == -1 || targetLen - firstIdx < queryLen) return Int.MIN_VALUE

        var queryIdx = 0
        var score = 0
        var prevMatchIdx = -1

        var targetIdx = firstIdx
        while (targetIdx < targetLen && queryIdx < queryLen) {
            if (targetLen - targetIdx < queryLen - queryIdx) return Int.MIN_VALUE

            if (targetLower[targetIdx] == queryLower[queryIdx]) {
                val isFirstChar = targetIdx == 0
                val isWordBoundary = targetIdx > 0 && isWordBoundary(target, targetIdx)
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
            targetIdx++
        }

        if (queryIdx != queryLen) return Int.MIN_VALUE
        val lengthBonus = (50 - target.length).coerceIn(0, 10)
        return score + lengthBonus
    }

    fun match(
        queryLower: String,
        target: String,
        targetLower: String,
    ): FuzzyMatchResult? {
        val queryLen = queryLower.length
        if (queryLen == 0) return FuzzyMatchResult(0, emptyList())
        val targetLen = targetLower.length
        if (target.isEmpty() || queryLen > targetLen) return null

        val firstIdx = targetLower.indexOf(queryLower[0])
        if (firstIdx == -1 || targetLen - firstIdx < queryLen) return null

        val lengthBonus = (50 - target.length).coerceIn(0, 10)
        if (queryLen == 1) {
            val isFirstChar = firstIdx == 0
            val isWordBoundary = firstIdx > 0 && isWordBoundary(target, firstIdx)
            val charScore =
                when {
                    isFirstChar -> 15
                    isWordBoundary -> 10
                    else -> 1
                }
            return FuzzyMatchResult(charScore + lengthBonus, listOf(firstIdx))
        }

        val indices = IntArray(queryLen)
        var queryIdx = 0
        var score = 0
        var prevMatchIdx = -1

        var targetIdx = firstIdx
        while (targetIdx < targetLen && queryIdx < queryLen) {
            if (targetLen - targetIdx < queryLen - queryIdx) return null

            if (targetLower[targetIdx] == queryLower[queryIdx]) {
                indices[queryIdx] = targetIdx

                val isFirstChar = targetIdx == 0
                val isWordBoundary = targetIdx > 0 && isWordBoundary(target, targetIdx)
                val isConsecutive = prevMatchIdx != -1 && targetIdx == prevMatchIdx + 1

                score +=
                    when {
                        isFirstChar -> 15
                        isWordBoundary -> 10
                        isConsecutive -> 5
                        else -> 1
                    }

                // Gap penalty for non-consecutive matches
                if (prevMatchIdx != -1 && !isConsecutive) {
                    score -= (targetIdx - prevMatchIdx - 1).coerceAtMost(3)
                }

                prevMatchIdx = targetIdx
                queryIdx++
            }
            targetIdx++
        }

        return if (queryIdx == queryLen) {
            FuzzyMatchResult(score + lengthBonus, indices.asList())
        } else {
            null
        }
    }

    private const val OTHER_CHAR_MASK_BIT = 1L shl 36

    /**
     * Legacy compatibility overload.
     */
    fun match(
        query: String,
        target: String,
    ): FuzzyMatchResult? {
        return match(query.lowercase(), target, target.lowercase())
    }

    /**
     * Checks if the character at [index] is at a word boundary.
     *
     * Word boundaries include:
     * - After non-alphanumeric characters (spaces, underscores, dashes, etc.)
     * - camelCase transitions (lowercase to uppercase)
     * - Digit-to-letter and letter-to-digit transitions
     */
    private fun isWordBoundary(
        text: String,
        index: Int,
    ): Boolean {
        if (index == 0) return true
        val prev = text[index - 1]
        val curr = text[index]
        return !prev.isLetterOrDigit() || // After separator
            (prev.isLowerCase() && curr.isUpperCase()) || // camelCase
            (prev.isDigit() && curr.isLetter()) || // digit to letter
            (prev.isLetter() && curr.isDigit()) // letter to digit
    }
}

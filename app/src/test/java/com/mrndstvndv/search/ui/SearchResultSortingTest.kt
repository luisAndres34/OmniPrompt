package com.mrndstvndv.search.ui

import com.mrndstvndv.search.provider.model.ProviderResult
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchResultSortingTest {
    private fun result(
        id: String,
        providerId: String,
        frequencyKey: String = id,
        frequencyQuery: String? = null,
    ) = ProviderResult(
        id = id,
        title = id,
        providerId = providerId,
        frequencyKey = frequencyKey,
        frequencyQuery = frequencyQuery,
    )

    @Test
    fun deduplicateKeepsFirstOccurrenceInOrder() {
        val r1 = result("a", "app-list")
        val r2 = result("b", "contacts")
        val r1Dup = result("a", "web-search")
        val r3 = result("c", "file-search")

        assertEquals(listOf(r1, r2, r3), deduplicateSearchResults(listOf(r1, r2, r1Dup, r3)))
    }

    @Test
    fun manualRankingSortsByProviderRankAndPreservesOrderOnTies() {
        val rankMap = mapOf("app-list" to 0, "calculator" to 1, "contacts" to 2)
        val rContacts = result("c1", "contacts")
        val rUnknown = result("u1", "custom-provider")
        val rApp1 = result("a1", "app-list")
        val rCalc = result("calc1", "calculator")
        val rApp2 = result("a2", "app-list")

        val sorted =
            sortSearchResults(
                results = listOf(rContacts, rUnknown, rApp1, rCalc, rApp2),
                providerRankMap = rankMap,
                fallbackRank = rankMap.size,
                useFrequencyRanking = false,
                frequencyLookup = { _, _ -> 10f },
            )

        assertEquals(listOf(rApp1, rApp2, rCalc, rContacts, rUnknown), sorted)
    }

    @Test
    fun frequencyRankingPrioritizesFrequentItemsBeforeProviderRank() {
        val rankMap = mapOf("app-list" to 0, "web-search" to 1, "contacts" to 2)
        val rAppLow = result("app-list:low", "app-list")
        val rAppZero = result("app-list:zero", "app-list")
        val rContactHot = result("contacts:1", "contacts")
        val rWebDyn = result("web:g", "web-search", frequencyKey = "web-search:google", frequencyQuery = "g <query>")

        val freqs =
            mapOf(
                ("contacts:1" to "foo") to 5.0f,
                ("web-search:google" to "g <query>") to 8.0f,
                ("app-list:low" to "foo") to 1.5f,
            )

        val sorted =
            sortSearchResults(
                results = listOf(rAppZero, rAppLow, rContactHot, rWebDyn),
                providerRankMap = rankMap,
                fallbackRank = rankMap.size,
                useFrequencyRanking = true,
                frequencyLookup = { key, freqQuery -> freqs[key to (freqQuery ?: "foo")] ?: 0f },
            )

        assertEquals(listOf(rWebDyn, rContactHot, rAppLow, rAppZero), sorted)
    }
}

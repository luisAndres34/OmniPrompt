package com.mrndstvndv.search.provider.apps.models

import com.mrndstvndv.search.util.FuzzyMatcher

data class AppInfo(
    val packageName: String,
    val label: String,
    val userSerialNumber: Long = 0L,
) {
    val labelLower: String = label.lowercase()
    val packageNameLower: String = packageName.lowercase()
    val labelMask: Long = FuzzyMatcher.computeCharMask(labelLower)
    val packageNameMask: Long = FuzzyMatcher.computeCharMask(packageNameLower)
}

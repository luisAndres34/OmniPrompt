package com.mrndstvndv.search.provider.apps

import com.mrndstvndv.search.provider.apps.models.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppCatalogDiskCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeAndReadRoundTripsAppsAndLauncherActivities() {
        val cache = AppCatalogDiskCache(tempFolder.root)
        val apps =
            listOf(
                AppInfo("com.example.one", "App\tOne\nName", userSerialNumber = 0L),
                AppInfo("com.example.two", "Work App", userSerialNumber = 10L),
            )
        val activities =
            mapOf(
                ("com.example.one" to 0L) to "com.example.one.MainActivity",
                ("com.example.two" to 10L) to "com.example.two.WorkActivity",
            )

        cache.write(includeWorkApps = true, apps = apps, launcherActivities = activities)

        val snapshot = cache.read(expectedIncludeWorkApps = true)
        assertNotNull(snapshot)
        assertEquals(true, snapshot!!.includeWorkApps)
        assertEquals(
            listOf(
                AppInfo("com.example.one", "App One Name", 0L),
                AppInfo("com.example.two", "Work App", 10L),
            ),
            snapshot.apps,
        )
        assertEquals(activities, snapshot.launcherActivities)
    }

    @Test
    fun mismatchedIncludeWorkAppsInvalidatesCache() {
        val cache = AppCatalogDiskCache(tempFolder.root)
        cache.write(
            includeWorkApps = false,
            apps = listOf(AppInfo("com.example.one", "One", 0L)),
        )

        assertNull(cache.read(expectedIncludeWorkApps = true))
        assertNotNull(cache.read(expectedIncludeWorkApps = false))
    }

    @Test
    fun missingOrCorruptCacheReturnsNull() {
        val cache = AppCatalogDiskCache(tempFolder.root)
        assertNull(cache.read(expectedIncludeWorkApps = false))

        tempFolder.newFile("app_catalog.cache").writeText("corrupt-header\n")
        assertNull(cache.read(expectedIncludeWorkApps = false))
    }
}

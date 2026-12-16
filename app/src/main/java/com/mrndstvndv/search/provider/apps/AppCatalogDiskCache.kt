package com.mrndstvndv.search.provider.apps

import android.content.Context
import com.mrndstvndv.search.provider.apps.models.AppInfo
import java.io.File

internal data class AppCatalogDiskSnapshot(
    val includeWorkApps: Boolean,
    val apps: List<AppInfo>,
    val launcherActivities: Map<Pair<String, Long>, String>,
)

/**
 * Compact TSV disk cache for the installed app catalog (`filesDir/app_catalog.cache`).
 *
 * Format:
 * - Line 1: `v1\t1` (`includeWorkApps = true`) or `v1\t0` (`includeWorkApps = false`)
 * - Subsequent lines: `userSerial\tpackageName\tlabel\tactivityClassName`
 *
 * Uses atomic write (`.tmp` -> `renameTo`) so a crash or kill mid-write never corrupts the cache.
 */
internal class AppCatalogDiskCache internal constructor(
    cacheDir: File,
) {
    constructor(context: Context) : this(context.filesDir)

    private val cacheFile = File(cacheDir, CACHE_FILE_NAME)
    private val tempFile = File(cacheDir, "$CACHE_FILE_NAME.tmp")

    fun read(expectedIncludeWorkApps: Boolean): AppCatalogDiskSnapshot? =
        try {
            if (!cacheFile.exists()) {
                null
            } else {
                val lines = cacheFile.readLines(Charsets.UTF_8)
                if (lines.isEmpty()) {
                    null
                } else {
                    val headerParts = lines[0].split('\t')
                    if (headerParts.size != 2 || headerParts[0] != FORMAT_VERSION) {
                        null
                    } else {
                        val cachedIncludeWorkApps =
                            when (headerParts[1]) {
                                "1" -> true
                                "0" -> false
                                else -> null
                            } ?: return null

                        if (cachedIncludeWorkApps != expectedIncludeWorkApps) {
                            null
                        } else {
                            val apps = ArrayList<AppInfo>((lines.size - 1).coerceAtLeast(0))
                            val launcherActivities = HashMap<Pair<String, Long>, String>(lines.size)
                            for (i in 1 until lines.size) {
                                val line = lines[i]
                                if (line.isEmpty()) continue
                                val parts = line.split('\t')
                                if (parts.size < 3) continue
                                val serial = parts[0].toLongOrNull() ?: continue
                                val packageName = parts[1].takeIf { it.isNotBlank() } ?: continue
                                val label = parts[2].takeIf { it.isNotBlank() } ?: continue
                                val activityClassName = parts.getOrNull(3)?.takeIf { it.isNotBlank() }
                                apps.add(AppInfo(packageName = packageName, label = label, userSerialNumber = serial))
                                if (activityClassName != null) {
                                    launcherActivities[packageName to serial] = activityClassName
                                }
                            }
                            AppCatalogDiskSnapshot(
                                includeWorkApps = cachedIncludeWorkApps,
                                apps = apps,
                                launcherActivities = launcherActivities,
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {
            null
        }

    fun write(
        includeWorkApps: Boolean,
        apps: List<AppInfo>,
        launcherActivities: Map<Pair<String, Long>, String> = emptyMap(),
    ) {
        try {
            val content =
                buildString(apps.size * 64 + 16) {
                    append(FORMAT_VERSION)
                    append('\t')
                    append(if (includeWorkApps) '1' else '0')
                    append('\n')
                    for (app in apps) {
                        val sanitizedLabel = sanitizeField(app.label)
                        if (sanitizedLabel.isBlank()) continue
                        val activity = launcherActivities[app.packageName to app.userSerialNumber]
                        append(app.userSerialNumber)
                        append('\t')
                        append(sanitizeField(app.packageName))
                        append('\t')
                        append(sanitizedLabel)
                        if (!activity.isNullOrBlank()) {
                            append('\t')
                            append(sanitizeField(activity))
                        }
                        append('\n')
                    }
                }
            cacheFile.parentFile?.mkdirs()
            tempFile.writeText(content, Charsets.UTF_8)
            if (!tempFile.renameTo(cacheFile)) {
                cacheFile.delete()
                tempFile.renameTo(cacheFile)
            }
        } catch (_: Exception) {
            // Best-effort cache; never affect search.
        }
    }

    private fun sanitizeField(value: String): String =
        value
            .replace('\t', ' ')
            .replace('\r', ' ')
            .replace('\n', ' ')

    private companion object {
        const val CACHE_FILE_NAME = "app_catalog.cache"
        const val FORMAT_VERSION = "v1"
    }
}

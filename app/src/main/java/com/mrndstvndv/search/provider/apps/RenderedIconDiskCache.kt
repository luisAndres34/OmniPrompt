package com.mrndstvndv.search.provider.apps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream

/**
 * Disk cache for fully rendered app icons (themed / icon pack / work-profile badged)
 * under `cacheDir/rendered_icons/`.
 */
internal class RenderedIconDiskCache(
    context: Context,
) {
    private val dir = File(context.cacheDir, DIR_NAME)

    fun read(
        packageName: String,
        userSerialNumber: Long,
        configHash: String,
    ): Bitmap? =
        runCatching {
            val file = iconFile(packageName, userSerialNumber, configHash)
            if (!file.exists()) return null
            BitmapFactory.decodeFile(file.absolutePath)
        }.getOrNull()

    fun write(
        packageName: String,
        userSerialNumber: Long,
        configHash: String,
        bitmap: Bitmap,
    ) {
        runCatching {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val target = iconFile(packageName, userSerialNumber, configHash)
            val tmp = File(dir, "${target.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }
    }

    fun evictPackage(packageName: String) {
        runCatching {
            if (!dir.exists()) return
            val sanitizedPkg = sanitizeSegment(packageName)
            val prefix = "${sanitizedPkg}_"
            dir.listFiles()?.forEach { file ->
                if (file.name.startsWith(prefix)) {
                    file.delete()
                }
            }
        }
    }

    fun clearAll() {
        runCatching {
            if (!dir.exists()) return
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun iconFile(
        packageName: String,
        userSerialNumber: Long,
        configHash: String,
    ): File = File(dir, "${sanitizeSegment(packageName)}_${userSerialNumber}_${configHash}.png")

    private fun sanitizeSegment(segment: String): String =
        segment.replace('/', '_').replace('\\', '_').replace(':', '_')

    private companion object {
        const val DIR_NAME = "rendered_icons"
    }
}

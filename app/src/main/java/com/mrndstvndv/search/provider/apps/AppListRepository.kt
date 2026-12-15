package com.mrndstvndv.search.provider.apps

import android.content.ComponentCallbacks
import android.content.Context
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import android.util.LruCache
import com.mrndstvndv.search.BuildConfig
import com.mrndstvndv.search.SearchApplication
import com.mrndstvndv.search.provider.apps.models.AppInfo
import com.mrndstvndv.search.provider.settings.AppSearchSettings
import com.mrndstvndv.search.util.getThemeColors
import com.mrndstvndv.search.util.loadAppIconBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class AppCatalog(
    val generation: Long,
    val apps: List<AppInfo>,
    val packageNames: Set<String>,
) {
    companion object {
        val EMPTY = AppCatalog(generation = 0L, apps = emptyList(), packageNames = emptySet())
    }
}

@Suppress("OVERRIDE_DEPRECATION")
class AppListRepository private constructor(
    private val context: Context,
    private val iconSize: Int,
) {
    private val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
    private val userManager = context.getSystemService(Context.USER_SERVICE) as UserManager
    private val cacheMutex = Mutex()
    private val diskCache = AppCatalogDiskCache(context)
    private val renderedIconDiskCache = RenderedIconDiskCache(context)
    private val launcherActivities = ConcurrentHashMap<AppKey, String>()
    private val prewarmStarted = AtomicBoolean(false)
    private val initializeStarted = AtomicBoolean(false)

    private val iconCacheMaxKb =
        ((Runtime.getRuntime().maxMemory() / 1024L).toInt() / 8)
            .coerceIn(16 * 1024, 24 * 1024)

    private val iconCache =
        object : LruCache<String, Bitmap>(iconCacheMaxKb) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
        }

    private val _catalog = MutableStateFlow(AppCatalog.EMPTY)
    val catalog: StateFlow<AppCatalog> = _catalog

    private data class AppKey(
        val packageName: String,
        val userSerialNumber: Long,
    )

    private var appsByKey: MutableMap<AppKey, AppInfo> = linkedMapOf()
    private var catalogGeneration: Long = 0L
    private var isInitialized = false

    // ponytail: reads theme settings internally so iconLoader lambdas stay parameterless.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private val appContainer by lazy {
        (context.applicationContext as SearchApplication).container
    }
    private val settingsRepository by lazy {
        appContainer.appSearchSettingsRepo
    }
    private val appearanceSettingsRepository by lazy {
        appContainer.settingsRepository
    }
    private var currentSettings: AppSearchSettings? = null

    @Volatile
    private var cachedColors: Triple<Int, Int, Int>? = null

    private data class IconConfigSignature(
        val suffix: String,
        val hash: String,
    )

    @Volatile
    private var currentIconConfigSignature: IconConfigSignature? = null

    private fun getCachedThemeColors(): Triple<Int, Int, Int> {
        val existing = cachedColors
        if (existing != null) return existing
        return getThemeColors(context).also { cachedColors = it }
    }

    private fun getIconBackgroundAlpha(): Float =
        appearanceSettingsRepository.appListIconBackgroundTransparency.value.coerceIn(0f, 1f)

    private fun invalidateIconCaches(clearDisk: Boolean) {
        cachedColors = null
        currentIconConfigSignature = null
        iconCache.evictAll()
        if (clearDisk) {
            scope.launch(Dispatchers.IO) {
                renderedIconDiskCache.clearAll()
            }
        }
    }

    private fun computeIconConfigSignature(
        themedIconsEnabled: Boolean,
        themeAllIcons: Boolean,
        iconPackPackageName: String,
        colors: Triple<Int, Int, Int>,
        backgroundAlpha: Float,
    ): IconConfigSignature {
        val suffix =
            buildString {
                append(":c=${colors.first}_${colors.third}")
                append(":ba=$backgroundAlpha")
                if (iconPackPackageName.isNotEmpty()) append(":pack=$iconPackPackageName")
                if (themedIconsEnabled) {
                    append(":themed")
                    if (themeAllIcons) append(":all")
                }
            }
        return IconConfigSignature(
            suffix = suffix,
            hash = Integer.toHexString(suffix.hashCode()),
        )
    }

    private fun currentIconSignature(): IconConfigSignature {
        val existing = currentIconConfigSignature
        if (existing != null) return existing
        val s = currentSettings ?: settingsRepository.value
        val colors = getCachedThemeColors()
        val backgroundAlpha = getIconBackgroundAlpha()
        return computeIconConfigSignature(
            themedIconsEnabled = s.themedIconsEnabled,
            themeAllIcons = s.themeAllIcons,
            iconPackPackageName = s.iconPackPackageName,
            colors = colors,
            backgroundAlpha = backgroundAlpha,
        ).also { currentIconConfigSignature = it }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    private val componentCallbacks =
        object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                invalidateIconCaches(clearDisk = false)
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                iconCache.evictAll()
            }
        }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val launcherAppsCallback =
        object : LauncherApps.Callback() {
            @Deprecated("Deprecated in Java")
            override fun onPackageAdded(
                packageName: String,
                user: UserHandle,
            ) {
                scope.launch { upsertPackage(packageName, user) }
            }

            @Deprecated("Deprecated in Java")
            override fun onPackageRemoved(
                packageName: String,
                user: UserHandle,
            ) {
                scope.launch { removePackage(packageName, user) }
            }

            @Deprecated("Deprecated in Java")
            override fun onPackageChanged(
                packageName: String,
                user: UserHandle,
            ) {
                scope.launch { upsertPackage(packageName, user, forceRefresh = true) }
            }

            @Deprecated("Deprecated in Java")
            override fun onPackagesAvailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) {
                scope.launch { upsertPackages(packageNames, user, forceRefresh = true) }
            }

            @Deprecated("Deprecated in Java")
            override fun onPackagesUnavailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) {
                scope.launch {
                    if (replacing) {
                        invalidatePackages(packageNames, user)
                    } else {
                        removePackages(packageNames, user)
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onShortcutsChanged(
                packageName: String,
                shortcuts: MutableList<android.content.pm.ShortcutInfo>,
                user: UserHandle,
            ) {
            }
        }

    init {
        launcherApps.registerCallback(launcherAppsCallback, android.os.Handler(android.os.Looper.getMainLooper()))
        context.registerComponentCallbacks(componentCallbacks)

        // App theme (palette / light-dark / pure black) drives themed icon colors.
        scope.launch {
            var previous: com.mrndstvndv.search.provider.settings.ThemePreferences? = null
            appearanceSettingsRepository.themePreferences.collectLatest { prefs ->
                if (previous != null && previous != prefs) {
                    invalidateIconCaches(clearDisk = true)
                }
                previous = prefs
            }
        }

        // Background transparency also changes rendered adaptive/themed icons.
        scope.launch {
            var previousAlpha: Float? = null
            appearanceSettingsRepository.appListIconBackgroundTransparency.collectLatest { alpha ->
                if (previousAlpha != null && previousAlpha != alpha) {
                    invalidateIconCaches(clearDisk = true)
                }
                previousAlpha = alpha
            }
        }

        // Watch theme settings to invalidate icon cache without full app list refresh.
        scope.launch {
            settingsRepository.flow.collectLatest { settings ->
                val prev = currentSettings
                currentSettings = settings
                if (prev != null) {
                    if (prev.themedIconsEnabled != settings.themedIconsEnabled ||
                        prev.themeAllIcons != settings.themeAllIcons ||
                        prev.iconPackPackageName != settings.iconPackPackageName
                    ) {
                        invalidateIconCaches(clearDisk = true)
                    }
                    if (prev.includeWorkApps != settings.includeWorkApps) {
                        refresh()
                    }
                }
            }
        }
    }

    fun dispose() {
        try {
            launcherApps.unregisterCallback(launcherAppsCallback)
        } catch (_: Exception) {
        }
        try {
            context.unregisterComponentCallbacks(componentCallbacks)
        } catch (_: Exception) {
        }
    }

    suspend fun initialize() {
        val startNs = if (BuildConfig.DEBUG) System.nanoTime() else 0L
        if (!initializeStarted.compareAndSet(false, true)) {
            reloadAllApps(onlyIfUninitialized = true)
            return
        }

        val includeWorkApps = settingsRepository.value.includeWorkApps
        val diskSnapshot = withContext(Dispatchers.IO) { diskCache.read(includeWorkApps) }
        if (diskSnapshot != null && diskSnapshot.apps.isNotEmpty()) {
            cacheMutex.withLock {
                if (appsByKey.isEmpty()) {
                    val map = LinkedHashMap<AppKey, AppInfo>(diskSnapshot.apps.size * 2)
                    diskSnapshot.apps.forEach { app ->
                        map[AppKey(app.packageName, app.userSerialNumber)] = app
                    }
                    appsByKey = map
                    diskSnapshot.launcherActivities.forEach { (pair, activity) ->
                        launcherActivities[AppKey(pair.first, pair.second)] = activity
                    }
                    publishCatalogLocked()
                }
            }
            if (BuildConfig.DEBUG) {
                val diskMs = (System.nanoTime() - startNs) / 1_000_000.0
                Log.d("SearchPerf", "AppListRepository.initialize() diskHit=${"%.2f".format(diskMs)}ms apps=${_catalog.value.apps.size}")
            }
        }

        reloadAllApps(onlyIfUninitialized = true, forceWriteDiskCache = diskSnapshot == null)
        scheduleIconPrewarm()

        if (BuildConfig.DEBUG) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            Log.d("SearchPerf", "AppListRepository.initialize() total=${"%.2f".format(elapsedMs)}ms apps=${_catalog.value.apps.size}")
        }
    }

    /** Synchronous RAM icon lookup using current theme settings. Zero allocations on hit. */
    fun getCachedIcon(
        packageName: String,
        userSerialNumber: Long = 0L,
    ): Bitmap? {
        val signature = currentIconSignature()
        val cacheKey = "$packageName:$userSerialNumber${signature.suffix}"
        return iconCache.get(cacheKey)
    }

    /** Synchronous RAM icon lookup with explicit theme settings. */
    fun getCachedIcon(
        packageName: String,
        themedIconsEnabled: Boolean,
        themeAllIcons: Boolean,
        iconPackPackageName: String,
        userSerialNumber: Long = 0L,
    ): Bitmap? {
        val colors = getCachedThemeColors()
        val backgroundAlpha = getIconBackgroundAlpha()
        val signature =
            computeIconConfigSignature(
                themedIconsEnabled = themedIconsEnabled,
                themeAllIcons = themeAllIcons,
                iconPackPackageName = iconPackPackageName,
                colors = colors,
                backgroundAlpha = backgroundAlpha,
            )
        val cacheKey = "$packageName:$userSerialNumber${signature.suffix}"
        return iconCache.get(cacheKey)
    }

    /** Loads icon for the given package using current theme settings. */
    suspend fun getIcon(
        packageName: String,
        userSerialNumber: Long = 0L,
    ): Bitmap? {
        val s = currentSettings ?: settingsRepository.value
        return getIcon(
            packageName = packageName,
            themedIconsEnabled = s.themedIconsEnabled,
            themeAllIcons = s.themeAllIcons,
            iconPackPackageName = s.iconPackPackageName,
            userSerialNumber = userSerialNumber,
        )
    }

    /** Loads icon with explicit theme settings. Used by composables that need to key on settings. */
    suspend fun getIcon(
        packageName: String,
        themedIconsEnabled: Boolean,
        themeAllIcons: Boolean,
        iconPackPackageName: String,
        userSerialNumber: Long = 0L,
    ): Bitmap? {
        // ponytail: composite cache key so toggling themes doesn't serve stale icons.
        val colors = getCachedThemeColors()
        val backgroundAlpha = getIconBackgroundAlpha()
        val signature =
            computeIconConfigSignature(
                themedIconsEnabled = themedIconsEnabled,
                themeAllIcons = themeAllIcons,
                iconPackPackageName = iconPackPackageName,
                colors = colors,
                backgroundAlpha = backgroundAlpha,
            )
        val cacheKey = "$packageName:$userSerialNumber${signature.suffix}"

        iconCache.get(cacheKey)?.let { return it }

        val icon =
            withContext(Dispatchers.IO) {
                renderedIconDiskCache.read(packageName, userSerialNumber, signature.hash)?.let {
                    return@withContext it
                }
                val rendered =
                    loadAppIconBitmap(
                        context = context,
                        packageName = packageName,
                        iconSize = iconSize,
                        themedIconsEnabled = themedIconsEnabled,
                        themeAllIcons = themeAllIcons,
                        iconPackPackageName = iconPackPackageName,
                        userSerialNumber = userSerialNumber,
                        backgroundAlpha = backgroundAlpha,
                        knownLauncherActivity = launcherActivities[AppKey(packageName, userSerialNumber)],
                        cachedThemeColors = colors,
                    )
                if (rendered != null) {
                    renderedIconDiskCache.write(packageName, userSerialNumber, signature.hash, rendered)
                }
                rendered
            }

        if (icon != null) {
            iconCache.put(cacheKey, icon)
        }
        return icon
    }

    suspend fun refresh() {
        invalidateIconCaches(clearDisk = false)
        reloadAllApps(forceWriteDiskCache = true)
    }

    private fun scheduleIconPrewarm() {
        if (!prewarmStarted.compareAndSet(false, true)) return
        appContainer.applicationScope.launch(Dispatchers.IO) {
            val semaphore = Semaphore(2)
            val targets = linkedSetOf<Pair<String, Long>>()

            val mySerial = userManager.getSerialNumberForUser(android.os.Process.myUserHandle())
            settingsRepository.value.pinnedApps.forEach { pkg ->
                targets.add(pkg to mySerial)
            }

            runCatching {
                appContainer.recentAppsRepository.getRecentApps(limit = 10).firstOrNull().orEmpty()
            }.getOrDefault(emptyList()).forEach { recent ->
                targets.add(recent.packageName to recent.userSerialNumber)
            }

            appContainer.rankingRepository.getTopResultIdsByPrefix("app-list:", 30).forEach { resultId ->
                val withoutPrefix = resultId.removePrefix("app-list:")
                val sep = withoutPrefix.lastIndexOf(':')
                if (sep > 0) {
                    val pkg = withoutPrefix.substring(0, sep)
                    val serial = withoutPrefix.substring(sep + 1).toLongOrNull() ?: 0L
                    targets.add(pkg to serial)
                }
            }

            coroutineScope {
                targets.map { (pkg, serial) ->
                    async {
                        if (getCachedIcon(pkg, serial) == null) {
                            semaphore.withPermit {
                                getIcon(pkg, serial)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private suspend fun reloadAllApps(
        onlyIfUninitialized: Boolean = false,
        forceWriteDiskCache: Boolean = false,
    ) {
        cacheMutex.withLock {
            if (onlyIfUninitialized && isInitialized) return

            val includeWorkApps = settingsRepository.value.includeWorkApps
            val (apps, discoveredActivities) =
                withContext(Dispatchers.IO) {
                    val activityMap = HashMap<AppKey, String>()
                    val resolvedApps =
                        userManager.userProfiles
                            .filter { user -> includeWorkApps || !isWorkProfile(user) }
                            .flatMap { user ->
                                val serialNumber = userManager.getSerialNumberForUser(user)
                                launcherApps.getActivityList(null, user).mapNotNull { activityInfo ->
                                    val packageName = activityInfo.componentName.packageName
                                    val label =
                                        activityInfo.label
                                            ?.toString()
                                            ?.takeIf { it.isNotBlank() }
                                            ?: return@mapNotNull null
                                    activityMap.putIfAbsent(
                                        AppKey(packageName, serialNumber),
                                        activityInfo.componentName.className,
                                    )
                                    AppInfo(packageName, label, serialNumber)
                                }
                            }.distinctBy { "${it.packageName}:${it.userSerialNumber}" }
                            .sortedBy { it.labelLower }
                    resolvedApps to activityMap
                }
            val newMap =
                apps.associateByTo(LinkedHashMap(apps.size * 2)) {
                    AppKey(
                        packageName = it.packageName,
                        userSerialNumber = it.userSerialNumber,
                    )
                }

            launcherActivities.clear()
            launcherActivities.putAll(discoveredActivities)
            isInitialized = true
            if (appsByKey == newMap) {
                if (forceWriteDiskCache) {
                    persistDiskCacheAsync(includeWorkApps, _catalog.value.apps)
                }
                return
            }

            appsByKey = newMap
            publishCatalogLocked()
            persistDiskCacheAsync(includeWorkApps, _catalog.value.apps)
        }
    }

    private suspend fun upsertPackage(
        packageName: String,
        user: UserHandle,
        forceRefresh: Boolean = false,
    ) {
        cacheMutex.withLock {
            val update =
                withContext(Dispatchers.IO) {
                    if (!isUserIncluded(user)) return@withContext null
                    val userSerialNumber = userManager.getSerialNumberForUser(user)
                    if (userSerialNumber < 0) return@withContext null
                    resolveAppInfoForUserPackage(packageName, user, userSerialNumber)
                        .let { Triple(userSerialNumber, it?.first, it?.second) }
                }
                    ?: return
            val (userSerialNumber, appInfo, activityClassName) = update
            val key = AppKey(packageName, userSerialNumber)
            val previous = appsByKey[key]

            val changed =
                if (appInfo == null) {
                    launcherActivities.remove(key)
                    appsByKey.remove(key) != null
                } else {
                    if (activityClassName != null) {
                        launcherActivities[key] = activityClassName
                    }
                    if (previous != appInfo) {
                        appsByKey[key] = appInfo
                        true
                    } else {
                        false
                    }
                }

            if (!changed && !forceRefresh) return
            evictIconCacheForPackage(packageName)
            publishCatalogLocked()
            persistDiskCacheAsync(settingsRepository.value.includeWorkApps, _catalog.value.apps)
        }
    }

    private suspend fun upsertPackages(
        packageNames: Array<out String>,
        user: UserHandle,
        forceRefresh: Boolean = false,
    ) {
        cacheMutex.withLock {
            if (packageNames.isEmpty()) return
            val resolved =
                withContext(Dispatchers.IO) {
                    if (!isUserIncluded(user)) return@withContext null
                    val userSerialNumber = userManager.getSerialNumberForUser(user)
                    if (userSerialNumber < 0) return@withContext null
                    val updates =
                        packageNames.associateWith { packageName ->
                            resolveAppInfoForUserPackage(packageName, user, userSerialNumber)
                        }
                    userSerialNumber to updates
                }
                    ?: return
            val (userSerialNumber, updates) = resolved
            var changed = false
            updates.forEach { (packageName, pair) ->
                val key = AppKey(packageName, userSerialNumber)
                val previous = appsByKey[key]
                val appInfo = pair?.first
                val activityClassName = pair?.second
                if (appInfo == null) {
                    launcherActivities.remove(key)
                    if (appsByKey.remove(key) != null) {
                        changed = true
                    }
                } else {
                    if (activityClassName != null) {
                        launcherActivities[key] = activityClassName
                    }
                    if (previous != appInfo) {
                        appsByKey[key] = appInfo
                        changed = true
                    }
                }
            }

            if (!changed && !forceRefresh) return
            packageNames.forEach { evictIconCacheForPackage(it) }
            publishCatalogLocked()
            persistDiskCacheAsync(settingsRepository.value.includeWorkApps, _catalog.value.apps)
        }
    }

    private suspend fun removePackage(
        packageName: String,
        user: UserHandle,
    ) {
        cacheMutex.withLock {
            val userSerialNumber =
                withContext(Dispatchers.IO) { userManager.getSerialNumberForUser(user) }
            if (userSerialNumber < 0) return
            val key = AppKey(packageName, userSerialNumber)
            launcherActivities.remove(key)
            val removed = appsByKey.remove(key) != null
            if (!removed) return
            evictIconCacheForPackage(packageName)
            publishCatalogLocked()
            persistDiskCacheAsync(settingsRepository.value.includeWorkApps, _catalog.value.apps)
        }
    }

    private suspend fun removePackages(
        packageNames: Array<out String>,
        user: UserHandle,
    ) {
        cacheMutex.withLock {
            if (packageNames.isEmpty()) return
            val userSerialNumber =
                withContext(Dispatchers.IO) { userManager.getSerialNumberForUser(user) }
            if (userSerialNumber < 0) return
            var changed = false
            packageNames.forEach { packageName ->
                val key = AppKey(packageName, userSerialNumber)
                launcherActivities.remove(key)
                val removed = appsByKey.remove(key) != null
                if (removed) {
                    changed = true
                    evictIconCacheForPackage(packageName)
                }
            }

            if (!changed) return
            publishCatalogLocked()
            persistDiskCacheAsync(settingsRepository.value.includeWorkApps, _catalog.value.apps)
        }
    }

    private suspend fun invalidatePackages(
        packageNames: Array<out String>,
        user: UserHandle,
    ) {
        cacheMutex.withLock {
            if (packageNames.isEmpty()) return
            val isValidUser =
                withContext(Dispatchers.IO) {
                    isUserIncluded(user) && userManager.getSerialNumberForUser(user) >= 0
                }
            if (!isValidUser) return

            packageNames.forEach { evictIconCacheForPackage(it) }
            publishCatalogLocked()
        }
    }

    private fun resolveAppInfoForUserPackage(
        packageName: String,
        user: UserHandle,
        userSerialNumber: Long,
    ): Pair<AppInfo, String>? {
        val activityInfo =
            launcherApps.getActivityList(packageName, user).firstOrNull { activity ->
                activity.label?.toString()?.isNotBlank() == true
            } ?: return null

        val label = activityInfo.label.toString().takeIf { it.isNotBlank() } ?: return null
        return AppInfo(packageName = packageName, label = label, userSerialNumber = userSerialNumber) to
            activityInfo.componentName.className
    }

    private fun publishCatalogLocked() {
        val sortedApps =
            appsByKey.values.sortedWith(
                compareBy<AppInfo> { it.labelLower }
                    .thenBy { it.packageNameLower }
                    .thenBy { it.userSerialNumber },
            )
        catalogGeneration += 1
        _catalog.value =
            AppCatalog(
                generation = catalogGeneration,
                apps = sortedApps,
                packageNames = sortedApps.map { it.packageName }.toSet(),
            )
    }

    private fun persistDiskCacheAsync(
        includeWorkApps: Boolean,
        appsSnapshot: List<AppInfo>,
    ) {
        val activitySnapshot = HashMap<Pair<String, Long>, String>(launcherActivities.size)
        launcherActivities.forEach { (key, className) ->
            activitySnapshot[key.packageName to key.userSerialNumber] = className
        }
        scope.launch(Dispatchers.IO) {
            diskCache.write(
                includeWorkApps = includeWorkApps,
                apps = appsSnapshot,
                launcherActivities = activitySnapshot,
            )
        }
    }

    private fun evictIconCacheForPackage(packageName: String) {
        val prefix = "$packageName:"
        iconCache.snapshot().keys.forEach { key ->
            if (key.startsWith(prefix)) {
                iconCache.remove(key)
            }
        }
        scope.launch(Dispatchers.IO) {
            renderedIconDiskCache.evictPackage(packageName)
        }
    }

    private fun isUserIncluded(user: UserHandle): Boolean {
        val includeWorkApps = settingsRepository.value.includeWorkApps
        return includeWorkApps || !isWorkProfile(user)
    }

    private fun isWorkProfile(user: UserHandle): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val crossProfileApps = context.getSystemService(Context.CROSS_PROFILE_APPS_SERVICE) as? android.content.pm.CrossProfileApps
            if (crossProfileApps?.isManagedProfile(user) == true) {
                return true
            }
        }
        return user != android.os.Process.myUserHandle()
    }

    companion object {
        @Volatile
        private var INSTANCE: AppListRepository? = null

        fun getInstance(
            context: Context,
            iconSize: Int,
        ): AppListRepository =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: AppListRepository(context.applicationContext, iconSize).also { INSTANCE = it }
            }
    }
}

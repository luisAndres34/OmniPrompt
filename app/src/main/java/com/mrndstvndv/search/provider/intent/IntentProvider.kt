package com.mrndstvndv.search.provider.intent

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import com.mrndstvndv.search.R
import com.mrndstvndv.search.provider.Provider
import com.mrndstvndv.search.provider.ProviderRankingRepository
import com.mrndstvndv.search.provider.apps.AppListRepository
import com.mrndstvndv.search.provider.model.ProviderResult
import com.mrndstvndv.search.provider.model.Query
import com.mrndstvndv.search.provider.model.SearchTrigger
import com.mrndstvndv.search.provider.model.TriggerInvocation
import com.mrndstvndv.search.provider.model.TriggerParser
import com.mrndstvndv.search.provider.model.TriggerResultPolicy
import com.mrndstvndv.search.provider.model.createTriggerResult
import com.mrndstvndv.search.provider.model.dynamicTriggerFrequencyQuery
import com.mrndstvndv.search.provider.settings.ProviderSettingsRepository
import com.mrndstvndv.search.provider.settings.SettingsRepository
import com.mrndstvndv.search.util.FuzzyMatcher
import com.mrndstvndv.search.util.TypoFallbackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Provider for launching Android intents based on fuzzy-matched titles.
 *
 * Users type keywords that fuzzy match against intent titles to launch intents.
 */
class IntentProvider(
    private val context: Context,
    private val globalSettingsRepository: SettingsRepository,
    private val settingsRepository: ProviderSettingsRepository<IntentSettings>,
    private val appListRepository: AppListRepository,
    private val rankingRepository: ProviderRankingRepository,
) : Provider {
    override val id: String = "intent"
    override val displayName: String = context.getString(R.string.provider_intent_launcher)

    private val badgedIconCache =
        object : LruCache<String, Bitmap>(BADGED_ICON_CACHE_MAX_KB) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
        }

    @Volatile
    private var lastThemeSignature: String? = null

    private fun currentThemeSignature(): String {
        val prefs = globalSettingsRepository.themePreferences.value
        val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val signature = "${prefs.mode.name}:${prefs.palette.name}:${prefs.pureBlack}:$nightMode"
        val prev = lastThemeSignature
        if (prev != null && prev != signature) {
            badgedIconCache.evictAll()
        }
        lastThemeSignature = signature
        return signature
    }

    private fun buildIconCacheKey(config: IntentConfig): String {
        val themeSig = currentThemeSignature()
        return "${config.id}:${config.customIconPath.orEmpty()}:${config.packageName}:$themeSig"
    }

    private fun getCachedBadgedIcon(config: IntentConfig): Bitmap? =
        badgedIconCache.get(buildIconCacheKey(config))

    override val triggers: List<SearchTrigger>
        get() =
            settingsRepository.value.configs
                .filter { it.hasQuerySlot }
                .map { config ->
                    SearchTrigger.create(
                        id = config.id,
                        ownerProviderId = id,
                        label = config.title,
                        vectorIcon = Icons.Outlined.Share,
                        iconLoader = getIconLoader(config),
                        resultPolicy = TriggerResultPolicy.EXCLUSIVE,
                        execute = { invocation -> executeIntentTrigger(config.id, invocation) },
                    )
                }

    private suspend fun executeIntentTrigger(
        configId: String,
        invocation: TriggerInvocation,
    ): List<ProviderResult> {
        val settings = settingsRepository.value
        val config = settings.configs.firstOrNull { it.id == configId } ?: return emptyList()

        val payload = invocation.payload
        val systemLabel = context.getString(R.string.intent_system)
        val targetLabel = config.packageName.ifEmpty { systemLabel }
        val subtitle =
            if (payload.isNotEmpty()) {
                context.getString(
                    R.string.intent_result_subtitle_with_payload,
                    payload,
                    targetLabel,
                )
            } else if (config.hasQuerySlot) {
                context.getString(R.string.intent_payload_required_hint)
            } else {
                targetLabel
            }

        val cachedIcon = getCachedBadgedIcon(config)
        return listOf(
            createTriggerResult(
                invocation = invocation,
                id = "$id:${config.id}",
                title = config.title,
                subtitle = subtitle,
                icon = cachedIcon,
                vectorIcon = Icons.Outlined.Share,
                iconLoader = if (cachedIcon != null) null else getIconLoader(config),
                providerId = id,
                triggerId = config.id,
                onSelect = { executeIntent(config, payload) },
            ),
        )
    }

    override fun canHandle(query: Query): Boolean {
        val isEnabled = globalSettingsRepository.enabledProviders.value[id] ?: true
        if (!isEnabled) return false

        val cleaned = query.trimmedText
        if (cleaned.isBlank()) return false

        val settings = settingsRepository.value
        val configs = settings.configs
        return configs.isNotEmpty()
    }

    override suspend fun query(query: Query): List<ProviderResult> {
        val cleaned = query.trimmedText
        if (cleaned.isBlank()) return emptyList()

        val settings = settingsRepository.value
        val configs = settings.configs.filterNot { it.id in query.suppressedTriggerIds }
        if (configs.isEmpty()) return emptyList()

        val parsedTrigger = TriggerParser.parse(cleaned)
        val searchTerm = parsedTrigger.firstToken
        val searchTermLower = searchTerm.lowercase()
        val searchTermMask = FuzzyMatcher.computeQueryMask(searchTermLower)

        // Fuzzy match first word against titles
        val scored =
            configs.mapNotNull { config ->
                if ((config.titleMask and searchTermMask) != searchTermMask) return@mapNotNull null
                val titleMatch = FuzzyMatcher.match(searchTermLower, config.title, config.titleLower)
                if (titleMatch != null) {
                    Triple(config, titleMatch.score, titleMatch.matchedIndices)
                } else {
                    null
                }
            }.sortedByDescending { it.second }

        if (scored.isEmpty()) {
            val rawPayload = parsedTrigger.payload.trim()
            // Nothing matched at all — try a typo-tolerant fallback over
            // configured shortcut titles.
            return TypoFallbackMatcher.match(
                queryLower = searchTermLower,
                candidates = configs,
                labelOf = { it.titleLower },
                frequencyOf = { config -> rankingRepository.getGlobalResultFrequency("$id:${config.id}") },
            ).mapIndexed { index, match ->
                buildIntentResult(
                    config = match.item,
                    matchedIndices = emptyList(),
                    isBestMatch = index == 0,
                    rawPayload = rawPayload,
                    searchTerm = searchTerm,
                    hasPayloadSeparator = parsedTrigger.hasPayloadSeparator,
                )
            }
        }

        val rawPayload = parsedTrigger.payload.trim()

        return scored.mapIndexed { index, (config, _, matchedIndices) ->
            buildIntentResult(
                config = config,
                matchedIndices = matchedIndices,
                isBestMatch = index == 0,
                rawPayload = rawPayload,
                searchTerm = searchTerm,
                hasPayloadSeparator = parsedTrigger.hasPayloadSeparator,
            )
        }
    }

    private fun buildIntentResult(
        config: IntentConfig,
        matchedIndices: List<Int>,
        isBestMatch: Boolean,
        rawPayload: String,
        searchTerm: String,
        hasPayloadSeparator: Boolean,
    ): ProviderResult {
        val systemLabel = context.getString(R.string.intent_system)
        val payloadHint = context.getString(R.string.intent_payload_required_hint)

        // Only the single best match shows the actual payload text — the
        // rest just show a hint, to avoid displaying a misleading
        // substitution preview for a less-likely match.
        val displayPayload =
            if (isBestMatch) {
                if (rawPayload.isNotEmpty()) {
                    rawPayload
                } else if (config.hasQuerySlot) {
                    payloadHint
                } else {
                    ""
                }
            } else {
                if (config.hasQuerySlot) payloadHint else ""
            }

        val targetLabel = config.packageName.ifEmpty { systemLabel }

        val cachedIcon = getCachedBadgedIcon(config)
        return ProviderResult(
            id = "$id:${config.id}",
            title = config.title,
            subtitle =
                if (displayPayload.isNotEmpty()) {
                    context.getString(
                        R.string.intent_result_subtitle_with_payload,
                        displayPayload,
                        targetLabel,
                    )
                } else {
                    targetLabel
                },
            icon = cachedIcon,
            vectorIcon = Icons.Outlined.Share,
            iconLoader = if (cachedIcon != null) null else getIconLoader(config),
            providerId = id,
            onSelect = { executeIntent(config, rawPayload) },
            keepOverlayUntilExit = true,
            matchedTitleIndices = matchedIndices,
            frequencyQuery =
                if (config.hasQuerySlot && hasPayloadSeparator) {
                    dynamicTriggerFrequencyQuery(searchTerm)
                } else {
                    searchTerm
                },
        )
    }

    private suspend fun executeIntent(
        config: IntentConfig,
        rawPayload: String,
    ) {
        // Resolve payload using template
        val resolvedPayload =
            when {
                config.payloadTemplate == null -> rawPayload
                config.payloadTemplate.contains(
                    "\$query",
                ) -> config.payloadTemplate.replace("\$query", rawPayload)
                else -> config.payloadTemplate // Fixed template
            }

        // Resolve the intent data URI using the same $query substitution rules as extras.
        val resolvedData =
            config.data?.let { template ->
                if (template.contains("\$query")) template.replace("\$query", rawPayload) else template
            }?.trim()?.takeIf { it.isNotEmpty() }

        val intent =
            Intent().apply {
                action = config.action

                // Set package or class name if specified
                if (config.packageName.isNotEmpty()) {
                    if (!config.className.isNullOrEmpty()) {
                        val resolvedClassName =
                            expandComponentClassName(config.packageName, config.className)
                        setClassName(config.packageName, resolvedClassName)
                    } else {
                        setPackage(config.packageName)
                    }
                }

                // Standard intent handling based on action.
                // The explicit `data` field (if configured) always takes precedence as the URI
                // source; otherwise VIEW/SENDTO fall back to treating the payload itself as a URI.
                when (config.action) {
                    Intent.ACTION_SEND -> {
                        type = config.type
                        putExtra(Intent.EXTRA_TEXT, resolvedPayload)
                    }
                    Intent.ACTION_VIEW, Intent.ACTION_SENDTO -> {
                        val uriString = resolvedData ?: resolvedPayload.takeIf { it.isNotEmpty() }
                        if (uriString != null) {
                            val uri = android.net.Uri.parse(uriString)
                            if (!config.type.isNullOrEmpty()) {
                                setDataAndType(uri, config.type)
                            } else {
                                data = uri
                            }
                        } else {
                            type = config.type
                        }
                    }
                    else -> {
                        // Custom actions (e.g. third-party automation intents) rely on the
                        // explicit `data` field rather than repurposing the payload as a URI.
                        if (resolvedData != null) {
                            val uri = android.net.Uri.parse(resolvedData)
                            if (!config.type.isNullOrEmpty()) {
                                setDataAndType(uri, config.type)
                            } else {
                                data = uri
                            }
                        } else {
                            type = config.type
                        }
                    }
                }

                // Custom extras with $query replacement
                config.extras.forEach { extra ->
                    val resolvedExtraValue = extra.value.replace("\$query", rawPayload)
                    putExtra(extra.key, resolvedExtraValue)
                }

                // FLAG_ACTIVITY_NEW_TASK is required since we start this from a non-Activity
                // context.
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        withContext(Dispatchers.Main) {
            try {
                val oldPolicy = android.os.StrictMode.getVmPolicy()
                try {
                    android.os.StrictMode.setVmPolicy(android.os.StrictMode.VmPolicy.Builder().build())
                    context.startActivity(intent)
                } finally {
                    android.os.StrictMode.setVmPolicy(oldPolicy)
                }
            } catch (e: Exception) {
                // Fallback for ACTION_SEND with URL
                if (config.action == Intent.ACTION_SEND && resolvedPayload.isNotEmpty() &&
                    (resolvedPayload.startsWith("http://") || resolvedPayload.startsWith("https://"))
                ) {
                    val fallbackIntent =
                        Intent(Intent.ACTION_VIEW).apply {
                            data = android.net.Uri.parse(resolvedPayload)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    try {
                        context.startActivity(fallbackIntent)
                        return@withContext
                    } catch (e2: Exception) {
                        // Both failed
                    }
                }
                android.widget.Toast.makeText(
                    context,
                    e.localizedMessage ?: context.getString(R.string.toast_cant_open),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun getIconLoader(config: IntentConfig): (suspend () -> Bitmap?) {
        return {
            val cacheKey = buildIconCacheKey(config)
            badgedIconCache.get(cacheKey)?.let { return@let it }
            withContext(Dispatchers.IO) {
                badgedIconCache.get(cacheKey)?.let { return@withContext it }
                val baseBitmap =
                    when {
                        !config.customIconPath.isNullOrEmpty() -> {
                            try {
                                android.graphics.BitmapFactory.decodeFile(config.customIconPath)
                            } catch (e: Exception) {
                                null
                            }
                        }
                        config.packageName.isNotEmpty() -> {
                            appListRepository.getIcon(config.packageName)
                        }
                        else -> null
                    }
                if (baseBitmap != null) {
                    val badged =
                        com.mrndstvndv.search.util.createBadgedIcon(
                            context,
                            baseBitmap,
                            R.drawable.ic_share,
                        )
                    if (badged != null) {
                        badgedIconCache.put(cacheKey, badged)
                    }
                    badged
                } else {
                    null
                }
            }
        }
    }

    private companion object {
        const val BADGED_ICON_CACHE_MAX_KB = 4 * 1024
    }
}

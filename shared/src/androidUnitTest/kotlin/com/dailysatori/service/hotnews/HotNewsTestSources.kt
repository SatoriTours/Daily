package com.dailysatori.service.hotnews

import com.dailysatori.data.repository.SettingRepository
import kotlinx.serialization.json.Json

/**
 * Seeding for tests: nothing is added by default any more, so a test that exercises a platform has to
 * add it exactly like the app does. Non-suspend fixtures use this; suspend callers use [HotNewsStore.configure].
 */
internal fun SettingRepository.addHotNewsSourcesForTesting(
    vararg platforms: HotNewsPlatform,
    enabled: Boolean = true,
) {
    val json = Json { ignoreUnknownKeys = true }
    val current = getLargeValue(HotNewsStore.SOURCES_KEY)
        ?.let { runCatching { json.decodeFromString<HotNewsSourcePreferences>(it) }.getOrNull() }
        ?: HotNewsSourcePreferences()
    val added = platforms.associate { platform ->
        platform.key to HotNewsSourceConfig(enabled = enabled, feedUrl = platform.defaultFeedUrl, version = 1)
    }
    upsert(HotNewsStore.SOURCES_KEY, json.encodeToString(current.copy(sources = current.sources + added)))
}

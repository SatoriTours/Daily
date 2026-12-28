package com.dailysatori.service.hotnews

import com.dailysatori.data.repository.SettingRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.ktor.http.Url

/** How a hot-list platform is read: a feed the user brings, or the platform's own public ranking. */
const val HOT_NEWS_MODE_RSS = "rss"
const val HOT_NEWS_MODE_OFFICIAL = "official"

/**
 * [enabled] keeps the released on-disk default (true) on purpose: configurations written by earlier
 * versions may omit the field, and reading such a record as disabled would silently switch off a
 * source the user had enabled. "Not added" is expressed by the absence of an entry, never by this
 * default, and every write stores the value explicitly.
 */
@Serializable
data class HotNewsSourceConfig(
    val enabled: Boolean = true,
    val feedUrl: String = "",
    val version: Long = 0,
    val name: String = "",
    val mode: String = HOT_NEWS_MODE_RSS,
) {
    /** Official ranking only counts for a platform that really publishes a readable public page. */
    fun usesOfficialRanking(platform: HotNewsPlatform): Boolean =
        mode == HOT_NEWS_MODE_OFFICIAL && platform.supportsOfficialRanking
}

@Serializable
data class HotNewsSourcePreferences(
    val sources: Map<String, HotNewsSourceConfig> = emptyMap(),
    /**
     * Highest generation retired per platform. Absence of an entry means "not added"; this record keeps
     * a removal and a later re-add from reusing a generation, so an in-flight answer of the old
     * configuration can never match the new one.
     */
    val retiredGenerations: Map<String, Long> = emptyMap(),
) {
    /** An unadded platform has no configuration at all; the platform's own defaults are never implied. */
    fun source(platform: HotNewsPlatform): HotNewsSourceConfig =
        sources[platform.key] ?: HotNewsSourceConfig(enabled = false, feedUrl = "", name = "", mode = HOT_NEWS_MODE_RSS)

    fun isAdded(platform: HotNewsPlatform): Boolean = sources.containsKey(platform.key)

    /** Added platforms in the order the picker lists them, never an unadded placeholder. */
    fun addedPlatforms(platforms: List<HotNewsPlatform>): List<HotNewsPlatform> =
        platforms.filter(::isAdded)
}

class HotNewsStore(private val settings: SettingRepository) {
    // Every field is written explicitly, so a stored record never depends on a reader's default and an
    // older file without "enabled" is read by the released rule (enabled) rather than guessed.
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val settingsMutex = Mutex()
    private val mutablePreferences = MutableStateFlow(loadPreferences())
    val preferences = mutablePreferences.asStateFlow()

    private fun loadPreferences(): HotNewsSourcePreferences = settings.transaction {
        val stored = settings.getLargeValue(SOURCES_KEY)
        if (stored != null) {
            return@transaction runCatching { json.decodeFromString<HotNewsSourcePreferences>(stored) }
                .getOrElse { HotNewsSourcePreferences() }
        }
        val defaults = HotNewsSourcePreferences(
            sources = mapOf(
                HotNewsPlatform.GITHUB.key to HotNewsSourceConfig(mode = HOT_NEWS_MODE_OFFICIAL, version = 1),
                HotNewsPlatform.IT_HOME.key to HotNewsSourceConfig(feedUrl = HotNewsPlatform.IT_HOME.defaultFeedUrl, version = 1),
                HotNewsPlatform.CHINA_NEWS.key to HotNewsSourceConfig(feedUrl = HotNewsPlatform.CHINA_NEWS.defaultFeedUrl, version = 1),
                HotNewsPlatform.HACKER_NEWS.key to HotNewsSourceConfig(feedUrl = HotNewsPlatform.HACKER_NEWS.defaultFeedUrl, version = 1),
            ),
        )
        settings.upsert(SOURCES_KEY, json.encodeToString(defaults))
        defaults
    }

    suspend fun configure(
        platform: HotNewsPlatform,
        enabled: Boolean,
        feedUrl: String,
        name: String = "",
        mode: String = HOT_NEWS_MODE_RSS,
    ) = settingsMutex.withLock {
        val chosen = if (mode == HOT_NEWS_MODE_OFFICIAL && platform.supportsOfficialRanking) {
            HOT_NEWS_MODE_OFFICIAL
        } else {
            HOT_NEWS_MODE_RSS
        }
        // The address is kept whatever the active mode is: switching to the official entry and back must
        // not lose a working subscription, and the official mode simply does not read it.
        val url = normalizeNewsFeedUrl(feedUrl)
        val current = mutablePreferences.value
        val previous = current.source(platform)
        val generation = maxOf(previous.version, current.retiredGenerations[platform.key] ?: 0L) + 1
        val next = current.copy(sources = current.sources + (platform.key to
            HotNewsSourceConfig(enabled, url, generation, name.trim(), chosen)))
        settings.upsert(SOURCES_KEY, json.encodeToString(next))
        mutablePreferences.value = next
    }

    /** Removal deletes only the configuration: the cached board and any saved article stay untouched. */
    suspend fun remove(platform: HotNewsPlatform) = settingsMutex.withLock {
        val current = mutablePreferences.value
        if (!current.isAdded(platform)) return@withLock
        val retired = maxOf(
            current.source(platform).version,
            current.retiredGenerations[platform.key] ?: 0L,
        ) + 1
        val next = current.copy(
            sources = current.sources - platform.key,
            retiredGenerations = current.retiredGenerations + (platform.key to retired),
        )
        settings.upsert(SOURCES_KEY, json.encodeToString(next))
        mutablePreferences.value = next
    }
    fun load(platform: HotNewsPlatform): HotNewsBoard? = settings.getLargeValue("hot_news.v1:${platform.key}")?.let {
        runCatching { json.decodeFromString<HotNewsBoard>(it) }.getOrNull()
    }?.takeIf { it.platform == platform }
        ?.copy(refreshing = false)

    internal fun reserveMaintenanceFetch(platform: HotNewsPlatform, version: Long, now: Long): Boolean {
        val key = "hot_list_maintenance:${platform.key}"
        val last = settings.get(key)
        if (last?.substringBefore(':')?.toLongOrNull() == version &&
            last.substringAfter(':').toLongOrNull()?.let { now - it in 0 until 15 * 60_000L } == true
        ) return false
        settings.upsert(key, "$version:$now")
        return true
    }

    fun save(board: HotNewsBoard) {
        settings.upsert("hot_news.v1:${board.platform.key}", json.encodeToString(board.copy(refreshing = false)))
    }

    internal companion object { const val SOURCES_KEY = "hot_news.sources.v1" }
}

fun normalizeNewsFeedUrl(value: String): String {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return ""
    require(trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true))
    val url = Url(trimmed)
    require(url.protocol.name in setOf("http", "https") && url.host.isNotBlank())
    require(url.user.isNullOrBlank() && url.password.isNullOrBlank())
    return url.toString()
}

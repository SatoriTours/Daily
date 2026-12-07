package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOne
import app.cash.sqldelight.coroutines.mapToList
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.service.remotenews.RemoteFeedHistoryStrategy
import com.dailysatori.shared.db.Remote_news_source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.Clock

/** The address and credential that belong to one protocol of a news subscription. */
data class RemoteNewsModeConfig(val address: String, val token: String)

/** Stored values of remote_news_source.transport. */
const val REMOTE_NEWS_TRANSPORT_RSS = "rss"
const val REMOTE_NEWS_TRANSPORT_API = "api"

/**
 * Which protocols the stored source can really use. It is a property of the source itself, not of the
 * add route or the open form: a plain custom feed address has no documented JSON API, while a
 * documented news service keeps both protocols even when it was created over RSS.
 */
enum class RemoteNewsTransportCapability(val dbValue: String) {
    BOTH("both"),
    RSS_ONLY("rss_only"),
    ;

    companion object {
        /** Unknown or older values keep both protocols: stored data is never narrowed by a guess. */
        fun ofDbValue(value: String?): RemoteNewsTransportCapability =
            entries.firstOrNull { it.dbValue.equals(value?.trim(), ignoreCase = true) } ?: BOTH
    }
}

/** The capability really stored for this row (old databases read as [RemoteNewsTransportCapability.BOTH]). */
fun Remote_news_source.transportCapability(): RemoteNewsTransportCapability =
    RemoteNewsTransportCapability.ofDbValue(transport_capability)

class RemoteNewsSourceRepository(
    private val db: DailySatoriDatabase,
) {
    private val q get() = db.dailySatoriQueries

    fun getAll(): List<Remote_news_source> =
        q.selectRemoteNewsSources().executeAsList()

    fun observeAll(): Flow<List<Remote_news_source>> =
        q.selectRemoteNewsSources().asFlow().mapToList(Dispatchers.IO)

    fun observeTabLabels() = q.selectRemoteNewsTabLabels().observeNewsRows()

    fun getEnabled(): List<Remote_news_source> =
        q.selectEnabledRemoteNewsSources().executeAsList()

    fun observeEnabledCount(): Flow<Long> =
        q.countEnabledRemoteNewsSources().asFlow().mapToOne(Dispatchers.IO)

    fun getById(id: Long): Remote_news_source? =
        q.selectRemoteNewsSourceById(id).executeAsOneOrNull()

    /**
     * Adds or edits a subscription. A new source keeps the chosen first-import range (the product default
     * is the whole published history); editing an existing source never changes its stored range.
     */
    fun save(
        id: Long?,
        name: String,
        baseUrl: String,
        apiToken: String,
        enabled: Boolean,
        historyPolicy: String = RemoteFeedHistoryStrategy.ALL_HISTORY.dbValue,
        /** Null keeps the stored transport of an existing source; a new source defaults to RSS. */
        transport: String? = null,
        /** Only a plain custom feed is RSS-only; everything else keeps both protocols. */
        capability: RemoteNewsTransportCapability = RemoteNewsTransportCapability.BOTH,
    ) {
        val now = Clock.System.now().toEpochMilliseconds()
        val enabledValue = if (enabled) 1L else 0L
        val token = apiToken.trim()
        if (id == null) {
            q.insertRemoteNewsSourceWithHistoryPolicy(
                name.trim(), baseUrl.trim(), token, enabledValue, historyPolicy,
                transport ?: REMOTE_NEWS_TRANSPORT_RSS, now, now,
            )
            if (capability != RemoteNewsTransportCapability.BOTH) {
                q.selectRemoteNewsSources().executeAsList().maxByOrNull { it.id }?.let { created ->
                    q.setRemoteNewsSourceCapability(capability.dbValue, created.id)
                }
            }
            return
        }
        val resolved = transport ?: getById(id)?.transport ?: REMOTE_NEWS_TRANSPORT_RSS
        q.updateRemoteNewsSource(name.trim(), baseUrl.trim(), token, enabledValue, resolved, now, id)
    }

    /**
     * The stored address and credential of one protocol. Each protocol keeps its own slot: a token is
     * never copied into the other mode, and the active mirror base_url only fills a slot that has no
     * value yet.
     */
    fun modeConfig(id: Long, mode: com.dailysatori.service.contentsource.ContentTransportMode): RemoteNewsModeConfig {
        val source = getById(id) ?: return RemoteNewsModeConfig("", "")
        return when (mode) {
            com.dailysatori.service.contentsource.ContentTransportMode.API -> RemoteNewsModeConfig(
                address = source.api_base_url.ifBlank {
                    if (source.transport == REMOTE_NEWS_TRANSPORT_API) source.base_url else ""
                },
                token = source.api_token,
            )
            com.dailysatori.service.contentsource.ContentTransportMode.RSS -> RemoteNewsModeConfig(
                address = source.rss_url.ifBlank {
                    if (source.transport != REMOTE_NEWS_TRANSPORT_API) source.base_url else ""
                },
                token = source.rss_token,
            )
        }
    }

    /**
     * Saves one protocol's address and credential and makes it the active transport. The other slot,
     * the imported history and the sync position are untouched; base_url mirrors the active address.
     */
    fun saveMode(
        id: Long?,
        name: String,
        mode: com.dailysatori.service.contentsource.ContentTransportMode,
        address: String,
        token: String,
        enabled: Boolean,
        historyPolicy: String = RemoteFeedHistoryStrategy.ALL_HISTORY.dbValue,
        /** Null keeps the stored capability of an existing source. */
        capability: RemoteNewsTransportCapability? = null,
    ): Long {
        val now = Clock.System.now().toEpochMilliseconds()
        val apiMode = mode == com.dailysatori.service.contentsource.ContentTransportMode.API
        val cleanAddress = address.trim()
        val cleanToken = token.trim()
        val current = id?.let(::getById)
        val rssUrl = if (apiMode) current?.rss_url.orEmpty() else cleanAddress
        val rssToken = if (apiMode) current?.rss_token.orEmpty() else cleanToken
        val apiBase = if (apiMode) cleanAddress else current?.api_base_url.orEmpty()
        // The API token column is the API slot only; an RSS save never overwrites it.
        // api_token is the API slot only; it is never overwritten by an RSS save and never used as a mirror.
        val apiToken = if (apiMode) cleanToken else current?.api_token.orEmpty()
        val transport = if (apiMode) REMOTE_NEWS_TRANSPORT_API else REMOTE_NEWS_TRANSPORT_RSS
        if (id == null) {
            q.insertRemoteNewsSourceMode(
                name.trim(), cleanAddress, apiToken, if (enabled) 1L else 0L, historyPolicy, transport,
                rssUrl, rssToken, apiBase, now, now,
            )
            val createdId = getAll().maxByOrNull { it.id }!!.id
            if (capability != null) q.setRemoteNewsSourceCapability(capability.dbValue, createdId)
            return createdId
        }
        q.updateRemoteNewsSourceMode(
            name.trim(), cleanAddress, apiToken, if (enabled) 1L else 0L, transport,
            rssUrl, rssToken, apiBase, now, id,
        )
        return id
    }

    /** Switches only the pull protocol; the stored address, token, policy and history stay untouched. */
    fun setTransport(id: Long, transport: String) {
        q.updateRemoteNewsSourceTransport(transport, Clock.System.now().toEpochMilliseconds(), id)
    }

    /** The first-import range of an existing source; editing a source keeps its current policy. */
    fun setHistoryPolicy(id: Long, policy: String) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.updateRemoteNewsSourceHistoryPolicy(policy, now, id)
    }

    fun delete(id: Long) = q.deleteRemoteNewsSource(id)


}

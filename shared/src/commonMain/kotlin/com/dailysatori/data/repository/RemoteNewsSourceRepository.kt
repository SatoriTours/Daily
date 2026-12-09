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

/** Result of adding or editing one subscription; a duplicate is named instead of silently created. */
sealed interface RemoteNewsSaveResult {
    data class Created(val id: Long) : RemoteNewsSaveResult
    data class Updated(val id: Long) : RemoteNewsSaveResult
    /** The same purpose, transport, address and credential are already stored as [id]/[name]. */
    data class Duplicate(val id: Long, val name: String) : RemoteNewsSaveResult
}

class RemoteNewsSourceRepository(
    internal val db: DailySatoriDatabase,
) {
    private val q get() = db.dailySatoriQueries

    /** The shared ownership boundary for this database; used by sync entry points. */
    fun ownership(): com.dailysatori.service.contentsource.ContentSourceOwnershipGate =
        com.dailysatori.service.contentsource.ContentSourceOwnershipGate(db)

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
     * Removes the subscription from every list and stops its sync. The row stays with all imported
     * articles, so removal never deletes what was already read.
     */
    fun remove(id: Long) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.removeRemoteNewsSource(now, now, id)
    }

    /** The name is only a label: two subscriptions may share one and stay separate sources. */
    fun rename(id: Long, name: String) {
        val value = name.trim().takeIf { it.isNotBlank() } ?: return
        q.renameRemoteNewsSource(value, Clock.System.now().toEpochMilliseconds(), id)
    }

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
            // Insert and its optional capability stay in one transaction, and the created row is read
            // back by the connection that inserted it rather than by guessing the highest id.
            q.transaction {
                q.insertRemoteNewsSourceWithHistoryPolicy(
                    name.trim(), baseUrl.trim(), token, enabledValue, historyPolicy,
                    transport ?: REMOTE_NEWS_TRANSPORT_RSS, now, now,
                )
                if (capability != RemoteNewsTransportCapability.BOTH) {
                    q.setRemoteNewsSourceCapability(capability.dbValue, q.lastInsertedRowId().executeAsOne())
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
    /**
     * Compatibility entry: returns the row id, and a duplicate never creates a second row. Callers that
     * need to tell the user about a duplicate use [saveModeChecked].
     */
    fun saveMode(
        id: Long?,
        name: String,
        mode: com.dailysatori.service.contentsource.ContentTransportMode,
        address: String,
        token: String,
        enabled: Boolean,
        historyPolicy: String = RemoteFeedHistoryStrategy.ALL_HISTORY.dbValue,
        capability: RemoteNewsTransportCapability? = null,
        purpose: String? = null,
    ): Long = when (
        val result = saveModeChecked(id, name, mode, address, token, enabled, historyPolicy, capability, purpose)
    ) {
        is RemoteNewsSaveResult.Created -> result.id
        is RemoteNewsSaveResult.Updated -> result.id
        is RemoteNewsSaveResult.Duplicate -> result.id
    }

    fun saveModeChecked(
        id: Long?,
        name: String,
        mode: com.dailysatori.service.contentsource.ContentTransportMode,
        address: String,
        token: String,
        enabled: Boolean,
        historyPolicy: String = RemoteFeedHistoryStrategy.ALL_HISTORY.dbValue,
        /** Null keeps the stored capability of an existing source. */
        capability: RemoteNewsTransportCapability? = null,
        /** Only a new subscription stores its purpose; editing never rewrites what a source is for. */
        purpose: String? = null,
    ): RemoteNewsSaveResult {
        val now = Clock.System.now().toEpochMilliseconds()
        val apiMode = mode == com.dailysatori.service.contentsource.ContentTransportMode.API
        val cleanAddress = address.trim()
        val cleanToken = token.trim()
        val transport = if (apiMode) REMOTE_NEWS_TRANSPORT_API else REMOTE_NEWS_TRANSPORT_RSS
        // Adding and editing share one transaction: the identity check, the write and the returned row are
        // serialized with any concurrent add or edit.
        return q.transactionWithResult {
            val current = id?.let { q.selectRemoteNewsSourceById(it).executeAsOneOrNull() }
            if (id != null && current == null) {
                return@transactionWithResult RemoteNewsSaveResult.Duplicate(id, name.trim())
            }
            // An edit keeps what the row *is*: its stored purpose, never a caller-supplied one.
            val resolvedPurpose = current?.purpose?.takeIf { it.isNotBlank() }
                ?: purpose?.takeIf { it.isNotBlank() }
                ?: com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_NEWS
            val duplicate = q.selectLiveRemoteNewsSourcesByPurposeAddress(
                resolvedPurpose, cleanAddress, transport,
            ).executeAsList().firstOrNull { existing ->
                // Every *other* live row is a duplicate candidate: editing a row into another row's
                // identity is refused, while editing the row itself is not a collision.
                existing.id != (id ?: -1L) &&
                    (if (apiMode) existing.api_token == cleanToken else existing.rss_token == cleanToken)
            }
            if (duplicate != null) {
                return@transactionWithResult RemoteNewsSaveResult.Duplicate(duplicate.id, duplicate.name)
            }
            val rssUrl = if (apiMode) current?.rss_url.orEmpty() else cleanAddress
            val rssToken = if (apiMode) current?.rss_token.orEmpty() else cleanToken
            val apiBase = if (apiMode) cleanAddress else current?.api_base_url.orEmpty()
            // api_token is the API slot only; an RSS save never overwrites it and never mirrors it.
            val apiToken = if (apiMode) cleanToken else current?.api_token.orEmpty()
            val nextGeneration = if (current == null) {
                0L
            } else {
                val pullChanged = current.transport != transport || current.base_url != cleanAddress ||
                    current.api_token != apiToken || current.rss_url != rssUrl ||
                    current.rss_token != rssToken || current.api_base_url != apiBase
                current.config_generation + if (pullChanged) 1L else 0L
            }
            if (id == null) {
                q.insertRemoteNewsSourceMode(
                    name.trim(), cleanAddress, apiToken, if (enabled) 1L else 0L, historyPolicy, transport,
                    rssUrl, rssToken, apiBase, resolvedPurpose,
                    (capability ?: RemoteNewsTransportCapability.BOTH).dbValue,
                    now, now,
                )
                RemoteNewsSaveResult.Created(q.lastInsertedRowId().executeAsOne())
            } else {
                q.updateRemoteNewsSourceMode(
                    name.trim(), cleanAddress, apiToken, if (enabled) 1L else 0L, transport,
                    rssUrl, rssToken, apiBase, nextGeneration, now, id,
                )
                RemoteNewsSaveResult.Updated(id)
            }
        }
    }

    /**
     * A live source with the same purpose, effective address and transport. Only an exact match counts:
     * a different account, purpose, address or credential slot is a real second source, never a duplicate.
     */
    fun liveSourcesWithAddress(purpose: String, address: String, transport: String): List<Remote_news_source> =
        q.selectLiveRemoteNewsSourcesByPurposeAddress(purpose, address.trim(), transport).executeAsList()

    /** Switches only the pull protocol; the stored address, token, policy and history stay untouched. */
    /** Advances the pull generation without touching any configuration (re-authorization). */
    fun bumpGeneration(id: Long) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.transaction {
            val current = q.selectRemoteNewsSourceById(id).executeAsOneOrNull() ?: return@transaction
            q.updateRemoteNewsSourceMode(
                current.name, current.base_url, current.api_token, current.enabled, current.transport,
                current.rss_url, current.rss_token, current.api_base_url,
                current.config_generation + 1L, now, id,
            )
        }
    }

    fun setTransport(id: Long, transport: String) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.transaction {
            val current = q.selectRemoteNewsSourceById(id).executeAsOneOrNull() ?: return@transaction
            if (current.transport == transport) return@transaction
            q.updateRemoteNewsSourceMode(
                current.name, current.base_url, current.api_token, current.enabled, transport,
                current.rss_url, current.rss_token, current.api_base_url,
                current.config_generation + 1L, now, id,
            )
        }
    }

    /** The first-import range of an existing source; editing a source keeps its current policy. */
    fun setHistoryPolicy(id: Long, policy: String) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.updateRemoteNewsSourceHistoryPolicy(policy, now, id)
    }

    fun delete(id: Long) = q.deleteRemoteNewsSource(id)


}

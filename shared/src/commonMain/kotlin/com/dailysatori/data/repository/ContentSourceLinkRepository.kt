package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.dailysatori.shared.db.Content_source_link
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.Clock

/** Which of the two persisted subscriptions is the one currently pulling content. */
enum class ContentSourceLinkSide(val value: String) {
    EXTERNAL("external"),
    REMOTE("remote");

    companion object {
        fun fromValue(value: String?): ContentSourceLinkSide =
            entries.firstOrNull { it.value == value } ?: REMOTE
    }
}

sealed interface ContentSourceLinkResult {
    data class Linked(val link: Content_source_link) : ContentSourceLinkResult
    data class Rejected(val reason: String) : ContentSourceLinkResult
    data object NotFound : ContentSourceLinkResult
}

/**
 * One logical content source may be served by two persisted subscriptions: an external favorite
 * source (X / GitHub) and a remote news subscription. This repository keeps that association and
 * which side owns the sync. It never rewrites items, cursors or credentials of either side, so the
 * history of both stays intact and only the pull is deduplicated.
 */
class ContentSourceLinkRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries

    fun all(): List<Content_source_link> = q.selectContentSourceLinks().executeAsList()

    fun observeAll(): Flow<List<Content_source_link>> =
        q.selectContentSourceLinks().asFlow().mapToList(Dispatchers.IO)

    /**
     * The only view of a link that display and background suppression may use: both stored sides still
     * exist and are not removed, and the news side is a real news subscription (never a timeline). A
     * legacy or malformed row is simply absent here, so it can neither hide nor silence another source.
     */
    fun validLinks(): List<Content_source_link> = q.selectContentSourceLinks().executeAsList().filter(::isUsable)

    fun validByExternal(externalSourceId: Long): Content_source_link? =
        q.selectContentSourceLinkByExternal(externalSourceId).executeAsOneOrNull()?.takeIf(::isUsable)

    fun validByRemote(remoteSourceId: Long): Content_source_link? =
        q.selectContentSourceLinkByRemote(remoteSourceId).executeAsOneOrNull()?.takeIf(::isUsable)

    private fun isUsable(link: Content_source_link): Boolean {
        val external = q.selectExternalFavoriteSourceById(link.external_source_id).executeAsOneOrNull()
        val remote = q.selectRemoteNewsSourceById(link.remote_source_id).executeAsOneOrNull()
        return external != null && external.removed_at == 0L &&
            remote != null && remote.removed_at == 0L &&
            remote.purpose == com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_NEWS
    }

    fun byExternal(externalSourceId: Long): Content_source_link? =
        q.selectContentSourceLinkByExternal(externalSourceId).executeAsOneOrNull()

    fun byRemote(remoteSourceId: Long): Content_source_link? =
        q.selectContentSourceLinkByRemote(remoteSourceId).executeAsOneOrNull()

    fun getById(id: Long): Content_source_link? = all().firstOrNull { it.id == id }

    /**
     * Idempotent association. The same pair returns the stored link untouched; a pair that would
     * leave either side with two logical sources is rejected instead of silently detaching one.
     */
    fun link(
        externalSourceId: Long,
        remoteSourceId: Long,
        activeSide: ContentSourceLinkSide = ContentSourceLinkSide.REMOTE,
        now: Long = Clock.System.now().toEpochMilliseconds(),
    ): ContentSourceLinkResult = q.transactionWithResult {
        val external = q.selectExternalFavoriteSourceById(externalSourceId).executeAsOneOrNull()
        val remote = q.selectRemoteNewsSourceById(remoteSourceId).executeAsOneOrNull()
        // A timeline is its own personal source: it can never be folded into an account's bookmarks.
        // A removed or missing side cannot be linked either, so a stale row never hides a live source.
        when {
            external == null || external.removed_at != 0L ->
                return@transactionWithResult ContentSourceLinkResult.Rejected("该收藏来源不存在或已删除")
            remote == null || remote.removed_at != 0L ->
                return@transactionWithResult ContentSourceLinkResult.Rejected("该新闻来源不存在或已删除")
            remote.purpose != com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_NEWS ->
                return@transactionWithResult ContentSourceLinkResult.Rejected("时间轴是独立来源，不能与收藏关联")
        }
        val existingExternal = q.selectContentSourceLinkByExternal(externalSourceId).executeAsOneOrNull()
        val existingRemote = q.selectContentSourceLinkByRemote(remoteSourceId).executeAsOneOrNull()
        when {
            existingExternal != null && existingRemote != null && existingExternal.id == existingRemote.id ->
                ContentSourceLinkResult.Linked(existingExternal)
            existingExternal != null -> ContentSourceLinkResult.Rejected("该收藏来源已关联到另一个新闻来源")
            existingRemote != null -> ContentSourceLinkResult.Rejected("该新闻来源已关联到另一个收藏账号")
            else -> {
                q.insertContentSourceLink(externalSourceId, remoteSourceId, activeSide.value, now, now)
                val created = q.selectContentSourceLinkByExternal(externalSourceId).executeAsOneOrNull()
                    ?: return@transactionWithResult ContentSourceLinkResult.Rejected("内容来源关联未保存")
                ContentSourceLinkResult.Linked(created)
            }
        }
    }

    fun setActiveSide(
        linkId: Long,
        side: ContentSourceLinkSide,
        now: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        q.updateContentSourceLinkActiveSide(side.value, now, linkId)
    }

    fun unlink(linkId: Long) = q.deleteContentSourceLink(linkId)

    /** Item counts and URL evidence used to decide whether a link can be proven from history. */
    fun remoteUrls(remoteSourceId: Long): List<String> =
        q.selectRemoteArticleUrlsBySource(remoteSourceId).executeAsList().filterNotNull()

    fun externalCanonicalUrls(provider: String): List<Pair<Long, String>> =
        q.selectExternalFavoriteCanonicalUrlsByProvider(provider).executeAsList()
            .map { row -> (row.source_id ?: 0L) to row.canonical_url.orEmpty() }
}

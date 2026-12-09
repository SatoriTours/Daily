package com.dailysatori.service.contentsource

import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ContentSourceLinkResult
import com.dailysatori.data.repository.ContentSourceLinkSide
import kotlinx.datetime.Clock

/**
 * Owns the association between the two persisted subscriptions of one logical source and which of
 * them is allowed to pull. Nothing here touches items, cursors, credentials or settings.
 */
class ContentSourceLinkService(
    private val links: ContentSourceLinkRepository,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {

    /**
     * The linked news subscription is the current transport, so the external sync must not run. Only a
     * link whose both sides are live and whose news side is a real subscription may suppress anything.
     */
    fun suppressesExternalSync(externalSourceId: Long): Boolean =
        links.validByExternal(externalSourceId)?.active_side == ContentSourceLinkSide.REMOTE.value

    /** The linked external account is the current transport, so the news sync must not run. */
    fun suppressesRemoteSync(remoteSourceId: Long): Boolean =
        links.validByRemote(remoteSourceId)?.active_side == ContentSourceLinkSide.EXTERNAL.value

    fun suppressedReasonExternal(externalSourceId: Long): String? =
        if (suppressesExternalSync(externalSourceId)) "同一内容来源已由关联的新闻来源同步，当前接入不会重复拉取" else null

    fun suppressedReasonRemote(remoteSourceId: Long): String? =
        if (suppressesRemoteSync(remoteSourceId)) "同一内容来源已由关联的收藏账号同步，当前接入不会重复拉取" else null

    fun link(
        externalSourceId: Long,
        remoteSourceId: Long,
        activeSide: ContentSourceLinkSide,
    ): ContentSourceLinkResult = links.link(externalSourceId, remoteSourceId, activeSide, now())

    fun unlink(linkId: Long) = links.unlink(linkId)

    fun setActiveSide(linkId: Long, side: ContentSourceLinkSide) = links.setActiveSide(linkId, side, now())

    fun activeSide(linkId: Long): ContentSourceLinkSide? =
        links.getById(linkId)?.let { ContentSourceLinkSide.fromValue(it.active_side) }
}

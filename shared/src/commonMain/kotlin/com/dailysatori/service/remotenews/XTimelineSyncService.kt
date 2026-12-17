package com.dailysatori.service.remotenews

import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.XTimelineCredentialRepository
import com.dailysatori.service.contentsource.ContentSourceOwnershipGate
import com.dailysatori.service.contentsource.SyncOwnership
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What the run really achieved; the task decides by this, never by "some page was read". */
enum class XTimelineSyncStatus { COMPLETED, PARTIAL, RETRYABLE, AUTH_REQUIRED, CONFIGURATION, STALE }

data class XTimelineSyncResult(
    /** Completed: every new post of the window was stored. Partial: a bounded continuation remains. */
    val status: XTimelineSyncStatus,
    val inserted: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
    val failures: List<String> = emptyList(),
    val entryRead: Boolean = false,
    val transient: Boolean = false,
    /** A bounded continuation exists and the stored position really moved this round. */
    val cursorAdvanced: Boolean = false,
    val message: String? = null,
)

/**
 * Pulls the authorized user's following timeline into the subscription's own articles.
 *
 * Incremental state is a confirmed high-water mark plus, when a run was suspended by its page budget, the
 * API's opaque next_token of this configuration. Requests ask only for posts newer than the mark
 * (`since_id`), so a later run never walks the whole history again and overlapping pages cannot make the
 * walk stop early. The mark advances only after every page of the window was stored without a failure.
 */
class XTimelineSyncService(
    private val sources: RemoteNewsSourceRepository,
    private val credentials: XTimelineCredentialRepository,
    private val articleSync: RemoteArticleSyncService,
    private val client: XTimelineClient,
    private val ownership: ContentSourceOwnershipGate,
    /** Optional single safe refresh of this source's own token; never another source's credential. */
    private val refresher: XTimelineTokenRefresher? = null,
) {
    suspend fun sync(
        sourceId: Long,
        sourceDate: String,
        now: Long,
        owner: SyncOwnership,
        maxPages: Int = 3,
    ): XTimelineSyncResult {
        val credential = credentials.get(sourceId)
            ?: return XTimelineSyncResult(
            status = XTimelineSyncStatus.AUTH_REQUIRED,failures = listOf("X 时间轴尚未授权"), message = "X 时间轴尚未授权")
        val token = accessToken(credential.auth_json)
            ?: return XTimelineSyncResult(
            status = XTimelineSyncStatus.AUTH_REQUIRED,
                failures = listOf("X 时间轴授权已失效，请重新授权"), message = "X 时间轴授权已失效，请重新授权",
            )
        var accessToken = token
        var refreshed = false
        val previous = decodeState(credential.cursor)
        var nextToken = previous.nextToken
        var highWater = previous.highWater
        var pendingHigh = previous.pendingHigh
        var anyMoved = false
        var inserted = 0
        var updated = 0
        var skipped = 0
        val failures = mutableListOf<String>()
        repeat(maxPages.coerceAtLeast(1)) { index ->
            // No further request once this run no longer owns the source configuration.
            if (!ownership.isCurrent(owner)) throw SyncOwnership.Lost("x.timeline.request")
            val page = try {
                try {
                    client.fetchPage(credential.account_id, accessToken, nextToken, sinceId = highWater)
                } catch (expired: XTimelineHttpException) {
                    // Only an expired access token (401) is refreshed, once per run, with this source's own
                    // refresh token; 403/429/network failures already carry their own handling below.
                    if (expired.status != 401 || refreshed) throw expired
                    // Re-check the owner and that this row still holds the credential this run read before
                    // spending a refresh: a re-authorization that already committed wins.
                    if (!ownership.isCurrent(owner)) throw SyncOwnership.Lost("x.timeline.refresh")
                    val currentBeforeRefresh = credentials.get(sourceId)
                    if (currentBeforeRefresh == null || currentBeforeRefresh.auth_json != credential.auth_json) {
                        return XTimelineSyncResult(
            status = XTimelineSyncStatus.STALE,
                            failures = listOf("来源已更新，本轮未写入"), message = "来源已更新，本轮未写入",
                        )
                    }
                    val refreshToken = refreshToken(credential.auth_json) ?: throw expired
                    val clientId = clientId(credential.auth_json)
                    val renewal = refresher?.refresh(refreshToken, clientId) ?: throw expired
                    when (renewal) {
                        XTimelineRefreshResult.Revoked -> return XTimelineSyncResult(
            status = XTimelineSyncStatus.AUTH_REQUIRED,
                            failures = listOf("X 时间轴授权已失效，请重新授权"),
                            message = "X 时间轴授权已失效，请重新授权",
                        )
                        XTimelineRefreshResult.Transient -> return XTimelineSyncResult(
            status = XTimelineSyncStatus.RETRYABLE,
                            failures = listOf("X 时间轴授权续期暂时失败，稍后重试"),
                            message = "X 时间轴授权续期暂时失败，稍后重试", transient = true,
                        )
                        XTimelineRefreshResult.ConfigurationError -> return XTimelineSyncResult(
            status = XTimelineSyncStatus.CONFIGURATION,
                            failures = listOf("X OAuth Client ID 未配置或不正确，请在时间轴页更正后重新授权"),
                            message = "X OAuth Client ID 未配置或不正确，请在时间轴页更正后重新授权",
                        )
                        is XTimelineRefreshResult.Success -> Unit
                    }
                    val renewed = (renewal as XTimelineRefreshResult.Success).tokens
                    refreshed = true
                    // The write reports whether it was accepted: a credential that was replaced meanwhile
                    // wins, and the rejected refresh must never be used for another request.
                    val accepted = ownership.write(owner, "x.timeline.refresh") {
                        val current = credentials.get(sourceId)
                        if (current != null && current.auth_json == credential.auth_json) {
                            credentials.save(
                                remoteSourceId = sourceId,
                                accountId = current.account_id,
                                accountName = current.account_name,
                                authJson = renewed.mergeInto(current.auth_json),
                                cursor = current.cursor,
                            )
                            true
                        } else {
                            false
                        }
                    }
                    if (!accepted) {
                        return XTimelineSyncResult(
                            status = XTimelineSyncStatus.STALE,
                            failures = emptyList(),
                            message = "来源凭据已更新，本轮停止",
                        )
                    }
                    accessToken = renewed.accessToken
                    client.fetchPage(credential.account_id, accessToken, nextToken, sinceId = highWater)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: XTimelineHttpException) {
                // A failed page keeps the confirmed mark and the stored continuation for this source.
                return XTimelineSyncResult(
                    status = when (error.status) {
                        429 -> XTimelineSyncStatus.RETRYABLE
                        401, 403 -> XTimelineSyncStatus.AUTH_REQUIRED
                        else -> XTimelineSyncStatus.RETRYABLE
                    },
                    inserted = inserted, updated = updated, skipped = skipped,
                    failures = failures + error.message.orEmpty(),
                    entryRead = index > 0,
                    transient = error.status == 429 || error.status in 500..599,
                    message = error.message,
                )
            }
            val stored = articleSync.syncSourceArticles(
                remoteSourceId = sourceId,
                sourceDate = sourceDate,
                articles = page.items,
                now = now,
                owner = owner,
                enqueueAi = true,
            )
            inserted += stored.inserted
            updated += stored.updated
            skipped += stored.skipped
            failures += stored.failures
            if (stored.failures.isEmpty()) {
                pendingHigh = maxOf(pendingHigh, highWater, page.items.maxOfOrNull { it.id } ?: 0L)
            }
            // A page that returns the token it was asked with made no progress: stop instead of yielding
            // forever, and never advance the stored continuation.
            val moved = page.nextToken != nextToken
            if (moved) anyMoved = true
            if (!moved && page.nextToken != null && stored.failures.isEmpty()) {
                return XTimelineSyncResult(
                    status = XTimelineSyncStatus.RETRYABLE,
                    inserted = inserted, updated = updated, skipped = skipped,
                    failures = listOf("分页位置未前进，已停止本轮"), entryRead = true, transient = true,
                    message = "分页位置未前进，已停止本轮",
                )
            }
            val finished = stored.failures.isEmpty() && page.nextToken == null
            // The cursor only advances for the same configuration; a stale owner writes nothing.
            ownership.write(owner, "x.timeline.cursor") {
                credentials.updateCursor(
                    sourceId,
                    encodeState(
                        nextToken = if (stored.failures.isEmpty()) page.nextToken else nextToken,
                        highWater = if (finished) maxOf(highWater, pendingHigh) else highWater,
                        pendingHigh = if (finished) 0L else pendingHigh,
                    ),
                )
            }
            if (stored.failures.isNotEmpty()) {
                return XTimelineSyncResult(
                    status = XTimelineSyncStatus.RETRYABLE,
                    inserted = inserted, updated = updated, skipped = skipped,
                    failures = failures, entryRead = true, transient = true,
                    message = "部分文章未保存，下次从同一位置重试",
                )
            }
            nextToken = page.nextToken
            if (finished) {
                return XTimelineSyncResult(
                    status = XTimelineSyncStatus.COMPLETED,
                    inserted = inserted, updated = updated, skipped = skipped,
                    failures = failures, entryRead = true,
                )
            }
        }
        return XTimelineSyncResult(
            status = XTimelineSyncStatus.PARTIAL,
            cursorAdvanced = anyMoved,
            inserted = inserted, updated = updated, skipped = skipped,
            failures = failures, entryRead = true, message = "本轮已读到分页上限，稍后继续",
        )
    }

    fun hasPendingContinuation(sourceId: Long): Boolean =
        credentials.get(sourceId)?.cursor?.let(::decodeState)
            ?.let { it.nextToken != null || it.pendingHigh > 0L } == true

    private fun clientId(authJson: String): String = runCatching {
        Json.parseToJsonElement(authJson).jsonObject["client_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }.getOrDefault("")

    private fun refreshToken(authJson: String): String? = runCatching {
        Json.parseToJsonElement(authJson).jsonObject["refresh_token"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Replace only the token pair: the bound client id and other authorization metadata stay. */
    private fun XTimelineTokens.mergeInto(existing: String): String =
        kotlinx.serialization.json.buildJsonObject {
            runCatching { Json.parseToJsonElement(existing).jsonObject }.getOrNull()?.forEach { (key, value) -> put(key, value) }
            put("access_token", kotlinx.serialization.json.JsonPrimitive(accessToken))
            put("refresh_token", kotlinx.serialization.json.JsonPrimitive(refreshToken))
        }.toString()

    private fun XTimelineTokens.authJson(): String =
        kotlinx.serialization.json.buildJsonObject {
            put("access_token", kotlinx.serialization.json.JsonPrimitive(accessToken))
            put("refresh_token", kotlinx.serialization.json.JsonPrimitive(refreshToken))
        }.toString()

    private fun accessToken(authJson: String): String? = runCatching {
        Json.parseToJsonElement(authJson).jsonObject["access_token"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private class State(val nextToken: String?, val highWater: Long, val pendingHigh: Long)

    private fun decodeState(cursor: String): State = runCatching {
        val root = Json.parseToJsonElement(cursor).jsonObject
        State(
            nextToken = root["next"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            highWater = root["high"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            pendingHigh = root["pending"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
        )
    }.getOrDefault(State(null, 0L, 0L))

    private fun encodeState(nextToken: String?, highWater: Long, pendingHigh: Long): String = buildString {
        append("{\"high\":").append(highWater)
        if (pendingHigh > 0L) append(",\"pending\":").append(pendingHigh)
        if (nextToken != null) append(",\"next\":\"").append(nextToken).append("\"")
        append("}")
    }
}

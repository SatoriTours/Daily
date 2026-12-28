package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.core.worker.externalFavoriteSyncUniqueKey
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.XFavoritesRssErrorCode
import com.dailysatori.shared.db.Async_task
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/** Queue state of the account's current run, as far as this page is allowed to say anything about it. */
enum class XFavoritesSyncStatus {
    QUEUED,
    RUNNING,
    RETRYING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    UNKNOWN,
    ;

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == RETRYING
}

/**
 * Trusted, structured state of one queue row. It deliberately carries no stored message, error text or
 * preview/result JSON: only statuses, counts and a whitelisted failure code cross into the UI.
 */
data class XFavoritesSyncSnapshot(
    val taskId: Long,
    val createdAt: Long,
    /** When the run finished; null while it is still in flight. */
    val finishedAt: Long? = null,
    val status: XFavoritesSyncStatus,
    /** App-generated phase token; null when the checkpoint did not carry one. */
    val phase: String?,
    /** Counts are null when unknown: a missing field must never read as a trusted zero. */
    val pagesSeen: Int?,
    val maxPages: Int,
    val pagesUnbounded: Boolean,
    val itemsSeen: Int?,
    val addedItems: Int?,
    val existingItems: Int?,
    val historyComplete: Boolean,
    val latestComplete: Boolean,
    /** Trusted queue code only; the stored human message is never read here. */
    val failureCode: String = "",
)

/**
 * The queue rows of one account. The repository read covers the account's whole key set in one query, so
 * the page always receives one snapshot of the present instead of merging separately observed history.
 */
interface XFavoritesSyncStatuses {
    fun observe(sourceId: Long): Flow<XFavoritesSyncSnapshot?>
}

class AsyncTaskXFavoritesSyncStatuses(
    private val tasks: AsyncTaskRepository,
) : XFavoritesSyncStatuses {
    override fun observe(sourceId: Long): Flow<XFavoritesSyncSnapshot?> =
        tasks.observeByUniqueKeys(xFavoritesSyncObservedKeys(sourceId)).map(::xFavoritesSyncCurrentSnapshot)
}

/** Every queue key this page watches for one account, manual and automatic, across all run modes. */
internal fun xFavoritesSyncObservedKeys(sourceId: Long): Collection<String> =
    X_FAVORITES_SYNC_OBSERVED_MODES.flatMap { mode ->
        listOf(false, true).map { automatic ->
            externalFavoriteSyncUniqueKey(sourceId, mode.name, automatic)
        }
    }

/**
 * The account's current run: any genuinely in-flight row outranks every finished one, and only when
 * nothing is in flight does the most recent finished outcome show. Ties break by id, so the same rows
 * always produce the same answer without remembering earlier winners.
 */
internal fun xFavoritesSyncCurrentSnapshot(rows: List<Async_task>): XFavoritesSyncSnapshot? =
    xFavoritesSyncSelectSnapshot(rows.mapNotNull(::xFavoritesSyncSnapshotOf))

/**
 * Any real in-flight row outranks every finished one; only when nothing is in flight does the most
 * recently finished outcome show. Ties break by task id, so the same rows always give the same answer.
 */
internal fun xFavoritesSyncSelectSnapshot(
    candidates: List<XFavoritesSyncSnapshot>,
): XFavoritesSyncSnapshot? {
    val inFlight = candidates.filter { it.status.isActive }
    if (inFlight.isNotEmpty()) {
        return inFlight.maxWithOrNull(compareBy({ it.createdAt }, { it.taskId }))
    }
    return candidates.maxWithOrNull(
        compareBy({ it.finishedAt ?: it.createdAt }, { it.taskId }),
    )
}

private fun xFavoritesSyncSnapshotOf(row: Async_task): XFavoritesSyncSnapshot? {
    val status = when (row.status) {
        "queued" -> XFavoritesSyncStatus.QUEUED
        "running" -> XFavoritesSyncStatus.RUNNING
        "retrying" -> XFavoritesSyncStatus.RETRYING
        "succeeded" -> XFavoritesSyncStatus.SUCCEEDED
        "failed" -> XFavoritesSyncStatus.FAILED
        "cancelled" -> XFavoritesSyncStatus.CANCELLED
        else -> XFavoritesSyncStatus.UNKNOWN
    }
    // One parse of the producer's checkpoint; every field below is read by type from that object.
    val checkpoint = xFavoritesSyncCheckpoint(row.checkpoint_json)
    val progressCurrent = row.progress_current.toInt()
    return XFavoritesSyncSnapshot(
        taskId = row.id,
        createdAt = row.created_at,
        finishedAt = row.finished_at,
        status = status,
        phase = checkpoint?.xFavoritesSyncText("phase"),
        // The queue's own page counter is a real value only once it advanced; zero means "not reported".
        pagesSeen = checkpoint?.xFavoritesSyncCount("pagesSeen") ?: progressCurrent.takeIf { it > 0 },
        maxPages = row.progress_total.toInt().coerceAtLeast(1),
        pagesUnbounded = checkpoint?.xFavoritesSyncFlag("unbounded") ?: (row.progress_total <= 0L),
        itemsSeen = checkpoint?.xFavoritesSyncCount("itemsSeen"),
        addedItems = checkpoint?.xFavoritesSyncCount("addedItems"),
        existingItems = checkpoint?.xFavoritesSyncCount("existingItems"),
        historyComplete = checkpoint?.xFavoritesSyncFlag("historyComplete") == true,
        latestComplete = checkpoint?.xFavoritesSyncFlag("latestComplete") == true,
        failureCode = row.last_error_code,
    )
}

/** Parsed once; anything that is not a JSON object simply means "the checkpoint carries no facts". */
private fun xFavoritesSyncCheckpoint(json: String): JsonObject? =
    runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull()

/** Whitelisted, type-checked reads: text stays text, counts stay non-negative numbers, flags stay booleans. */
private fun JsonObject.xFavoritesSyncText(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.xFavoritesSyncCount(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it >= 0 }

private fun JsonObject.xFavoritesSyncFlag(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

/** Where the current run stands. Only our own phase tokens are turned into words. */
internal fun xFavoritesSyncProgressTitle(snapshot: XFavoritesSyncSnapshot): String = when {
    snapshot.status == XFavoritesSyncStatus.RETRYING -> "等待重试"
    snapshot.status == XFavoritesSyncStatus.QUEUED -> "等待同步"
    snapshot.phase == "queued" -> "准备同步收藏"
    snapshot.phase == "backfill" -> "正在补全较早收藏"
    snapshot.phase == "import" -> "正在导入收藏文章"
    snapshot.phase == "repair" -> "正在修复收藏文章"
    snapshot.phase == "organize" -> "正在整理收藏内容"
    snapshot.phase == "complete" -> "正在完成同步"
    else -> "正在同步最新收藏"
}

/** Trusted page/count line; unknown numbers are left out instead of shown as zero. */
internal fun xFavoritesSyncPageText(snapshot: XFavoritesSyncSnapshot): String = when {
    snapshot.status == XFavoritesSyncStatus.QUEUED -> "排队中，等待开始读取"
    snapshot.phase == "import" || snapshot.phase == "repair" || snapshot.phase == "organize" ->
        listOfNotNull(
            snapshot.pagesSeen?.let { "已读取 $it 页" },
            snapshot.itemsSeen?.let { "$it 条" },
        ).takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: "正在处理收藏条目"
    snapshot.phase == "complete" -> "读取完成"
    snapshot.pagesUnbounded -> snapshot.pagesSeen?.let { "本次已读取 $it 页 · 按订阅声明继续" }
        ?: "按订阅声明继续读取"
    else -> snapshot.pagesSeen?.let { "本次已读取 $it 页，上限 ${snapshot.maxPages.coerceAtLeast(1)} 页" }
        ?: "正在读取收藏"
}

/** Outcome of a finished run, built from trusted counts and codes only. */
internal fun xFavoritesSyncResultText(
    snapshot: XFavoritesSyncSnapshot,
    state: XFavoritesRssSettingsState,
    translate: ((String) -> String)?,
): String? = when (snapshot.status) {
    XFavoritesSyncStatus.SUCCEEDED -> {
        val head = when {
            snapshot.latestComplete -> "最新收藏已检查"
            snapshot.historyComplete -> "历史补全完成"
            else -> "本批次完成，进度已保存"
        }
        listOfNotNull(
            head,
            snapshot.addedItems?.let { "新增 $it 条" },
            snapshot.existingItems?.let { "已存在 $it 条" },
        ).joinToString(" · ")
    }
    XFavoritesSyncStatus.FAILED -> {
        val code = if (snapshot.failureCode == "auth_failed" && state.rssEntryNeedsCredentials) {
            "rss_auth_failed"
        } else {
            snapshot.failureCode
        }
        xFavoritesSyncFailureText(code, isRss = state.isAlreadyRss || !state.isSourceLoaded, translate = translate)
    }
    XFavoritesSyncStatus.CANCELLED -> "已取消本次同步，已同步的内容已保留"
    else -> null
}

/** Only app-owned copy is shown for the queue's failure code. */
internal fun xFavoritesSyncFailureText(
    code: String,
    isRss: Boolean,
    translate: ((String) -> String)? = null,
): String = when (code) {
    "rss_required" -> "同步需要先配置 X 收藏订阅地址"
    "rss_auth_failed" -> if (isRss) translate?.invoke("content_sources.x_rss_entry_access_denied")
        ?: actionableErrorMessage(XFavoritesRssErrorCode.auth_failed) else X_SYNC_FAILURE_TEXT
    "rss_page_access_denied" -> if (isRss) translate?.invoke("content_sources.x_rss_page_access_denied")
        ?: "RSS 后续页面拒绝访问，已同步的收藏和同步进度已保留" else X_SYNC_FAILURE_TEXT
    "auth_failed" -> if (isRss) X_SYNC_FAILURE_TEXT else "X 授权已失效，请重新授权后再同步"
    "rate_limited" -> "X 请求达到限流，请稍后重试"
    "invalid_source",
    "invalid_payload",
    "invalid_mode",
    -> "同步任务参数无效，请重新添加该来源"
    else -> X_SYNC_FAILURE_TEXT
}

private const val X_SYNC_FAILURE_TEXT = "同步失败，请稍后重试"

private val X_FAVORITES_SYNC_OBSERVED_MODES = listOf(
    FavoriteSyncMode.sync,
    FavoriteSyncMode.recent,
    FavoriteSyncMode.history,
    FavoriteSyncMode.full_rescan,
    FavoriteSyncMode.retry_failed,
)

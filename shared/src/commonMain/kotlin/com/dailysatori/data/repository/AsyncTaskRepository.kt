package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import com.dailysatori.service.asynctask.AsyncTaskOverview
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.dailysatori.service.asynctask.AsyncTaskFilter
import com.dailysatori.service.asynctask.AsyncTaskListItem
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.asynctask.asyncTaskMaxAttempts
import com.dailysatori.shared.db.Async_task
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.Clock
import kotlinx.serialization.json.*

data class AsyncTaskEnqueueRequest(
    val type: String,
    val payloadJson: String,
    val uniqueKey: String? = null,
    val maxAttempts: Long = 5,
    val priority: Long = 0,
)

data class AsyncTaskBatchEnqueueResult(
    val batchId: Long?,
    val taskIds: List<Long>,
)

data class AsyncTaskFamilyEnqueueResult(
    val taskId: Long,
    val created: Boolean,
    val predecessorId: Long? = null,
    val wake: Boolean = created,
    val predecessorCreated: Boolean = false,
)

sealed interface RemoteBatchSourceAdmission {
    data object Owned : RemoteBatchSourceAdmission
    data object Completed : RemoteBatchSourceAdmission
    data object Busy : RemoteBatchSourceAdmission
}

data class AsyncTaskCenterPage(
    val tasks: List<AsyncTaskListItem>,
    val loadedCount: Int,
    val requestedLimit: Int,
) {
    val hasMore: Boolean get() = loadedCount >= requestedLimit
}

data class AsyncTaskCancellationTarget(val id: Long, val type: String, val status: String)

data class AsyncTaskCancellationSnapshot(
    val tasks: List<AsyncTaskCancellationTarget>,
    val articleAiWakeRevision: Long,
)

const val REDUNDANT_ARTICLE_AI_WAKEUP = "redundant_article_ai_wakeup"
private const val NEWS_SYNC_GRACE_MS = 5 * 60_000L
private const val REMOTE_SOURCE_KEY = "remote_article_sync:source:"
private val claimableStatuses = setOf(AsyncTaskStatus.queued.name, AsyncTaskStatus.retrying.name)

fun articleSaveKey(url: String): String = "save_article:" + url.trim().trimEnd('/')

class AsyncTaskRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries
    private val articleAi get() = ArticleAiRepository(db, SettingRepository(db))
    private val articleAiWakeRevision get() = SettingRepository(db).get(ARTICLE_AI_WAKE_REVISION)?.toLongOrNull() ?: 0L

    fun linkSequentialTasks(taskIds: List<Long>) = q.transaction {
        require(taskIds.distinct().size == taskIds.size) { "Sequential tasks must be distinct" }
        taskIds.zipWithNext().forEach { (previous, next) ->
            val task = getById(next) ?: return@forEach
            val payload = Json.parseToJsonElement(task.payload_json).jsonObject
            // A reused task retains its original predecessor.
            if ("_afterTaskId" in payload) return@forEach
            q.updateAsyncTaskDependencyPayload(
                JsonObject(payload + ("_afterTaskId" to JsonPrimitive(previous))).toString(), next,
            )
        }
    }

    fun waitingForPredecessor(taskId: Long, nowMs: Long = Clock.System.now().toEpochMilliseconds()): Boolean {
        val task = getById(taskId) ?: return false
        val predecessor = predecessorOf(task) ?: return false
        if (predecessor.status !in activeStatuses) return false
        return !isNewsSyncDependency(task, predecessor) || waitsForInitialNewsSync(task, predecessor, nowMs)
    }

    /** Only scheduled news has a soft prerequisite. A normal task chain still waits until terminal. */
    fun newsSyncWaitDeadline(task: Async_task, nowMs: Long): Long? {
        if (task.type != "remote_news_fetch") return null
        val predecessor = predecessorOf(task) ?: return null
        return (task.created_at + NEWS_SYNC_GRACE_MS).takeIf {
            isNewsSyncDependency(task, predecessor) && predecessor.status in activeStatuses &&
                waitsForInitialNewsSync(task, predecessor, nowMs)
        }
    }

    private fun predecessorOf(task: Async_task): Async_task? =
        predecessorIdFromPayload(task.payload_json)?.let(::getById)

    private fun isNewsSyncDependency(task: Async_task, predecessor: Async_task): Boolean =
        task.type == "remote_news_fetch" && predecessor.type == "remote_article_sync"

    private fun waitsForInitialNewsSync(task: Async_task, predecessor: Async_task, nowMs: Long): Boolean =
        predecessor.attempt_count == 0L && predecessor.run_after_ms == null &&
            nowMs < task.created_at + NEWS_SYNC_GRACE_MS

    /** Running tasks of one type; read-only inspection for diagnostics and lifecycle checks. */
    fun runningTasksOfType(type: String, limit: Long): List<Async_task> =
        q.selectRunningAsyncTasksByType(type).executeAsList().take(limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())

    /** Statuses in which a task may still be claimed or woken. */
    fun activeStatusNames(): Set<String> = activeStatuses

    /** Tasks still waiting on [taskId] as their predecessor; the wake-up target of a terminal transition. */
    fun successorIdsOf(taskId: Long): List<Long> {
        // Strict token boundary: predecessor 14 must never match a task waiting on 149.
        val prefix = "\"_afterTaskId\":" + taskId
        val separated = q.selectWaitingAsyncTasksByPredecessor(prefix + ",").executeAsList() +
            q.selectWaitingAsyncTasksByPredecessor(prefix + "}").executeAsList()
        return separated.map { it.id }.distinct()
    }

    fun dueSuccessorsOf(ownerIds: Set<Long>, nowMs: Long): List<Pair<Long, Async_task>> =
        q.selectDueAsyncTaskDependencyCandidates(nowMs).executeAsList().mapNotNull { task ->
            predecessorIdFromPayload(task.payload_json)?.takeIf { it in ownerIds }?.let { it to task }
        }

    /** Durable predecessor identity recorded in the payload; null when the task has none. */
    fun predecessorIdOf(taskId: Long): Long? = getById(taskId)?.payload_json?.let(::predecessorIdFromPayload)

    private fun predecessorIdFromPayload(payload: String): Long? = runCatching {
        Json.parseToJsonElement(payload).jsonObject["_afterTaskId"]?.jsonPrimitive?.longOrNull
    }.getOrNull()

    /** The running owner or earlier due task preventing a serial claim. */
    fun serialClaimBlocker(taskId: Long, nowMs: Long = Clock.System.now().toEpochMilliseconds()): Long? {
        val task = getById(taskId) ?: return null
        if (task.type == "assistant_turn") return assistantSessionBlocker(taskId)
            ?: runningTasksOfType(task.type, ASSISTANT_SLOTS).takeIf { it.size >= ASSISTANT_SLOTS }?.first()?.id
        return q.selectSerialClaimBlocker(
            task_type = task.type,
            candidate_id = taskId,
            runnable_at = nowMs,
            candidate_priority = task.priority,
            candidate_created_at = task.created_at,
        ).executeAsOneOrNull()
    }

    fun assistantSessionBlocker(taskId: Long): Long? = q.selectAssistantSessionBlocker(taskId).executeAsOneOrNull()

    fun assistantHeads(nowMs: Long): List<Async_task> {
        val available = ASSISTANT_SLOTS - runningTasksOfType("assistant_turn", ASSISTANT_SLOTS).size
        return if (available <= 0) emptyList() else q.selectAssistantHeads(nowMs, available).executeAsList()
    }

    /**
     * Retires pending tasks the caller has explicitly identified as superseded. Callers must judge
     * "older" from a durable request identity, never from execution time, so a re-entrant request
     * cannot retire newer work. Query and writes share one transaction.
     */
    fun failSupersededPendingTasks(
        type: String,
        code: String,
        message: String,
        isSuperseded: (Async_task) -> Boolean,
    ): Int = q.transactionWithResult {
        val now = Clock.System.now().toEpochMilliseconds()
        val superseded = q.selectPendingAsyncTasksByType(type, Long.MAX_VALUE).executeAsList().filter(isSuperseded)
        superseded.forEach { task ->
            q.failPendingAsyncTask(
                status = AsyncTaskStatus.failed.name,
                finished_at = now,
                last_error_code = code,
                last_error_message = message,
                updated_at = now,
                id = task.id,
            )
        }
        superseded.size
    }

    /**
     * Cancels running tasks the caller identified as superseded and clears their lease, which is the
     * ownership signal the runner checks: the old execution stops reporting and cannot persist.
     */
    fun cancelSupersededRunningTasks(
        type: String,
        code: String,
        message: String,
        isSuperseded: (Async_task) -> Boolean,
    ): List<Long> = q.transactionWithResult {
        val now = Clock.System.now().toEpochMilliseconds()
        val superseded = q.selectRunningAsyncTasksByType(type).executeAsList().filter(isSuperseded)
        superseded.forEach { task ->
            q.cancelSupersededRunningTask(
                status = AsyncTaskStatus.cancelled.name,
                finished_at = now,
                last_error_code = code,
                last_error_message = message,
                updated_at = now,
                id = task.id,
            )
        }
        superseded.map { it.id }
    }

    fun enqueue(
        type: String,
        payloadJson: String,
        uniqueKey: String? = null,
        batchId: Long? = null,
        maxAttempts: Long = 5,
        priority: Long = 0,
    ): Long = enqueueWithResult(type, payloadJson, uniqueKey, batchId, maxAttempts, priority).taskId

    fun enqueueWithResult(
        type: String,
        payloadJson: String,
        uniqueKey: String? = null,
        batchId: Long? = null,
        maxAttempts: Long = 5,
        priority: Long = 0,
    ): AsyncTaskFamilyEnqueueResult = q.transactionWithResult {
        insertTask(type, payloadJson, uniqueKey, batchId, maxAttempts, priority)
    }

    fun enqueueArticleAiWakeup(): Long = q.transactionWithResult {
        val reused = compactArticleAiWakeups()
        if (reused != null) {
            // Cancel previews must not cancel a shared wake that accepted a newer request.
            SettingRepository(db).upsert(ARTICLE_AI_WAKE_REVISION, (articleAiWakeRevision + 1).toString())
            reused
        } else insertTask(AsyncTaskType.article_ai.name, "{}", null, null, 5, 0).taskId
    }

    fun reconcileArticleAiWakeups() = q.transaction {
        compactArticleAiWakeups()
        q.failExhaustedArticleAiWakeups(Clock.System.now().toEpochMilliseconds())
        pauseArticleAiIfStranded("wake_unavailable", onlyWithQueuedJobs = true)
    }

    internal fun hasUsableArticleAiWakeup() = q.hasUsableArticleAiWakeup().executeAsOne()

    private fun pauseArticleAiIfStranded(reason: String, onlyWithQueuedJobs: Boolean) {
        if (hasUsableArticleAiWakeup()) return
        val queue = articleAi
        // With no surviving owner, interrupt any in-flight paid request without replaying it.
        queue.recover()
        if (queue.blocked().isNotEmpty() || (onlyWithQueuedJobs && queue.nextTime(allowHistory = false) == null)) return
        queue.block(reason)
    }

    private fun Async_task.isSharedArticleAiWakeup(): Boolean =
        type == AsyncTaskType.article_ai.name && payload_json == "{}" && unique_key == null && batch_id == null

    private fun compactArticleAiWakeups(): Long? {
        // A running wake may be committing its final result; keep a pending follow-up for new jobs.
        val pending = q.selectPendingArticleAiWakeups().executeAsList()
        val retained = pending.firstOrNull() ?: return null
        if (pending.size > 1) {
            q.cancelRedundantArticleAiWakeups(Clock.System.now().toEpochMilliseconds(), retained)
        }
        return retained
    }

    fun activeFamily(type: String, prefix: String): Async_task? =
        q.selectActiveAsyncTaskByUniqueKeyPrefix(type, prefix).executeAsOneOrNull()

    fun enqueueUniqueFamily(
        type: String,
        payloadJson: String,
        uniqueKey: String,
        uniqueKeyPrefix: String,
        maxAttempts: Long = 5,
        priority: Long = 0,
        deliveryId: String? = null,
    ): Long = enqueueUniqueFamilyWithResult(type, payloadJson, uniqueKey, uniqueKeyPrefix, maxAttempts, priority, deliveryId).taskId

    fun enqueueUniqueFamilyWithResult(
        type: String,
        payloadJson: String,
        uniqueKey: String,
        uniqueKeyPrefix: String,
        maxAttempts: Long = 5,
        priority: Long = 0,
        deliveryId: String? = null,
    ): AsyncTaskFamilyEnqueueResult = q.transactionWithResult {
        // An OS one-time request may survive after its task finishes or is cancelled; never bind it again.
        val receipt = deliveryId?.let { "async_task_delivery:$it" }
        val settings = SettingRepository(db)
        receipt?.let { settings.get(it)?.toLongOrNull() }?.let {
            return@transactionWithResult AsyncTaskFamilyEnqueueResult(it, created = false)
        }
        val existing = findActiveTask(type, uniqueKey, payloadJson)
            ?: q.selectActiveAsyncTaskByUniqueKeyPrefix(type, uniqueKeyPrefix).executeAsOneOrNull()
        val result = existing?.let { reuseActiveTask(it, payloadJson, priority) }
            ?: insertTask(type, payloadJson, uniqueKey, null, maxAttempts, priority)
        receipt?.let { settings.upsert(it, result.taskId.toString()) }
        result
    }

    fun enqueueBatch(name: String, requests: List<AsyncTaskEnqueueRequest>): AsyncTaskBatchEnqueueResult =
        q.transactionWithResult {
            val pending = requests.distinctBy { it.uniqueKey ?: Any() }.filter {
                findActiveTask(it.type, it.uniqueKey, it.payloadJson) == null
            }
            if (pending.isEmpty()) return@transactionWithResult AsyncTaskBatchEnqueueResult(null, emptyList())
            val batchId = insertBatch(name, pending.size.toLong())
            val taskIds = pending.mapNotNull { request ->
                insertTask(
                    type = request.type,
                    payloadJson = request.payloadJson,
                    uniqueKey = request.uniqueKey,
                    batchId = batchId,
                    maxAttempts = request.maxAttempts,
                    priority = request.priority,
                ).takeIf { it.created }?.taskId
            }
            db.asyncTaskIngressQueries.setAsyncTaskBatchTotal(taskIds.size.toLong(), batchId)
            AsyncTaskBatchEnqueueResult(batchId = batchId, taskIds = taskIds)
        }

    fun enqueueUniqueFamilyChain(
        request: AsyncTaskEnqueueRequest,
        uniqueKeyPrefix: String,
        predecessor: AsyncTaskEnqueueRequest? = null,
        legacyUniqueKeyPrefix: String? = null,
        reuseTerminal: Boolean = false,
    ): AsyncTaskFamilyEnqueueResult = q.transactionWithResult {
        val uniqueKey = requireNotNull(request.uniqueKey)
        require(uniqueKey.startsWith(uniqueKeyPrefix))
        val existing = findActiveTask(request.type, uniqueKey, request.payloadJson)
            ?: q.selectActiveAsyncTaskByUniqueKeyPrefix(request.type, uniqueKeyPrefix).executeAsOneOrNull()
            ?: legacyUniqueKeyPrefix?.let { q.selectActiveAsyncTaskByUniqueKeyPrefix(request.type, it).executeAsOneOrNull() }
            ?: if (reuseTerminal) {
                q.selectAsyncTaskByUniqueKey(uniqueKey).executeAsOneOrNull()
                    ?: legacyUniqueKeyPrefix?.let {
                        q.selectAsyncTaskByUniqueKey(it + uniqueKey.removePrefix(uniqueKeyPrefix)).executeAsOneOrNull()
                    }
            } else null
        if (existing != null) {
            val predecessorId = predecessorIdFromPayload(existing.payload_json)
            // Reuse the task without changing its payload, retry deadline or dependency.
            AsyncTaskFamilyEnqueueResult(existing.id, created = false, predecessorId = predecessorId)
        } else {
            val dependency = predecessor?.let {
                insertTask(it.type, it.payloadJson, it.uniqueKey, null, it.maxAttempts, it.priority)
            }
            val created = insertTask(request.type, request.payloadJson, request.uniqueKey, null, request.maxAttempts, request.priority)
            val id = created.taskId
            check(created.created)
            if (dependency != null) linkSequentialTasks(listOf(dependency.taskId, id))
            AsyncTaskFamilyEnqueueResult(id, created = true, predecessorId = dependency?.taskId,
                predecessorCreated = dependency?.created == true)
        }
    }

    fun activeArticleSave(url: String): Async_task? =
        q.selectActiveArticleSave(articleSaveKey(url), url.trim().trimEnd('/')).executeAsOneOrNull()

    private fun saveTaskUrl(type: String, uniqueKey: String?): String? =
        uniqueKey?.removePrefix("save_article:")?.takeIf {
            type == "save_article" && (it.startsWith("https://", true) || it.startsWith("http://", true))
        }

    private fun findActiveTask(type: String, uniqueKey: String?, payloadJson: String): Async_task? {
        saveTaskUrl(type, uniqueKey)?.let { activeArticleSave(it)?.let { row -> return row } }
        val sourceId = uniqueKey?.takeIf { type == "remote_article_sync" && it.startsWith(REMOTE_SOURCE_KEY) }
            ?.removePrefix(REMOTE_SOURCE_KEY)?.substringBefore(':')?.toLongOrNull()
        if (sourceId != null && taskMode(payloadJson) != "history") {
            activeRemoteSourceTask(sourceId)?.let { return it }
        }
        return uniqueKey?.let { q.selectAsyncTaskByUniqueKey(it).executeAsOneOrNull() }?.takeIf { it.status in activeStatuses }
    }

    private fun insertTask(
        type: String,
        payloadJson: String,
        uniqueKey: String?,
        batchId: Long?,
        maxAttempts: Long,
        priority: Long,
    ): AsyncTaskFamilyEnqueueResult {
        val now = Clock.System.now().toEpochMilliseconds()
        val saveUrl = saveTaskUrl(type, uniqueKey)
        findActiveTask(type, uniqueKey, payloadJson)?.let { return reuseActiveTask(it, payloadJson, priority) }
        q.insertAsyncTask(
            type = type,
            status = AsyncTaskStatus.queued.name,
            payload_json = payloadJson,
            checkpoint_json = "",
            result_json = "",
            progress_current = 0,
            progress_total = 0,
            progress_message = "",
            attempt_count = 0,
            max_attempts = asyncTaskMaxAttempts(type, maxAttempts),
            priority = priority,
            unique_key = saveUrl?.let(::articleSaveKey) ?: uniqueKey,
            batch_id = batchId,
            run_after_ms = null,
            lease_owner = null,
            lease_until_ms = null,
            started_at = null,
            finished_at = null,
            last_error_code = "",
            last_error_message = "",
            created_at = now,
            updated_at = now,
        )
        return AsyncTaskFamilyEnqueueResult(q.selectLastInsertedAsyncTaskId().executeAsOne(), created = true)
    }

    private fun reuseActiveTask(existing: Async_task, payload: String, priority: Long): AsyncTaskFamilyEnqueueResult {
        val promoted = existing.status != AsyncTaskStatus.running.name && existing.type == "news_opportunity_analysis" &&
            promoteOpportunityIfManual(existing, payload, priority)
        return AsyncTaskFamilyEnqueueResult(existing.id, created = false, wake = promoted)
    }

    private fun promoteOpportunityIfManual(existing: Async_task, payload: String, priority: Long): Boolean {
        if (priority < 10) return false
        val old = runCatching { Json.parseToJsonElement(existing.payload_json).jsonObject }.getOrNull() ?: return false
        val isManual = runCatching { Json.parseToJsonElement(payload).jsonObject["automatic"]?.jsonPrimitive?.booleanOrNull == false }
            .getOrDefault(false)
        if (!isManual || old["automatic"] != JsonPrimitive(true)) return false
        q.promoteQueuedNewsOpportunity(
            payload = JsonObject(old + ("automatic" to JsonPrimitive(false))).toString(),
            newPriority = priority, now = Clock.System.now().toEpochMilliseconds(), id = existing.id,
        )
        return true
    }

    /** An explicit retry may advance a pending deadline without changing its attempts or checkpoint. */
    fun retryPendingNow(id: Long): Boolean = q.transactionWithResult {
        if (getById(id)?.status != AsyncTaskStatus.retrying.name) return@transactionWithResult false
        q.refreshActiveAsyncTaskEnqueue(Clock.System.now().toEpochMilliseconds(), id)
        true
    }

    fun activeRemoteSourceTask(sourceId: Long): Async_task? =
        remoteSourceCandidates(sourceId).firstOrNull { it.status in activeStatuses } ?: remoteBatchOwner(sourceId)

    /** Eligibility was sampled before this transaction. A successful overlapping fetch satisfies it. */
    fun enqueueRemoteFreshness(sourceId: Long, payloadJson: String, sampledAt: Long): AsyncTaskFamilyEnqueueResult =
        q.transactionWithResult {
            val covered = activeRemoteSourceTask(sourceId)
                ?: remoteSourceCandidates(sourceId, sampledAt).firstOrNull { it.status == "succeeded" && it.hasRemoteSourceResult() }
                ?: db.asyncTaskIngressQueries.remoteBatchTaskCandidates(sampledAt).executeAsList().firstOrNull {
                    it.status == "succeeded" && it.resultObject().didCompleteSource(sourceId)
                }
            if (covered != null) AsyncTaskFamilyEnqueueResult(covered.id, created = false)
            else insertTask("remote_article_sync", payloadJson, "$REMOTE_SOURCE_KEY$sourceId:freshness", null, 5, 0)
        }

    /** Older legacy aliases still own their pending retry even if another row was already queued. */
    fun remoteSourceOwnerForRun(sourceId: Long, taskId: Long): Async_task? =
        remoteBatchOwner(sourceId) ?: remoteSourceCandidates(sourceId)
            .filter { it.status == "running" || it.id < taskId }
            .minByOrNull { it.id }

    private fun remoteSourceCandidates(sourceId: Long, completedSince: Long = Long.MAX_VALUE): List<Async_task> {
        val key = REMOTE_SOURCE_KEY + sourceId
        return db.asyncTaskIngressQueries.remoteSourceTaskCandidates(key, "$key:", completedSince)
            .executeAsList().filter {
                taskMode(it.payload_json) != "history" && it.unique_key?.startsWith("$key:history") != true
            }
    }

    private fun remoteBatchOwner(sourceId: Long, exceptId: Long? = null): Async_task? =
        db.asyncTaskIngressQueries.remoteBatchTaskCandidates(Long.MAX_VALUE).executeAsList().firstOrNull { task ->
            val claims = task.resultObject()
            task.id != exceptId && (sourceId in claims.sourceIds("retrySources") ||
                claims["sourceLease"] == task.lease_owner?.let(::JsonPrimitive) && sourceId in claims.sourceIds("inFlight"))
        }

    /** A batch claims one source in its own leased task row before starting network work. */
    fun admitRemoteBatchSource(taskId: Long, owner: String, sourceId: Long): RemoteBatchSourceAdmission? =
        withRunningLease(taskId, owner) {
            val task = requireNotNull(getById(taskId))
            val claims = task.resultObject()
            val completed = claims.sourceIds("completed")
            if (sourceId in completed) return@withRunningLease RemoteBatchSourceAdmission.Completed
            val candidates = remoteSourceCandidates(sourceId, task.created_at)
            if (candidates.any { it.status == "succeeded" && it.hasRemoteSourceResult() }) {
                return@withRunningLease RemoteBatchSourceAdmission.Completed
            }
            if (candidates.any { it.status in activeStatuses } || remoteBatchOwner(sourceId, exceptId = taskId) != null) {
                return@withRunningLease RemoteBatchSourceAdmission.Busy
            }
            overlappingRemoteBatchResult(task, sourceId)?.let { return@withRunningLease it }
            val inFlight = if (claims["sourceLease"] == JsonPrimitive(owner)) claims.sourceIds("inFlight") else emptySet()
            writeRemoteBatchClaims(taskId, owner, inFlight + sourceId, completed, claims.sourceIds("retrySources"))
            RemoteBatchSourceAdmission.Owned
        }

    private fun overlappingRemoteBatchResult(task: Async_task, sourceId: Long): RemoteBatchSourceAdmission? {
        val previous = db.asyncTaskIngressQueries.remoteBatchTaskCandidates(task.created_at).executeAsList()
            .firstOrNull { it.id != task.id && it.status == "succeeded" && sourceId in it.resultObject().sourceIds("sourceIds") }
            ?: return null
        return if (previous.resultObject().didCompleteSource(sourceId)) RemoteBatchSourceAdmission.Completed
            else RemoteBatchSourceAdmission.Busy
    }

    fun releaseRemoteBatchSource(taskId: Long, owner: String, sourceId: Long, success: Boolean, retry: Boolean = false) {
        withRunningLease(taskId, owner) {
            val claims = requireNotNull(getById(taskId)).resultObject()
            if (claims["sourceLease"] != JsonPrimitive(owner)) return@withRunningLease
            val completed = claims.sourceIds("completed")
            val retrySources = claims.sourceIds("retrySources")
            writeRemoteBatchClaims(taskId, owner, claims.sourceIds("inFlight") - sourceId,
                if (success) completed + sourceId else completed, if (retry) retrySources + sourceId else retrySources - sourceId)
        }
    }

    private fun writeRemoteBatchClaims(taskId: Long, owner: String, inFlight: Set<Long>, completed: Set<Long>, retry: Set<Long>) {
        val claims = buildJsonObject {
            put("sourceLease", owner)
            put("inFlight", JsonArray(inFlight.map(::JsonPrimitive)))
            put("completed", JsonArray(completed.map(::JsonPrimitive)))
            put("retrySources", JsonArray(retry.map(::JsonPrimitive)))
        }
        db.asyncTaskIngressQueries.writeRemoteBatchClaims(claims.toString(), taskId, owner)
    }

    private fun taskMode(payload: String) = runCatching {
        Json.parseToJsonElement(payload).jsonObject["mode"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    private fun Async_task.resultObject() = runCatching { Json.parseToJsonElement(result_json).jsonObject }
        .getOrElse { JsonObject(emptyMap()) }

    private fun JsonObject.sourceIds(key: String): Set<Long> =
        (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }.toSet()

    private fun JsonObject.didCompleteSource(id: Long): Boolean =
        if ("completedSourceIds" in this) id in sourceIds("completedSourceIds")
        else id in sourceIds("sourceIds") && hasRemoteSourceResult()

    private fun Async_task.hasRemoteSourceResult(): Boolean {
        return resultObject().hasRemoteSourceResult()
    }

    private fun JsonObject.hasRemoteSourceResult(): Boolean =
        ((this["successfulSources"] as? JsonPrimitive)?.intOrNull ?: 0) > 0 &&
            (this["failureCount"] as? JsonPrimitive)?.intOrNull == 0 &&
            (this["pendingCatchUp"] as? JsonPrimitive)?.booleanOrNull != true

    fun createBatch(name: String, totalCount: Long): Long {
        return insertBatch(name, totalCount)
    }

    private fun insertBatch(name: String, totalCount: Long): Long {
        val now = Clock.System.now().toEpochMilliseconds()
        q.insertAsyncTaskBatch(
            name = name,
            status = AsyncTaskStatus.queued.name,
            total_count = totalCount,
            created_at = now,
            updated_at = now,
        )
        return q.selectLastInsertedAsyncTaskBatchId().executeAsOne()
    }

    fun observeTaskOverview(failedSince: Long, excludeArticleAiWakes: Boolean = false): Flow<AsyncTaskOverview> =
        q.selectAsyncTaskOverview(
            excludeWakes = if (excludeArticleAiWakes) 1 else 0,
            failedSince = failedSince,
        ) { active, failed, current, total ->
            AsyncTaskOverview(active, failed, current ?: 0L, total ?: 0L)
        }
            .asFlow().mapToOne(Dispatchers.IO)

    fun observeLatestCompletedContentTask(): Flow<Long?> =
        q.selectLatestCompletedContentTask().asFlow().mapToOne(Dispatchers.IO).map { it.MAX }

    fun observeTasksNeedingAttention(
        failedSince: Long,
        excludeArticleAiWakes: Boolean = false,
    ): Flow<List<AsyncTaskListItem>> =
        q.selectAsyncTasksNeedingAttention(
            failedSince,
            if (excludeArticleAiWakes) 1 else 0,
            mapper = ::AsyncTaskListItem,
        )
            .asFlow().mapToList(Dispatchers.IO)

    fun acknowledgeFailure(taskId: Long, updatedAt: Long) = q.transaction {
        val task = getById(taskId) ?: return@transaction
        if (task.status != AsyncTaskStatus.failed.name || task.updated_at != updatedAt) return@transaction
        val now = Clock.System.now().toEpochMilliseconds()
        q.upsertSetting("async_task_failure_seen:$taskId", updatedAt.toString(), now, now)
    }

    fun observeTaskCenter(
        filter: AsyncTaskFilter,
        limit: Int = DEFAULT_TASK_CENTER_LIMIT,
        excludeArticleAiWakes: Boolean = false,
    ): Flow<AsyncTaskCenterPage> {
        val requestedLimit = limit.coerceAtLeast(1)
        val types = filter.types.ifEmpty { setOf("") }
        val statuses = filter.statuses.ifEmpty { setOf("") }
        return q.selectAsyncTasksForTaskCenterFilteredPage(
            includeAllTypes = if (filter.types.isEmpty()) 1 else 0,
            types = types,
            includeAllStatuses = if (filter.statuses.isEmpty()) 1 else 0,
            statuses = statuses,
            showTerminal = if (filter.showTerminal) 1 else 0,
            updatedSince = filter.updatedSince ?: Long.MIN_VALUE,
            limit = requestedLimit.toLong(),
            excludeWakes = if (excludeArticleAiWakes) 1 else 0,
            mapper = ::AsyncTaskListItem,
        )
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { tasks ->
                AsyncTaskCenterPage(
                    tasks = tasks,
                    loadedCount = tasks.size,
                    requestedLimit = requestedLimit,
                )
            }
    }

    /** Count of the same filtered rows the page uses, so a badge never counts rows the list hides. */
    fun observeTaskCenterCount(
        filter: AsyncTaskFilter,
        excludeArticleAiWakes: Boolean = true,
    ): Flow<Long> {
        val types = filter.types.ifEmpty { setOf("") }
        val statuses = filter.statuses.ifEmpty { setOf("") }
        return q.selectAsyncTaskCountForTaskCenterFiltered(
            includeAllTypes = if (filter.types.isEmpty()) 1 else 0,
            types = types,
            includeAllStatuses = if (filter.statuses.isEmpty()) 1 else 0,
            statuses = statuses,
            showTerminal = if (filter.showTerminal) 1 else 0,
            updatedSince = filter.updatedSince ?: Long.MIN_VALUE,
            excludeWakes = if (excludeArticleAiWakes) 1 else 0,
        ).asFlow().mapToOne(Dispatchers.IO)
    }

    /**
     * All rows of one family of queue keys in a single read, so a caller never has to merge separately
     * observed history into its own idea of the current state.
     */
    fun observeByUniqueKeys(uniqueKeys: Collection<String>): Flow<List<Async_task>> =
        q.selectAsyncTasksByUniqueKeys(uniqueKeys)
            .asFlow()
            .mapToList(Dispatchers.IO)

    fun observeLatestByUniqueKey(uniqueKey: String): Flow<Async_task?> =
        q.selectAsyncTaskByUniqueKey(uniqueKey)
            .asFlow()
            .mapToOneOrNull(Dispatchers.IO)

    fun getLatestByUniqueKey(uniqueKey: String): Async_task? =
        q.selectAsyncTaskByUniqueKey(uniqueKey).executeAsOneOrNull()

    fun observeTaskById(id: Long): Flow<Async_task?> =
        q.selectAsyncTaskById(id)
            .asFlow()
            .mapToOneOrNull(Dispatchers.IO)

    fun getById(id: Long): Async_task? =
        q.selectAsyncTaskById(id).executeAsOneOrNull()

    fun runnableTasks(nowMs: Long, limit: Long = 20): List<Async_task> =
        q.selectRunnableAsyncTasks(nowMs, limit).executeAsList()

    fun runnableTasksByType(type: String, nowMs: Long, limit: Long = 20): List<Async_task> =
        q.selectRunnableAsyncTasksByType(type, nowMs, limit).executeAsList()

    fun nextRunAfterByType(type: String, afterMs: Long): Long? =
        q.selectNextAsyncTaskRunAfterByType(type, afterMs).executeAsOne().MIN

    fun futureRetryingTasks(afterMs: Long): List<Async_task> =
        q.selectFutureRetryingAsyncTasks(afterMs, ::Async_task).executeAsList()

    fun recoveryWakeups(type: String, nowMs: Long): Pair<Boolean, Long?> =
        q.selectRecoveryWakeups(type, nowMs) { due, next -> due to next }.executeAsOne()

    fun claimForRun(
        id: Long, leaseOwner: String, leaseUntilMs: Long, now: Long = Clock.System.now().toEpochMilliseconds(),
        respectPredecessor: Boolean = false,
    ): Boolean = q.transactionWithResult {
        if (getById(id)?.status !in claimableStatuses || respectPredecessor && waitingForPredecessor(id, now)) {
            return@transactionWithResult false
        }
        q.claimAsyncTaskForRun(
            status = AsyncTaskStatus.running.name,
            lease_owner = leaseOwner,
            lease_until_ms = leaseUntilMs,
            value = now,
            updated_at = now,
            id = id,
            run_after_ms = now,
        )
        q.selectAsyncTaskById(id).executeAsOneOrNull()?.lease_owner == leaseOwner
    }

    fun claimForSerialRun(
        id: Long, type: String, leaseOwner: String, leaseUntilMs: Long, now: Long = Clock.System.now().toEpochMilliseconds(),
        respectPredecessor: Boolean = false,
    ): Boolean = q.transactionWithResult {
        if (getById(id)?.status !in claimableStatuses || respectPredecessor && waitingForPredecessor(id, now)) {
            return@transactionWithResult false
        }
        q.claimAsyncTaskForSerialRun(
            new_status = AsyncTaskStatus.running.name,
            new_lease_owner = leaseOwner,
            new_lease_until_ms = leaseUntilMs,
            started_at_value = now,
            updated_at_value = now,
            candidate_id = id,
            serial_type = type,
            runnable_at = now,
            assistant_slots = ASSISTANT_SLOTS,
        )
        q.selectAsyncTaskById(id).executeAsOneOrNull()?.lease_owner == leaseOwner
    }

    fun isRunning(id: Long): Boolean = getById(id)?.status == AsyncTaskStatus.running.name

    fun hasRunningLease(id: Long, owner: String): Boolean =
        getById(id)?.let { it.status == AsyncTaskStatus.running.name && it.lease_owner == owner } == true

    /** Check and mutation share the database transaction, so a reclaim cannot race the write. */
    fun <T : Any> withRunningLease(id: Long, owner: String, mutation: () -> T): T? =
        q.transactionWithResult {
            if (hasRunningLease(id, owner)) mutation() else null
        }

    fun updateProgress(id: Long, current: Long, total: Long, message: String, checkpointJson: String) {
        q.updateAsyncTaskProgress(
            progress_current = current,
            progress_total = total,
            progress_message = message,
            checkpoint_json = checkpointJson,
            updated_at = Clock.System.now().toEpochMilliseconds(),
            id = id,
        )
    }

    fun renewLease(id: Long, leaseOwner: String, leaseUntilMs: Long) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.renewAsyncTaskLease(
            lease_until_ms = leaseUntilMs,
            updated_at = now,
            id = id,
            lease_owner = leaseOwner,
        )
    }

    fun finishSuccess(id: Long, resultJson: String) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.finishAsyncTask(
            status = AsyncTaskStatus.succeeded.name,
            result_json = resultJson,
            finished_at = now,
            last_error_code = "",
            last_error_message = "",
            updated_at = now,
            id = id,
        )
    }

    fun finishFailure(id: Long, code: String, message: String) = q.transaction {
        val task = getById(id)?.takeIf { it.status == AsyncTaskStatus.running.name } ?: return@transaction
        val now = Clock.System.now().toEpochMilliseconds()
        q.finishAsyncTask(
            status = AsyncTaskStatus.failed.name,
            result_json = "",
            finished_at = now,
            last_error_code = code,
            last_error_message = message,
            updated_at = now,
            id = id,
        )
        if (task.type == AsyncTaskType.article_ai.name) {
            pauseArticleAiIfStranded("wake_unavailable", onlyWithQueuedJobs = true)
        }
    }

    fun markRetry(id: Long, code: String, message: String, runAfterMs: Long, consumeAttempt: Boolean = true) {
        val task = getById(id) ?: return
        q.markAsyncTaskRetry(
            status = AsyncTaskStatus.retrying.name,
            attempt_count = task.attempt_count + if (consumeAttempt) 1 else 0,
            run_after_ms = runAfterMs,
            last_error_code = code,
            last_error_message = message,
            updated_at = Clock.System.now().toEpochMilliseconds(),
            id = id,
        )
    }

    /** Explicit UI continuation only, with the same identity/checkpoint and current cloud authority. */
    fun resumeAssistantBackground(id: Long): Boolean = q.transactionWithResult {
        val task = getById(id) ?: return@transactionWithResult false
        if (task.type !in setOf("assistant_index", "assistant_summary", "assistant_history_backfill") ||
            task.status !in setOf("failed", "cancelled") ||
            SettingRepository(db).get("assistant.cloud_consent") != "true") return@transactionWithResult false
        q.resumeAssistantBackgroundTask(Clock.System.now().toEpochMilliseconds(), id)
        true
    }

    fun parkAssistantBackground(id: Long) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.parkAssistantBackgroundTask("备份历史等待在任务中心明确继续", now, now, id)
    }

    fun cancel(id: Long) {
        cancelActive(id, Clock.System.now().toEpochMilliseconds())
    }

    fun activeCancellationSnapshot(): AsyncTaskCancellationSnapshot = q.transactionWithResult {
        AsyncTaskCancellationSnapshot(activeCancellationTargets(), articleAiWakeRevision)
    }

    /**
     * Preview limited to the article reading queue. Cancelling this snapshot reuses the same revision
     * guard as the all-tasks preview, so a wake reused by a newer request is skipped while every other
     * task type stays untouched.
     */
    fun articleAiCancellationSnapshot(): AsyncTaskCancellationSnapshot = q.transactionWithResult {
        AsyncTaskCancellationSnapshot(
            activeCancellationTargets().filter { it.type == AsyncTaskType.article_ai.name },
            articleAiWakeRevision,
        )
    }

    private fun activeCancellationTargets(): List<AsyncTaskCancellationTarget> =
        q.selectActiveAsyncTaskCancellationTargets(::AsyncTaskCancellationTarget).executeAsList()

    fun cancelActive(id: Long, nowMs: Long): AsyncTaskCancellationTarget? = q.transactionWithResult {
        val task = getById(id)?.takeIf { it.status in activeStatuses } ?: return@transactionWithResult null
        cancelAt(id, nowMs)
        if (task.type == AsyncTaskType.article_ai.name) {
            pauseArticleAiIfStranded("user_cancelled", onlyWithQueuedJobs = false)
        }
        AsyncTaskCancellationTarget(id, task.type, task.status)
    }

    /** Recheck activity in the write transaction. A terminal task must keep its status and result. */
    fun cancelActiveSnapshot(snapshot: AsyncTaskCancellationSnapshot, nowMs: Long): List<AsyncTaskCancellationTarget> {
        val ids = snapshot.tasks.mapTo(hashSetOf()) { it.id }
        if (ids.isEmpty()) return emptyList()
        return q.transactionWithResult {
            val reusedAfterPreview = articleAiWakeRevision != snapshot.articleAiWakeRevision
            val cancelled = activeCancellationTargets().filter {
                it.id in ids && !(reusedAfterPreview && it.type == AsyncTaskType.article_ai.name &&
                    getById(it.id)?.isSharedArticleAiWakeup() == true)
            }
            cancelled.forEach { cancelAt(it.id, nowMs) }
            if (cancelled.any { it.type == AsyncTaskType.article_ai.name }) {
                pauseArticleAiIfStranded("user_cancelled", onlyWithQueuedJobs = false)
            }
            cancelled
        }
    }

    private fun cancelAt(id: Long, now: Long) {
        q.cancelAsyncTask(AsyncTaskStatus.cancelled.name, now, now, id)
    }

    fun cancelLatestByUniqueKey(uniqueKey: String): Long? {
        val task = q.selectAsyncTaskByUniqueKey(uniqueKey).executeAsOneOrNull()
            ?.takeIf { it.status in activeStatuses }
            ?: return null
        cancel(task.id)
        return task.id
    }

    fun headlineTaskId(summaryId: Long, generatedAt: Long): Long? =
        q.selectHeadlineTaskId("$summaryId:$generatedAt").executeAsOneOrNull()

    fun pruneOldTasks(
        keepLatest: Long = DEFAULT_TASK_RETENTION_COUNT,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): List<Long> {
        val keep = keepLatest.coerceAtLeast(1)
        return q.transactionWithResult {
            val ids = q.selectAsyncTaskIdsBeyondRetention(nowMs - 7L * 24 * 60 * 60_000, keep).executeAsList()
            ids.forEach { id ->
                q.deleteAsyncTaskById(id)
                q.deleteSetting("async_task_failure_seen:$id")
                q.deleteSetting("headline_task:$id")
            }
            q.deleteOrphanAsyncTaskBatches()
            ids
        }
    }

    fun markExpiredRunningForRetry(nowMs: Long) {
        q.markExpiredRunningAsyncTasksForRetry(
            status = AsyncTaskStatus.retrying.name,
            updated_at = nowMs,
            lease_until_ms = nowMs,
        )
    }

    fun markRunningForRetryAfterProcessRestart(nowMs: Long) {
        q.markRunningAsyncTasksForRetryAfterProcessRestart(
            status = AsyncTaskStatus.retrying.name,
            updated_at = nowMs,
        )
    }

    private companion object {
        const val ARTICLE_AI_WAKE_REVISION = "article_ai_wake_revision"
        private const val ASSISTANT_SLOTS = 2L
        const val DEFAULT_TASK_RETENTION_COUNT = 20L

        val activeStatuses = setOf(
            AsyncTaskStatus.queued.name,
            AsyncTaskStatus.running.name,
            AsyncTaskStatus.retrying.name,
        )
        const val DEFAULT_TASK_CENTER_LIMIT = 50
    }
}

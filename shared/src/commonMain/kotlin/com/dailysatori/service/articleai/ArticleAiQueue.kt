package com.dailysatori.service.articleai

import com.dailysatori.data.repository.ArticleAiActivity
import com.dailysatori.data.repository.ArticleAiFailure
import com.dailysatori.data.repository.ArticleAiHistoryRecord
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.service.ai.AiHttpFailure
import com.dailysatori.service.ai.AiRequestPriority
import com.dailysatori.service.asynctask.*
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.Article_ai_job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime

class ArticleAiQueue(
    private val repo: ArticleAiRepository,
    private val articles: ArticleRepository,
    private val tasks: AsyncTaskRepository,
    private val remote: ArticleAiRemote,
    private val schedule: (Long) -> Unit,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val historyEnvironment: () -> Boolean = { true },
) : AsyncTaskHandler {
    override val type = AsyncTaskType.article_ai.name
    private val owner = Mutex()
    private var recovered = false

    fun onNewBody(article: Article) = enqueue(article.id, null, ArticleAiRepository.NEW)

    fun manual(id: Long, mode: ArticleAiMode? = null, redo: Boolean = false) =
        enqueue(id, mode, ArticleAiRepository.MANUAL, redo)

    private fun enqueue(id: Long, mode: ArticleAiMode?, priority: Long, redo: Boolean = false) {
        val wake = repo.transaction {
            val article = articles.getById(id)?.takeIf { it.source_type == "remote_news" } ?: return@transaction null
            val jobId = repo.enqueue(article, mode, priority, redo) ?: return@transaction null
            when (repo.blocked()) {
                "" -> newWake()
                "wake_unavailable" -> {
                    val checkedAt = now()
                    repo.isolateOldAutomatic(checkedAt)
                    val job = repo.repairJob(jobId)
                    if (job == null || current(job) == null || remote.config() == null) null
                    // A newly accepted intent is not a timer retry of a lost wake.
                    else repairWake(job.id, checkedAt)
                }
                else -> null
            }
        }
        wake?.let(schedule)
    }

    fun historyStatus() = ArticleAiHistoryStatus(repo.historyCandidates().size, repo.historyWaiting(), repo.historyEnabled(), repo.blocked())

    /** Real queue state for the task center; null means there is nothing to show. */
    fun activity(): ArticleAiActivity? = repo.activity()

    fun observeActivity(): Flow<ArticleAiActivity?> = repo.observeActivity()

    fun observeFailures(limit: Int): Flow<List<com.dailysatori.data.repository.ArticleAiFailure>> =
        repo.observeFailures(limit)

    fun failureCount(): Long = repo.failureCount()

    fun observeJobHistory(
        states: Set<String>?,
        updatedSince: Long?,
        limit: Int,
    ): Flow<List<ArticleAiHistoryRecord>> = repo.observeJobHistory(states, updatedSince, limit)

    fun observeJobHistoryCount(states: Set<String>?, updatedSince: Long?): Flow<Long> =
        repo.observeJobHistoryCount(states, updatedSince)

    fun startHistory() {
        val approved = repo.historyCandidates()
        val wake = repo.transaction {
            approved.forEach { original ->
                articles.getById(original.id)?.let { repo.enqueue(it, null, ArticleAiRepository.HISTORY_PRIORITY) }
            }
            repo.setHistoryEnabled(true)
            if (repo.blocked().isEmpty()) newWake() else null
        }
        wake?.let(schedule)
    }

    fun pauseHistory() = repo.setHistoryEnabled(false)

    fun resumeHistory() {
        val wake = repo.transaction {
            repo.setHistoryEnabled(true)
            if (repo.blocked().isEmpty()) newWake() else null
        }
        wake?.let(schedule)
    }

    fun resume() {
        val wake = repo.transaction {
            tasks.reconcileArticleAiWakeups()
            repo.clearWakeRepair()
            repo.block("")
            newWake()
        }
        schedule(wake)
    }

    /** One proven-safe job, not permission to release the retained lane all at once. */
    fun repairUnavailableWake(): Long? = repo.transaction {
        val checkedAt = now()
        repo.isolateOldAutomatic(checkedAt)
        tasks.reconcileArticleAiWakeups()
        if (repo.blocked() != "wake_unavailable" || tasks.hasUsableArticleAiWakeup() ||
            repo.wakeRepairCoolingDown(checkedAt)
        ) return@transaction null
        val job = repo.repairCandidates(checkedAt).firstOrNull { current(it) != null } ?: return@transaction null
        if (remote.config() == null) return@transaction null

        repairWake(job.id, checkedAt)
    }

    private fun repairWake(jobId: Long, checkedAt: Long): Long {
        repo.isolateRepairBacklog()
        return newWake().also { wakeId ->
            repo.recordWakeRepair(wakeId, jobId, checkedAt)
            repo.block("")
        }
    }

    fun ensureEligibleHistoryWake() = repo.transaction {
        if (repo.blocked().isEmpty() && allowHistoricalWork() && !tasks.hasUsableArticleAiWakeup() &&
            repo.nextTime()?.let { it <= now() } == true
        ) newWake() else null
    }

    private fun allowHistoricalWork(): Boolean {
        if (!repo.historyEnabled() || !historyEnvironment()) return false
        val zone = TimeZone.currentSystemDefault()
        val today = Instant.fromEpochMilliseconds(now()).toLocalDateTime(zone).date.atStartOfDayIn(zone)
        return repo.historicalAttemptsSince(today.toEpochMilliseconds()) < 6L
    }

    private fun newWake() = tasks.enqueueArticleAiWakeup()

    override suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult = owner.withLock {
        if (!recovered) {
            repo.recover()
            recovered = true
        }
        if (repo.blocked().isNotEmpty()) return@withLock AsyncTaskExecutionResult.Success()
        val checkedAt = now()
        val deadline = repo.rateLimitedUntil()
        if (deadline > checkedAt) return@withLock AsyncTaskExecutionResult.Yield(deadline - checkedAt)
        val lease = reporter.executionLease
        repo.repairJobFor(taskId)?.let { id ->
            return@withLock executeRepair(taskId, id, lease, reporter)
        }
        if (repo.nextTime(allowHistoricalWork())?.let { it <= now() } == true) {
            reporter.report(0, 1)
            process(lease)?.let { id ->
                reporter.report(1, 1, checkpointJson = """{"articleAiJobId":$id}""")
            }
        }
        nextWakeOutcome()
    }

    private fun nextWakeOutcome(): AsyncTaskExecutionResult {
        val next = repo.nextTime(allowHistoricalWork())?.takeIf { repo.blocked().isEmpty() }
        return if (next == null) AsyncTaskExecutionResult.Success() else
            AsyncTaskExecutionResult.Yield((maxOf(next, repo.rateLimitedUntil()) - now()).coerceAtLeast(500))
    }

    private suspend fun executeRepair(
        taskId: Long, jobId: Long, lease: AsyncTaskExecutionLease?, reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        try {
            reporter.report(0, 1)
            process(lease, repairJobId = jobId)?.let { id ->
                reporter.report(1, 1, checkpointJson = """{"articleAiJobId":$id}""")
            }
        } finally {
            repo.transaction {
                if (repo.repairJobFor(taskId) == jobId) repo.clearWakeRepair()
            }
        }
        return nextWakeOutcome()
    }

    /**
     * The job's article and the body snapshot it was queued for, or null when the work is no longer the
     * right thing to do. The paid boundary itself refuses to spend a request on readable published
     * content: only a job whose mode the user chose explicitly may still run after a summary arrived,
     * so a default request, a history batch and a retry are all retired instead.
     */
    private fun current(job: Article_ai_job): Pair<Article, ArticleBody>? =
        repo.candidates(job).asSequence().mapNotNull { id -> articles.getById(id)?.let { it to repo.input(it) } }
            .firstOrNull { (article, body) ->
                body.hash == job.body_hash && articleTitleKey(article.title) == job.title_key &&
                    body.manualProcessable() &&
                    (job.priority >= ArticleAiRepository.EXPLICIT || !repo.hasUpstreamSummary(article.id, body.hash)) &&
                    (body.kind == ArticleBodyKind.BODY || body.autoTranslatable() ||
                        job.priority == ArticleAiRepository.MANUAL)
            }

    private fun processConfig(job: Article_ai_job) = remote.config().also {
        if (it == null) {
            repo.block("configuration")
            repo.finish(job, "failed", "configuration")
        }
    }

    private data class JobPlan(
        val job: Article_ai_job,
        val config: Ai_config,
        val inputs: List<Pair<ArticleAiMode, ArticleAiInput>>,
        val auditId: Long,
        val sourceTitle: String?,
    )

    private suspend fun process(lease: AsyncTaskExecutionLease?, repairJobId: Long? = null): Long? {
        val start = fenced(lease) {
            if (repo.blocked().isNotEmpty()) return@fenced null
            // The reporter may suspend. Select and start in the same transaction so any new
            // manual intent/priority or history pause is respected before the paid boundary.
            val job = if (repairJobId == null) repo.pick(now(), allowHistoricalWork()) else repo.repairJob(repairJobId)
            job ?: return@fenced null
            val source = current(job)
            if (source == null) {
                // Includes an article whose publisher summary arrived after this job was queued: the
                // job is retired without a request instead of being retried.
                repo.finish(job, "obsolete")
                return@fenced null
            }
            val (article, body) = source
            val config = processConfig(job) ?: return@fenced null
            val mode = ArticleAiMode.valueOf(job.mode)
            // The translated title rides with the first section, so a legacy translation without one is repaired too.
            val title = article.title?.takeIf { mode.translation && articleTitleNeedsTranslation(it) }
            val inputs = articleReadingInputs(body.markdown, mode, articleModelLimits(config.model_name), title)
            if (inputs == null) {
                repo.finish(job, "failed", "budget")
                return@fenced null
            }
            JobPlan(job, config, inputs, repo.begin(job, now()), title)
        } ?: return null
        val (job, config, inputs, auditId) = start
        val sourceTitle = start.sourceTitle
        val usages = mutableListOf<ArticleAiUsage>()
        try {
            val output = requestFullArticleReading(articleModelLimits(config.model_name), inputs) { mode, input ->
                // Every section and summary request passes this gate: a cancelled coroutine or a lost
                // lease must stop before spending another request on a run that no longer owns the task.
                currentCoroutineContext().ensureActive()
                if (lease != null && !tasks.hasRunningLease(lease.taskId, lease.owner)) {
                    throw ArticleRunLeaseLostException()
                }
                check(current(job) != null) { "Article source changed" }
                val priority = when {
                    job.priority >= ArticleAiRepository.MANUAL -> AiRequestPriority.USER_ACTION
                    job.priority == ArticleAiRepository.HISTORY_PRIORITY -> AiRequestPriority.MAINTENANCE
                    else -> AiRequestPriority.NORMAL
                }
                withContext(priority) { remote.request(config, mode, input) }.also { usages += it.usage }
            }
            // A cancellation or lease loss after the last request must not be written as success.
            currentCoroutineContext().ensureActive()
            if (lease != null && !tasks.hasRunningLease(lease.taskId, lease.owner)) {
                throw ArticleRunLeaseLostException()
            }
            fenced(lease) {
                val valid = current(job) != null
                repo.audit(auditId, if (valid) "succeeded" else "obsolete", combinedUsage(usages))
                // Saving under the request-time title keeps a title edit during the request out of this row.
                if (valid) repo.save(job, output, sourceTitle, partial = false)
                repo.finish(job, if (valid) "succeeded" else "obsolete")
            }
        } catch (cancelled: CancellationException) {
            repo.transaction { repo.audit(auditId, "interrupted"); repo.finish(job, "failed", "interrupted") }
            throw cancelled
        } catch (leaseLost: ArticleRunLeaseLostException) {
            // The business lease disappeared (cancel/expiry). This is a normal interrupted finish, not
            // a structured coroutine cancellation: finish the job and let the runner observe the lost lease.
            repo.transaction { repo.audit(auditId, "interrupted"); repo.finish(job, "failed", "interrupted") }
            return job.id
        } catch (error: Exception) {
            fenced(lease) {
                if (current(job) == null) {
                    repo.audit(auditId, "obsolete", combinedUsage(usages))
                    repo.finish(job, "obsolete")
                } else recordFailure(job, auditId, error, usages)
            }
        } finally {
            if (lease != null && !tasks.hasRunningLease(lease.taskId, lease.owner)) repo.recover()
        }
        return job.id
    }

    private fun combinedUsage(usages: List<ArticleAiUsage>): ArticleAiUsage {
        fun total(selector: (ArticleAiUsage) -> Long?): Long? =
            usages.mapNotNull(selector).takeIf { it.isNotEmpty() }?.sum()
        return ArticleAiUsage(total { it.input }, total { it.output }, total { it.cached })
    }

    private fun recordFailure(job: Article_ai_job, auditId: Long, error: Exception, usages: List<ArticleAiUsage>) {
        val http = error as? AiHttpFailure
        val status = http?.status
        val invalid = error as? InvalidArticleAiOutput
        val code = status?.let { "http_$it" } ?: if (invalid != null) "incomplete" else "request_unknown"
        repo.audit(auditId, code, combinedUsage(usages + listOfNotNull(invalid?.usage)))
        if (status in setOf(401, 402, 403)) repo.block(code)
        val delay = when (status) {
            429 -> maxOf(now() + 30_000L, http.retryAtMs ?: 0L).also(repo::deferForRateLimit)
            503 -> now() + 30_000L
            else -> 0L
        }
        // Retry only a definitive rejection of the first section, never previously paid sections.
        val retry = usages.isEmpty() && when (status) {
            429 -> job.requests < 2L
            503 -> job.requests == 0L
            else -> false
        }
        repo.finish(job, if (retry) "queued" else "failed", code, if (retry) delay else 0)
    }

    private fun <T> fenced(lease: AsyncTaskExecutionLease?, block: () -> T): T? =
        repo.transaction { if (lease == null || tasks.hasRunningLease(lease.taskId, lease.owner)) block() else null }
}

/** A lost execution lease is a business interruption; structured coroutine cancellation stays separate. */
private class ArticleRunLeaseLostException : Exception("Article run lease lost")

internal suspend fun requestFullArticleReading(
    limits: ArticleModelLimits,
    inputs: List<Pair<ArticleAiMode, ArticleAiInput>>,
    request: suspend (ArticleAiMode, ArticleAiInput) -> ArticleAiOutput,
): ArticleAiOutput {
    val outputs = inputs.map { (mode, input) -> request(mode, input) }
    val summaries = outputs.mapNotNull { it.summary }
    val summary = if (summaries.size <= 1) summaries.singleOrNull()
        else summarizeSections(limits, summaries, request)
    val translation = outputs.mapNotNull { it.translation }.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    return ArticleAiOutput(summary, translation, ArticleAiUsage(), outputs.firstNotNullOfOrNull { it.title })
}

private suspend fun summarizeSections(
    limits: ArticleModelLimits,
    summaries: List<String>,
    request: suspend (ArticleAiMode, ArticleAiInput) -> ArticleAiOutput,
): String {
    var sections = summaries
    while (sections.size > 1) {
        val inputs = requireNotNull(articleReadingInputs(sections.joinToString("\n\n"), ArticleAiMode.SUMMARY, limits))
        check(inputs.size < sections.size) { "Article summaries exceed the model budget" }
        sections = inputs.map { (mode, input) -> requireNotNull(request(mode, input).summary) }
    }
    return sections.single()
}

data class ArticleAiHistoryStatus(val pending: Int, val waiting: Int, val running: Boolean, val blocked: String)

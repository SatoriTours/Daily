package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.dailysatori.service.articleai.*
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.ArticleAiJobHistory
import com.dailysatori.shared.db.Article_ai_job
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

class ArticleAiRepository(private val db: DailySatoriDatabase, private val settings: SettingRepository) {
    private val q get() = db.articleAiQueries
    fun <T> transaction(block: () -> T): T = q.transactionWithResult { block() }

    fun record(article: Article, remote: RemoteArticle) {
        val old = q.getArticleAiSource(article.id).executeAsOneOrNull()
        val candidate = analyzeArticleBody(remote.content, remote.bodyKind, analyzeIncomplete = true)
        // A recurring feed preview or error does not invalidate a previously verified full version.
        if (old?.body_kind == ArticleBodyKind.BODY.name && candidate.kind != ArticleBodyKind.BODY &&
            analyzeArticleBody(article.reusableOriginalBody()).hash == old.body_hash) return
        val body = analyzeArticleBody(article.reusableOriginalBody(), remote.bodyKind, analyzeIncomplete = true)
        // Only a summary with explicit provenance is reused, and the text still has to hold up as a
        // summary of this body. An ordinary description or lead never reaches this point as a summary.
        val origin = when (remote.summarySource) {
            PUBLISHER_SUMMARY_SOURCE_IN_BODY,
            PUBLISHER_SUMMARY_SOURCE_MARKED_DESCRIPTION,
            -> PublisherSummaryOrigin.MARKED_IN_SECTION

            PUBLISHER_SUMMARY_SOURCE_ONLY_TEXT -> PublisherSummaryOrigin.MARKED_ONLY_TEXT
            else -> PublisherSummaryOrigin.EXPLICIT_FIELD
        }
        val summary = usablePublisherSummary(
            remote.summary, body.markdown, article.title, origin, publisherSummaryMaxChars(origin),
        )
        q.putArticleAiSource(article.id, body.hash, body.kind.name, summary ?: upstream(article.id, body.hash),
            cacheCount(body.hash, article.id))
    }

    fun keepVerifiedOriginal(articleId: Long): Boolean =
        q.getArticleAiSource(articleId).executeAsOneOrNull()?.body_kind == ArticleBodyKind.BODY.name

    fun input(article: Article): ArticleBody =
        input(article.id, article.reusableOriginalBody(), article.original_markdown_content)

    /** The same analysis for a caller that holds only the stored snapshot of one article row. */
    private fun input(id: Long, original: String?, storedOriginal: String?): ArticleBody {
        val source = q.getArticleAiSource(id).executeAsOneOrNull()
        val kind = source?.body_kind?.let(ArticleBodyKind::valueOf) ?: legacyKind(original, storedOriginal)
        return analyzeArticleBody(original, kind, analyzeIncomplete = true)
    }

    fun originalVersion(article: Article): String = article.reusableOriginalBody().orEmpty()

    private fun legacyKind(original: String?, storedOriginal: String?): ArticleBodyKind {
        val stored = storedOriginal.orEmpty()
        if (original.isNullOrBlank())
            return if (stored.startsWith("## 摘要")) ArticleBodyKind.SOURCE_SUMMARY else ArticleBodyKind.MISSING
        // Older RSS stored description-only snippets as original. Only a separately identified body
        // and description in that snapshot establishes trusted provenance for historical processing.
        return if (stored.startsWith("## 摘要") && "\n## 原文\n" in stored)
            ArticleBodyKind.BODY else ArticleBodyKind.UNVERIFIED
    }

    private fun upstream(id: Long, hash: String): String? {
        val source = q.getArticleAiSource(id).executeAsOneOrNull() ?: return null
        // Preview snapshots stored before fingerprinting kept an empty body hash; do not drop their
        // publisher summary just because the fingerprint is now derived from the preview text.
        val usable = source.body_hash == hash || (source.body_hash.isEmpty() && source.body_kind != ArticleBodyKind.BODY.name)
        return source.takeIf { usable }?.upstream_summary
    }

    fun view(article: Article): ArticleAiView {
        val body = input(article)
        val summary = result(body.hash, SUMMARY)
        val translation = result(body.hash, TRANSLATION)
        val upstream = upstream(article.id, body.hash)
        val titleJobs = jobsForTitle(body.hash, articleTitleKey(article.title))
        val job = titleJobs.firstOrNull { it.state in active } ?: titleJobs.firstOrNull()
        val translatedTitle = translatedTitle(article.title, body.hash)
        val titleMissing = translation?.partial == 0L && translatedTitle == null &&
            articleTitleNeedsTranslation(article.title)
        return ArticleAiView(body.kind, body.language, body.units, summary?.markdown ?: upstream,
            translation?.markdown, summary?.partial == 1L, translation?.partial == 1L, summary == null && upstream != null,
            job?.state, job?.mode?.let(ArticleAiMode::valueOf), job?.code, settings.get(BLOCKED).orEmpty(),
            article.reusableOriginalBody(), body.isShort, translatedTitle, titleMissing)
    }

    fun observe(id: Long, article: () -> Article?): Flow<ArticleAiView?> =
        q.articleAiObserve(id).asFlow().mapToOneOrNull(Dispatchers.IO).map { article()?.let(::view) }

    fun plan(article: Article): ArticleAiMode? = plan(article, input(article))

    /** Same decision as [plan], on a body snapshot the caller already analysed for this article. */
    private fun plan(article: Article, body: ArticleBody): ArticleAiMode? =
        plan(article.id, article.title, body)

    private fun plan(articleId: Long, title: String?, body: ArticleBody): ArticleAiMode? {
        // A published summary is already readable content, so nothing is generated for this article:
        // no summary, no viewpoints and no translation are requested automatically, in any language.
        if (upstream(articleId, body.hash) != null) return null
        val summary = hasSummary(articleId, body.hash)
        val translation = translationComplete(title, body.hash)
        return when (body.automatic(summary)) {
            ArticleAiMode.BOTH -> if (translation) ArticleAiMode.SUMMARY else ArticleAiMode.BOTH
            ArticleAiMode.TRANSLATION -> ArticleAiMode.TRANSLATION.takeUnless { translation }
            else -> body.automatic(summary)
        }
    }

    fun enqueue(article: Article, requested: ArticleAiMode?, priority: Long, redo: Boolean = false): Long? =
        transaction {
            val body = input(article)
            // Queue, merge, promotion and failure gating all use the title identity of this request.
            val titleKey = articleTitleKey(article.title)
            // A preview or unverified snapshot is processed when the user explicitly asks for it or when it
            // carries substantive foreign prose; short teasers and error pages stay manual only.
            if (body.kind != ArticleBodyKind.BODY && !body.autoTranslatable() && priority != MANUAL)
                return@transaction null
            if (priority == MANUAL && !body.manualProcessable()) return@transaction null
            val previous = jobsForTitle(body.hash, titleKey)
            val queued = previous.firstOrNull { it.state == "queued" }
            val running = previous.firstOrNull { it.state == "running" }
            if (requested == null || priority != MANUAL) {
                if (running != null || queued != null) {
                    if (priority != MANUAL || queued == null || queued.priority == MANUAL) return@transaction null
                    q.raiseArticleAiPriority(queued.id)
                    return@transaction queued.id
                }
            }
            if (priority != MANUAL && previous.any { it.state == "failed" }) return@transaction null
            val mode = requested ?: plan(article, body)
                ?: forcedMode(article, body).takeIf { priority == MANUAL }
                ?: return@transaction null
            val retrying = requested != null && priority == MANUAL && previous.firstOrNull()?.state == "failed"
            val needed = if (redo || retrying) mode else missing(article, mode, body) ?: return@transaction null
            // A live request already produces a fresh result for the fields it owns. Save at most
            // one follow-up for uncovered fields; clicks for the same running mode cost nothing.
            val uncovered = running?.mode?.let(ArticleAiMode::valueOf)?.let { needed.without(it) }
            val intent = if (running == null) needed else uncovered ?: return@transaction null
            val storedSource = q.getArticleAiSource(article.id).executeAsOneOrNull()
            if (storedSource == null || storedSource.body_hash != body.hash)
                q.putArticleAiSource(article.id, body.hash, body.kind.name, storedSource?.upstream_summary,
                    cacheCount(body.hash, article.id))
            if (queued != null) {
                if (queued.mode == intent.name && queued.priority == MANUAL) return@transaction null
                if (queued.requests == 0L) {
                    q.replaceQueuedArticleAiIntent(article.id, titleKey, intent.name, effectivePriority(requested, priority), queued.id)
                    return@transaction queued.id
                }
                finish(queued, "obsolete", "manual_replaced")
            }
            q.addArticleAiJob(article.id, body.hash, titleKey, intent.name, VERSION, TARGET, effectivePriority(requested, priority))
            q.articleAiLastId().executeAsOne()
        }

    /**
     * Reading mode for a snapshot the user asked to process on demand. An article whose publisher
     * summary is already stored keeps that summary; only an explicit mode reaches the paid queue.
     */
    private fun forcedMode(article: Article, body: ArticleBody): ArticleAiMode? {
        if (!body.manualProcessable()) return null
        if (upstream(article.id, body.hash) != null) return null
        return body.readingMode(hasSummary(article.id, body.hash))
    }

    /** True while this exact body version already carries a publisher summary the reader may show. */
    fun hasUpstreamSummary(articleId: Long, bodyHash: String): Boolean = upstream(articleId, bodyHash) != null

    /**
     * History candidates, newest article first, deduplicated by body fingerprint and title identity.
     * The library is walked in bounded id-descending keyset pages, so no step holds more than one page of
     * bodies and only the id of a candidate survives the walk. Reading the whole table at once crashed
     * the settings history status with an OutOfMemoryError while scanning bodies (2026-12-05).
     */
    fun historyCandidates(): List<ArticleAiHistoryCandidate> {
        val seen = HashSet<String>()
        val candidates = ArrayList<ArticleAiHistoryCandidate>()
        var cursor = Long.MAX_VALUE
        while (true) {
            val page = q.articleAiHistoryPage(cursor, HISTORY_PAGE.toLong()).executeAsList()
            if (page.isEmpty()) return candidates
            for (row in page) {
                val title = row.title
                val body = input(row.id, row.original_markdown_content?.let(::storedOriginalBody),
                    row.original_markdown_content)
                val titleKey = articleTitleKey(title)
                if (plan(row.id, title, body) == null || jobsForTitle(body.hash, titleKey).isNotEmpty()) continue
                // The newest article of one fingerprint/title identity wins, and only a retained candidate
                // claims the identity, exactly like the previous distinctBy over the whole filtered list.
                if (seen.add(body.hash + HISTORY_IDENTITY_SEPARATOR + titleKey))
                    candidates += ArticleAiHistoryCandidate(row.id)
            }
            cursor = page.last().id
        }
    }

    /** The stored remote snapshot without its generated summary, matching [reusableOriginalBody]. */
    private fun storedOriginalBody(stored: String): String? =
        articleOriginalMarkdown(stored, null, isRemoteSnapshot = true)

    fun historyEnabled() = settings.get(HISTORY) == "1"
    fun historyWaiting() = q.articleAiHistoryWaiting().executeAsOne().toInt()
    fun setHistoryEnabled(enabled: Boolean) = settings.upsert(HISTORY, if (enabled) "1" else "0")
    fun blocked() = settings.get(BLOCKED).orEmpty()
    fun block(code: String) = settings.upsert(BLOCKED, code)
    fun recover() = q.interruptArticleAiJobs()
    fun pick(now: Long, allowHistory: Boolean = true) =
        q.pickArticleAiJob(if (allowHistory && historyEnabled()) 1 else 0, now).executeAsOneOrNull()

    fun nextTime(allowHistory: Boolean = true) =
        q.articleAiNextTime(if (allowHistory && historyEnabled()) 1 else 0).executeAsOne().MIN

    internal fun historicalAttemptsSince(dayStart: Long) =
        q.articleAiHistoricalAttemptsSince(dayStart).executeAsOne()

    internal fun isolateOldAutomatic(now: Long) = q.isolateOldAutomaticArticleAiJobs(now - 24 * 60 * 60_000L)

    internal fun isolateRepairBacklog() = q.isolateLargeAutomaticArticleAiBacklog()

    internal fun rateLimitedUntil(): Long = settings.get(RATE_LIMIT_UNTIL)?.toLongOrNull() ?: 0L

    internal fun deferForRateLimit(until: Long) =
        settings.upsert(RATE_LIMIT_UNTIL, maxOf(rateLimitedUntil(), until).toString())

    internal fun repairCandidates(now: Long) = q.articleAiRepairCandidates(now, now - 24 * 60 * 60_000L).executeAsList()
    internal fun repairJob(id: Long) = q.articleAiJobForRepair(id).executeAsOneOrNull()
    internal fun repairJobFor(wakeId: Long): Long? =
        settings.get(REPAIR_WAKE)?.takeIf { it.substringBefore(':').toLongOrNull() == wakeId }
            ?.substringAfter(':')?.toLongOrNull()

    internal fun wakeRepairCoolingDown(now: Long) =
        settings.get(REPAIR_AT)?.toLongOrNull()?.let { now - it < 6 * 60 * 60_000L } == true

    internal fun recordWakeRepair(wakeId: Long, jobId: Long, now: Long) {
        settings.upsert(REPAIR_AT, now.toString())
        settings.upsert(REPAIR_WAKE, "$wakeId:$jobId")
    }

    internal fun clearWakeRepair() = settings.upsert(REPAIR_WAKE, "")

    /**
     * One real business snapshot. [retainedQueued] is every queued job still kept on disk;
     * [schedulableQueued] only counts jobs the current history switch allows and whose stored article
     * input still exists. The pause flag and history switch are read inside the query, so a new
     * subscription always agrees with [activity] and with a long-lived one.
     */
    fun activity(): ArticleAiActivity? {
        val snapshot = q.articleAiQueueSnapshot().executeAsOne()
        val blocked = q.articleAiBlockedValue().executeAsOneOrNull()?.value_.orEmpty()
        val nextAt = q.articleAiNextSchedulable().executeAsOne().next_at
        val running = q.articleAiRunningJobWithTitle().executeAsOneOrNull()
        if (running == null && snapshot.retained == 0L) return null
        val schedulable = if (blocked.isBlank()) snapshot.schedulable.toInt() else 0
        return ArticleAiActivity(
            runningArticleId = running?.article_id,
            runningTitle = running?.title,
            retainedQueued = snapshot.retained.toInt(),
            schedulableQueued = schedulable,
            retrying = if (blocked.isBlank()) snapshot.retrying.toInt() else 0,
            nextAtMs = if (schedulable > 0) nextAt else null,
            blocked = blocked,
            historyQueued = snapshot.history_queued.toInt(),
            failedCount = q.articleAiFailedCount().executeAsOne().toInt(),
            latestAtMs = q.articleAiLatestAttempt().executeAsOne().at,
        )
    }

    /**
     * Same snapshot, re-read whenever jobs, inputs, attempts, the history switch or the pause flag
     * change. No switch value is captured when the flow is built.
     */
    fun observeActivity(): Flow<ArticleAiActivity?> {
        val running = q.articleAiRunningJobWithTitle().asFlow().mapToOneOrNull(Dispatchers.IO)
        val snapshot = q.articleAiQueueSnapshot().asFlow().mapToOne(Dispatchers.IO)
        val next = q.articleAiNextSchedulable().asFlow().mapToOne(Dispatchers.IO)
        val blocked = q.articleAiBlockedValue().asFlow().mapToOneOrNull(Dispatchers.IO)
        val failed = q.articleAiFailedCount().asFlow().mapToOne(Dispatchers.IO)
        val latest = q.articleAiLatestAttempt().asFlow().mapToOne(Dispatchers.IO)
        val queue = combine(snapshot, next, blocked) { queue, nextAt, blockedValue ->
            QueueSnapshot(queue, nextAt.next_at, blockedValue?.value_.orEmpty())
        }
        val facts = combine(running, failed, latest) { job, failedCount, attempt ->
            QueueFacts(job, failedCount.toInt(), attempt.at)
        }
        return combine(queue, facts) { queue, facts ->
            if (facts.running == null && queue.counts.retained == 0L) {
                null
            } else {
                val schedulable = if (queue.blocked.isBlank()) queue.counts.schedulable.toInt() else 0
                ArticleAiActivity(
                    runningArticleId = facts.running?.article_id,
                    runningTitle = facts.running?.title,
                    retainedQueued = queue.counts.retained.toInt(),
                    schedulableQueued = schedulable,
                    retrying = if (queue.blocked.isBlank()) queue.counts.retrying.toInt() else 0,
                    nextAtMs = if (schedulable > 0) queue.nextAt else null,
                    blocked = queue.blocked,
                    historyQueued = queue.counts.history_queued.toInt(),
                    failedCount = facts.failed,
                    latestAtMs = facts.latestAtMs,
                )
            }
        }
    }

    private data class QueueSnapshot(
        val counts: com.dailysatori.shared.db.ArticleAiQueueSnapshot,
        val nextAt: Long?,
        val blocked: String,
    )

    private data class QueueFacts(
        val running: com.dailysatori.shared.db.ArticleAiRunningJobWithTitle?,
        val failed: Int,
        val latestAtMs: Long?,
    )

    /** One unresolved failure per article identity; a newer job for the same identity supersedes it. */
    fun failures(limit: Int): List<ArticleAiFailure> =
        q.articleAiFailedJobs(limit.coerceAtLeast(1).toLong()).executeAsList().map {
            ArticleAiFailure(
                jobId = it.id,
                articleId = it.article_id,
                articleTitle = it.title,
                code = it.code,
                attemptedAtMs = it.attempted_at,
            )
        }

    fun observeFailures(limit: Int): Flow<List<ArticleAiFailure>> =
        q.articleAiFailedJobs(limit.coerceAtLeast(1).toLong()).asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                rows.map {
                    ArticleAiFailure(
                        jobId = it.id,
                        articleId = it.article_id,
                        articleTitle = it.title,
                        code = it.code,
                        attemptedAtMs = it.attempted_at,
                    )
                }
            }

    fun failureCount(): Long = q.articleAiFailedCount().executeAsOne()

    /**
     * Real per-article job history. A succeeded wake is never used here: the job state and its attempt
     * time are the only source for whether the article itself finished.
     */
    fun jobHistory(states: Set<String>?, updatedSince: Long?, limit: Int): List<ArticleAiHistoryRecord> =
        q.articleAiJobHistory(
            includeAllStates = if (states == null) 1 else 0,
            states = states?.ifEmpty { setOf(HISTORY_NONE) } ?: setOf(HISTORY_NONE),
            includeAllTime = if (updatedSince == null) 1 else 0,
            updatedSince = updatedSince ?: 0L,
            limit = limit.coerceAtLeast(1).toLong(),
        ).executeAsList().map(::toHistoryRecord)

    fun observeJobHistory(
        states: Set<String>?,
        updatedSince: Long?,
        limit: Int,
    ): Flow<List<ArticleAiHistoryRecord>> =
        q.articleAiJobHistory(
            includeAllStates = if (states == null) 1 else 0,
            states = states?.ifEmpty { setOf(HISTORY_NONE) } ?: setOf(HISTORY_NONE),
            includeAllTime = if (updatedSince == null) 1 else 0,
            updatedSince = updatedSince ?: 0L,
            limit = limit.coerceAtLeast(1).toLong(),
        ).asFlow().mapToList(Dispatchers.IO).map { rows -> rows.map(::toHistoryRecord) }

    fun observeJobHistoryCount(states: Set<String>?, updatedSince: Long?): Flow<Long> =
        q.articleAiJobHistoryCount(
            includeAllStates = if (states == null) 1 else 0,
            states = states?.ifEmpty { setOf(HISTORY_NONE) } ?: setOf(HISTORY_NONE),
            includeAllTime = if (updatedSince == null) 1 else 0,
            updatedSince = updatedSince ?: 0L,
        ).asFlow().mapToOne(Dispatchers.IO)

    fun jobHistoryCount(states: Set<String>?, updatedSince: Long?): Long =
        q.articleAiJobHistoryCount(
            includeAllStates = if (states == null) 1 else 0,
            states = states?.ifEmpty { setOf(HISTORY_NONE) } ?: setOf(HISTORY_NONE),
            includeAllTime = if (updatedSince == null) 1 else 0,
            updatedSince = updatedSince ?: 0L,
        ).executeAsOne()

    private fun toHistoryRecord(row: ArticleAiJobHistory): ArticleAiHistoryRecord = ArticleAiHistoryRecord(
        jobId = row.id,
        articleId = row.article_id,
        articleTitle = row.title,
        state = row.state,
        code = row.code,
        requests = row.requests,
        atMs = row.at,
    )

    private fun historyFlag(): Long = if (historyEnabled()) 1 else 0

    private data class ActivityCore(
        val runningArticleId: Long?,
        val runningTitle: String?,
        val queued: Int,
        val retrying: Int,
        val nextAtMs: Long?,
    )

    private data class ActivityExtra(val blocked: String, val failed: Int, val latest: Long?)

    fun candidates(job: Article_ai_job) = (listOf(job.article_id) +
        q.articleAiCandidateIds(job.body_hash).executeAsList()).distinct()

    fun begin(job: Article_ai_job, now: Long): Long = transaction {
        q.beginArticleAiAttempt(job.id)
        q.addArticleAiAttempt(job.id, now)
        q.articleAiLastId().executeAsOne()
    }

    fun finish(job: Article_ai_job, state: String, code: String = "", next: Long = 0, cacheHits: Long = 0) =
        q.setArticleAiJob(state, code, next, cacheHits, job.id)

    fun audit(id: Long, outcome: String, usage: ArticleAiUsage = ArticleAiUsage()) =
        q.finishArticleAiAttempt(outcome, usage.input, usage.output, usage.cached, id)

    fun save(job: Article_ai_job, output: ArticleAiOutput, sourceTitle: String?, partial: Boolean) {
        output.summary?.let { q.putArticleAiResult(job.body_hash, SUMMARY, VERSION, TARGET, it, if (partial) 1 else 0) }
        output.translation?.let { q.putArticleAiResult(job.body_hash, TRANSLATION, VERSION, TARGET, it, if (partial) 1 else 0) }
        // The translated title is stored under the title captured before the request, never a re-read one,
        // so identical bodies with different titles and later title edits cannot pick up a wrong title.
        val titleKey = sourceTitle?.let(::articleTitleKey)?.takeIf { it.isNotEmpty() }
        output.title?.let { translated ->
            titleKey?.let { q.putArticleAiResult(job.body_hash, TITLE_PREFIX + it, VERSION, TARGET, translated, 0) }
        }
        q.markArticleAiSharedCache(cacheCount(job.body_hash, -1), job.body_hash, job.article_id)
    }

    private fun translatedTitle(title: String?, hash: String): String? =
        articleTitleKey(title).takeIf { it.isNotEmpty() }
            ?.let { result(hash, TITLE_PREFIX + it)?.markdown }

    private fun cacheCount(hash: String, articleId: Long): Long =
        if (jobs(hash).any { it.article_id == articleId && it.state == "succeeded" }) 0
        else listOf(SUMMARY, TRANSLATION).count { result(hash, it) != null }.toLong()

    /**
     * Priority of the row a request creates. A user who names the mode explicitly asks for that work even
     * when a published summary already exists, which is the only intent the paid boundary lets through;
     * a default request, a history batch and a retry keep the ordinary priority.
     */
    private fun effectivePriority(requested: ArticleAiMode?, priority: Long): Long =
        if (requested != null && priority >= MANUAL) EXPLICIT else priority

    private fun hasSummary(id: Long, hash: String) = upstream(id, hash) != null || result(hash, SUMMARY)?.partial == 0L
    private fun result(hash: String, kind: String) =
        q.articleAiResult(hash, kind, VERSION, TARGET).executeAsOneOrNull()
    private fun jobs(hash: String) = q.articleAiJobs(hash, VERSION, TARGET).executeAsList()

    private fun jobsForTitle(hash: String, titleKey: String) =
        q.articleAiJobsForTitle(hash, titleKey, VERSION, TARGET).executeAsList()

    /** A saved translation also needs the translated title of *this* source title when it is foreign. */
    private fun translationComplete(title: String?, hash: String): Boolean {
        if (result(hash, TRANSLATION)?.partial != 0L) return false
        if (articleTitleKey(title).isEmpty()) return true
        return translatedTitle(title, hash) != null
    }

    private fun missing(article: Article, mode: ArticleAiMode, body: ArticleBody): ArticleAiMode? {
        val hash = body.hash
        val summary = mode.summary && !hasSummary(article.id, hash)
        val translation = mode.translation && !translationComplete(article.title, hash)
        if (!summary && !translation) return null
        return ArticleAiMode.entries.firstOrNull { it.summary == summary && it.translation == translation }
    }

    private fun ArticleAiMode.without(other: ArticleAiMode): ArticleAiMode? {
        val summary = summary && !other.summary
        val translation = translation && !other.translation
        if (!summary && !translation) return null
        return ArticleAiMode.entries.firstOrNull { it.summary == summary && it.translation == translation }
    }

    companion object {
        private const val REPAIR_WAKE = "article_ai_wake_repair_owner"
        private const val REPAIR_AT = "article_ai_wake_repair_at"
        private const val RATE_LIMIT_UNTIL = "article_ai_rate_limit_until"
        const val HISTORY_PRIORITY = 1L
        const val NEW = 2L
        const val MANUAL = 3L

        /**
         * A request whose mode the user chose explicitly. It is the only intent that may still run after
         * a published summary arrived; every default request, history batch and retry stays below it.
         */
        const val EXPLICIT = 4L
        /** Rows per history walk page: bounds the body text one status or start request holds at once. */
        internal const val HISTORY_PAGE = 32
        internal const val HISTORY_NONE = "__no_article_history_state__"
        /** Fingerprints are fixed-length hex, so a colon cannot make two identities collide. */
        private const val HISTORY_IDENTITY_SEPARATOR = ':'
        private const val SUMMARY = "summary"
        private const val TRANSLATION = "translation"
        /** Title rows live in the shared result table, isolated by body version and exact source title. */
        private const val TITLE_PREFIX = "title:"
        private const val VERSION = 1L
        private const val TARGET = "zh-Hans"
        private const val HISTORY = "article_ai_history_enabled"
        private const val BLOCKED = "article_ai_blocked"
        private val active = setOf("queued", "running")
    }
}

/** One history candidate: the article id only, never its body, so a status refresh keeps no bodies. */
data class ArticleAiHistoryCandidate(val id: Long)

data class ArticleAiView(
    val kind: ArticleBodyKind,
    val language: ArticleLanguage,
    val units: Int,
    val summary: String?,
    val translation: String?,
    val summaryPartial: Boolean,
    val translationPartial: Boolean,
    val sourceSummary: Boolean,
    val jobState: String?,
    val jobMode: ArticleAiMode?,
    val error: String?,
    val blocked: String,
    val original: String? = null,
    val shortBody: Boolean = false,
    /** Translated title saved for this exact source title; null until such a request supplied one. */
    val translatedTitle: String? = null,
    /** The body translation is complete but this source title still needs its own translated line. */
    val titleMissing: Boolean = false,
)

/** Live reading-queue state; [queued] counts jobs that still need work, [retrying] the paid retries. */
data class ArticleAiActivity(
    val runningArticleId: Long? = null,
    val runningTitle: String? = null,
    /** Every queued job kept on disk, including history work that the switch currently parks. */
    val retainedQueued: Int = 0,
    /** Queued jobs the current switch allows and whose stored input still exists, ignoring pause. */
    val schedulableQueued: Int = 0,
    val retrying: Int = 0,
    val nextAtMs: Long? = null,
    val blocked: String = "",
    /** Queued history-priority jobs, used to tell "history paused" from a paused normal queue. */
    val historyQueued: Int = 0,
    /** Unresolved per-article failures; a succeeded wake never hides these. */
    val failedCount: Int = 0,
    /** Latest real attempt time, used for time filters and to keep an idle queue out of the list. */
    val latestAtMs: Long? = null,
) {
    val hasWork: Boolean get() = runningArticleId != null || retainedQueued > 0
    val historyOnly: Boolean get() = retainedQueued > 0 && historyQueued == retainedQueued
}

/** One real article job record for the task-center history page. */
data class ArticleAiHistoryRecord(
    val jobId: Long,
    val articleId: Long,
    val articleTitle: String?,
    val state: String,
    val code: String,
    val requests: Long,
    val atMs: Long?,
)

/** One article that really failed; the queue list links it back to the article and its reason. */
data class ArticleAiFailure(
    val jobId: Long,
    val articleId: Long,
    val articleTitle: String?,
    val code: String,
    val attemptedAtMs: Long?,
)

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
import com.dailysatori.shared.db.Article_ai_result
import com.dailysatori.shared.db.Article_ai_source
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class ArticleAiRepository(private val db: DailySatoriDatabase, private val settings: SettingRepository) {
    private val q get() = db.articleAiQueries
    fun <T> transaction(block: () -> T): T = q.transactionWithResult { block() }

    fun record(article: Article, remote: RemoteArticle) {
        val old = q.getArticleAiSource(article.id).executeAsOneOrNull()
        val candidate = analyzeArticleBody(remote.content, remote.bodyKind, analyzeIncomplete = true)
        // A recurring feed preview or error does not invalidate a previously verified full version.
        val original = article.reusableOriginalBody()
        val body = if (old?.body_kind == ArticleBodyKind.BODY.name && candidate.kind != ArticleBodyKind.BODY)
            analyzeArticleBody(original).takeIf { it.hash == old.body_hash }
                ?: analyzeArticleBody(original, remote.bodyKind, analyzeIncomplete = true)
        else analyzeArticleBody(original, remote.bodyKind, analyzeIncomplete = true)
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
            cleanNewsExcerpt(remote.summary, article.title), body.markdown, article.title, origin,
            publisherSummaryMaxChars(origin),
        )
        q.putArticleAiSource(article.id, body.hash, body.kind.name, summary ?: upstream(article.id, body.hash),
            cacheCount(body.hash, article.id))
    }

    fun keepVerifiedOriginal(articleId: Long): Boolean =
        q.getArticleAiSource(articleId).executeAsOneOrNull()?.body_kind == ArticleBodyKind.BODY.name

    fun input(article: Article): ArticleBody =
        input(article.id, article.title, article.reusableOriginalBody(), article.original_markdown_content)

    /** The same analysis for a caller that holds only the stored snapshot of one article row. */
    private fun input(id: Long, title: String?, original: String?, storedOriginal: String?): ArticleBody =
        input(q.getArticleAiSource(id).executeAsOneOrNull(), title, original, storedOriginal)

    private fun input(source: Article_ai_source?, title: String?, original: String?, storedOriginal: String?): ArticleBody {
        val kind = source?.body_kind?.let(ArticleBodyKind::valueOf) ?: legacyKind(original, storedOriginal)
        val raw = analyzeArticleBody(original, kind, analyzeIncomplete = true)
        if (raw.kind != ArticleBodyKind.PREVIEW) return raw
        // Keep the cache identity of older previews while excluding presentation noise from the paid input.
        val preview = cleanNewsExcerpt(raw.markdown, title)
        val sameSummary = source?.upstream_summary?.takeIf {
            preview != null && publisherSummaryPlain(withoutPublisherSummaryLabels(preview)) == publisherSummaryPlain(it)
        }
        return analyzeArticleBody(sameSummary ?: preview, kind, analyzeIncomplete = true).copy(hash = raw.hash)
    }

    internal fun titleKey(title: String?, body: ArticleBody) =
        articleTitleKey(title, standalone = !body.manualProcessable())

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

    private fun upstream(id: Long, hash: String): String? =
        upstream(q.getArticleAiSource(id).executeAsOneOrNull(), hash)

    private fun upstream(source: Article_ai_source?, hash: String): String? {
        if (source == null) return null
        // Preview snapshots stored before fingerprinting kept an empty body hash; do not drop their
        // publisher summary just because the fingerprint is now derived from the preview text.
        val usable = source.body_hash == hash || (source.body_hash.isEmpty() && source.body_kind != ArticleBodyKind.BODY.name)
        return source.takeIf { usable }?.upstream_summary
    }

    internal fun listInput(article: Article, body: ArticleBody): ArticleBody =
        listInput(article.id, article.title, article.original_markdown_content, body)

    private fun listInput(id: Long, title: String?, snapshot: String?, body: ArticleBody): ArticleBody =
        listInput(upstream(id, body.hash), title, snapshot, body)

    private fun listInput(upstream: String?, title: String?, snapshot: String?, body: ArticleBody): ArticleBody {
        val excerptSource = upstream ?: articleSourceExcerpt(snapshot)?.takeIf {
            it.length <= PUBLISHER_SUMMARY_INLINE_MAX_CHARS && !body.markdown.contains(it, ignoreCase = true)
        }
        val text = cleanNewsExcerpt(excerptSource, title)
        val excerpt = analyzeArticleBody(text, ArticleBodyKind.SOURCE_SUMMARY, analyzeIncomplete = true)
        // A source summary may be the entire preview; do not translate those paragraphs twice.
        val foreign = excerpt.markdown.takeIf {
            excerpt.language == ArticleLanguage.FOREIGN &&
                (body.markdown.length > PUBLISHER_SUMMARY_INLINE_MAX_CHARS * 2 ||
                    it != cleanNewsExcerpt(body.markdown, title))
        }.orEmpty()
        return excerpt.copy(markdown = foreign, hash = LIST_PREFIX + excerpt.hash.takeIf { foreign.isNotEmpty() }.orEmpty())
    }

    internal fun enqueueList(
        article: Article, priority: Long, listFirst: Boolean, redo: Boolean,
    ): Long? {
        val body = input(article)
        val list = listInput(article, body)
        val titleKey = titleKey(article.title, body)
        val jobs = jobsForTitle(list.hash, titleKey)
        val title = titleKey.isNotEmpty() && (redo || readingTitle(article, body, list) == null) &&
            (listFirst && body.kind == ArticleBodyKind.BODY || body.language != ArticleLanguage.FOREIGN ||
                !body.manualProcessable() || list.markdown.isNotEmpty() || jobs.isNotEmpty())
        val excerpt = list.markdown.isNotEmpty() && (redo || result(list.hash, TRANSLATION)?.partial != 0L)
        if (!title && !excerpt) return null
        if (jobs.any { it.state == "running" }) return null
        val queued = jobs.firstOrNull { it.state == "queued" }
        if (queued != null) {
            if (!canPromote(queued, priority)) return null
            q.setQueuedArticleAiPriority(if (priority == MANUAL) effectivePriority(ArticleAiMode.TRANSLATION, priority, redo)
                else priority, queued.id)
            return queued.id
        }
        if (priority != MANUAL && jobs.any { it.state == "failed" }) return null
        if (q.getArticleAiSource(article.id).executeAsOneOrNull() == null)
            q.putArticleAiSource(article.id, body.hash, body.kind.name, null, 0L)
        q.addArticleAiJob(article.id, list.hash, titleKey, ArticleAiMode.TRANSLATION.name, VERSION, TARGET,
            if (redo) REDO else priority)
        return q.articleAiLastId().executeAsOne()
    }

    fun view(article: Article): ArticleAiView {
        val source = q.getArticleAiSource(article.id).executeAsOneOrNull()
        val body = input(source, article.title, article.reusableOriginalBody(), article.original_markdown_content)
        val upstream = upstream(source, body.hash)
        val list = listInput(upstream, article.title, article.original_markdown_content, body)
        val summary = result(body.hash, SUMMARY)
        val translation = result(body.hash, TRANSLATION)
        val previewInput = listPreviewInput(article.title, body, list, upstream)
        val preview = previewInput.preview(summary, translation, ::result)
        val sourceIntro = articleSourceExcerpt(article.original_markdown_content)
        val excerptTranslation = preview.excerptTranslation
        val titleKey = titleKey(article.title, body)
        val titleJobs = readingJobs(body, list, titleKey).filter {
            it.state != "failed" || work(it, article, body, list).needed
        }
        val job = titleJobs.firstOrNull { it.state == "running" } ?: titleJobs.firstOrNull { it.state == "queued" }
            ?: titleJobs.firstOrNull { it.state == "failed" } ?: titleJobs.maxByOrNull { it.id }
        val translatedTitle = preview.translatedTitle
        val titleMissing = translation?.partial == 0L && translatedTitle == null &&
            titleKey.isNotEmpty()
        val introIsSummary = previewInput.upstream != null
        return ArticleAiView(body.kind, body.language, body.units,
            preview.summary, preview.translation, summary?.partial == 1L && !introIsSummary, translation?.partial == 1L, introIsSummary,
            job?.state, job?.mode?.let(ArticleAiMode::valueOf), job?.code, settings.get(BLOCKED).orEmpty(),
            article.reusableOriginalBody() ?: sourceIntro,
            body.isShort, translatedTitle, titleMissing,
            canTranslate = titleKey.isNotEmpty() || list.markdown.isNotEmpty() ||
                body.manualProcessable() && body.language != ArticleLanguage.CHINESE,
            excerptTranslation = excerptTranslation, sourceIntroduction = sourceIntro,
            translationPending = (body.manualProcessable() && body.language != ArticleLanguage.CHINESE &&
                translation?.partial != 0L) || (list.markdown.isNotEmpty() && excerptTranslation == null) ||
                (titleKey.isNotEmpty() && translatedTitle == null))
    }

    /** Two indexed reads per chunk. Queue state and settings are only needed by the detail view. */
    fun observeListPreviews(articles: List<Article>): Flow<Map<Long, ArticleAiListPreview>> {
        if (articles.isEmpty()) return flowOf(emptyMap())
        // Bound SQLite parameters when the reader has loaded multiple pages.
        val chunks = articles.chunked(100).map(::observeListPreviewChunk)
        return combine(chunks) { previews -> buildMap { previews.forEach { putAll(it) } } }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeListPreviewChunk(articles: List<Article>): Flow<Map<Long, ArticleAiListPreview>> =
        q.articleAiSourcesForPage(articles.map { it.id }).asFlow().mapToList(Dispatchers.IO)
            .distinctUntilChangedBy { rows -> rows.map { it.copy(cache_hits = 0L) } }
            .flatMapLatest { sources ->
                val byId = sources.associateBy { it.article_id }
                val inputs = articles.associate { article ->
                    currentCoroutineContext().ensureActive()
                    val source = byId[article.id]
                    val body = input(source, article.title, article.reusableOriginalBody(), article.original_markdown_content)
                    val upstream = upstream(source, body.hash)
                    val list = listInput(upstream, article.title, article.original_markdown_content, body)
                    article.id to listPreviewInput(article.title, body, list, upstream)
                }
                val hashes = inputs.values.flatMap { listOf(it.bodyHash, it.listHash) }.distinct()
                val kinds = (listOf(SUMMARY, TRANSLATION) + inputs.values.mapNotNull { it.titleKind }).distinct()
                q.articleAiResultsForPage(hashes, kinds, VERSION, TARGET).asFlow().mapToList(Dispatchers.IO)
                    .distinctUntilChanged().map { results ->
                        val byKey = results.associateBy { it.body_hash to it.kind }
                        inputs.mapValues { (_, input) ->
                            currentCoroutineContext().ensureActive()
                            input.preview(byKey[input.bodyHash to SUMMARY], byKey[input.bodyHash to TRANSLATION]) { hash, kind ->
                                byKey[hash to kind]
                            }
                        }
                    }
            }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun listPreviewInput(title: String?, body: ArticleBody, list: ArticleBody, upstream: String?): ListPreviewInput {
        val cleaned = cleanNewsExcerpt(upstream, title)
        return ListPreviewInput(body.hash, list.hash, translatedTitleKind(title), cleaned,
            body.kind == ArticleBodyKind.PREVIEW && body.markdown == cleaned)
    }

    private data class ListPreviewInput(
        val bodyHash: String,
        val listHash: String,
        val titleKind: String?,
        val upstream: String?,
        val previewIsWholeBody: Boolean,
    ) {
        fun preview(
            summary: Article_ai_result?, translation: Article_ai_result?,
            lookup: (String, String) -> Article_ai_result?,
        ): ArticleAiListPreview {
            val excerptTranslation = lookup(listHash, TRANSLATION)?.markdown
                ?: translation?.takeIf { it.partial == 0L && previewIsWholeBody }?.markdown
            val title = titleKind?.let { lookup(listHash, it)?.markdown ?: lookup(bodyHash, it)?.markdown }
            return ArticleAiListPreview(
                translatedTitle = title,
                summary = upstream?.let { excerptTranslation ?: it } ?: summary?.markdown,
                translation = translation?.markdown,
                excerptTranslation = excerptTranslation,
            )
        }
    }

    fun observe(id: Long, article: () -> Article?): Flow<ArticleAiView?> =
        q.articleAiObserve(id).asFlow().mapToOneOrNull(Dispatchers.IO).map { article()?.let(::view) }

    fun observeResultChanges() = q.articleAiResultChanges().asFlow().mapToOne(Dispatchers.IO)

    fun plan(article: Article): ArticleAiMode? = plan(article, input(article))

    /** Same decision as [plan], on a body snapshot the caller already analysed for this article. */
    private fun plan(article: Article, body: ArticleBody): ArticleAiMode? =
        plan(article.id, article.title, body)

    private fun plan(articleId: Long, title: String?, body: ArticleBody): ArticleAiMode? {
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
            if (requested == ArticleAiMode.SUMMARY && upstream(article.id, body.hash) != null)
                return@transaction null
            if (requested == ArticleAiMode.TRANSLATION && body.language == ArticleLanguage.CHINESE)
                return@transaction null
            // Queue, merge, promotion and failure gating all use the title identity of this request.
            val titleKey = titleKey(article.title, body)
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
                    if (queued == null || !canPromote(queued, priority)) return@transaction null
                    q.setQueuedArticleAiPriority(priority, queued.id)
                    return@transaction queued.id
                }
            }
            if (priority != MANUAL && previous.any { it.state == "failed" }) return@transaction null
            val mode = requested ?: plan(article, body)
                ?: forcedMode(article, body).takeIf { priority == MANUAL }
                ?: return@transaction null
            val needed = if (redo) mode else missing(article, mode, body) ?: return@transaction null
            // A live request already produces a fresh result for the fields it owns. Save at most
            // one follow-up for uncovered fields; clicks for the same running mode cost nothing.
            val uncovered = running?.mode?.let(ArticleAiMode::valueOf)?.let { needed.without(it) }
            val intent = if (running == null) needed else uncovered ?: return@transaction null
            val storedSource = q.getArticleAiSource(article.id).executeAsOneOrNull()
            if (storedSource == null || storedSource.body_hash != body.hash)
                q.putArticleAiSource(article.id, body.hash, body.kind.name, storedSource?.upstream_summary,
                    cacheCount(body.hash, article.id))
            if (queued != null) {
                if (queued.requests == 0L) {
                    val nextPriority = effectivePriority(requested, priority, redo)
                    val nextMode = if (!redo && intent == ArticleAiMode.TRANSLATION &&
                        ArticleAiMode.valueOf(queued.mode).summary) ArticleAiMode.BOTH else intent
                    if (queued.mode == nextMode.name && queued.priority == nextPriority) return@transaction null
                    q.replaceQueuedArticleAiIntent(article.id, titleKey, nextMode.name, nextPriority, queued.id)
                    return@transaction queued.id
                }
                // Promotion must keep a queued retry's existing backoff and attempt count.
                q.setQueuedArticleAiPriority(effectivePriority(requested, priority, redo), queued.id)
                return@transaction queued.id
            }
            q.addArticleAiJob(article.id, body.hash, titleKey, intent.name, VERSION, TARGET,
                effectivePriority(requested, priority, redo))
            q.articleAiLastId().executeAsOne()
        }

    private fun forcedMode(article: Article, body: ArticleBody): ArticleAiMode? {
        if (!body.manualProcessable()) return null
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
                val body = input(row.id, title, row.original_markdown_content?.let(::storedOriginalBody),
                    row.original_markdown_content)
                val titleKey = titleKey(title, body)
                val bodyJobs = jobsForTitle(body.hash, titleKey)
                val bodyPending = plan(row.id, title, body) != null && bodyJobs.isEmpty()
                val list = listInput(row.id, title, row.original_markdown_content, body)
                val listPending = (list.markdown.isNotBlank() && !hasTranslation(list.hash) ||
                    titleKey.isNotEmpty() && (body.language != ArticleLanguage.FOREIGN || !body.manualProcessable()) &&
                    translatedTitle(title, body.hash) == null && translatedTitle(title, list.hash) == null) &&
                    jobsForTitle(list.hash, titleKey).isEmpty()
                if (!bodyPending && !listPending) continue
                // The newest article of one fingerprint/title identity wins, and only a retained candidate
                // claims the identity, exactly like the previous distinctBy over the whole filtered list.
                if (seen.add((if (bodyPending) body.hash else list.hash) + HISTORY_IDENTITY_SEPARATOR + titleKey))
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
    internal fun restoreUnsentConfigurationJobs() = q.restoreUnsentArticleAiConfigurationJobs()
    internal fun recentBackfill(now: Long, admit: (Long) -> Boolean) {
        val day = now / DAY_MS
        val sameDay = settings.get(RECENT_DAY)?.toLongOrNull() == day
        var admitted = (if (sameDay) settings.get(RECENT_ADMITTED)?.toIntOrNull() else null) ?: 0
        var cursor = settings.get(RECENT_CURSOR)?.toLongOrNull() ?: Long.MAX_VALUE
        if (admitted >= 16 || (cursor == 0L && sameDay)) return
        if (cursor == 0L) cursor = Long.MAX_VALUE
        val ids = q.articleAiRecentIds(cursor, now - RECENT_WINDOW_MS).executeAsList()
        for (id in ids) {
            cursor = id
            if (admit(id)) admitted++
            if (admitted >= 16) break
        }
        settings.upsert(RECENT_DAY, day.toString())
        settings.upsert(RECENT_ADMITTED, admitted.toString())
        settings.upsert(RECENT_CURSOR, (if (ids.isEmpty()) 0L else cursor).toString())
    }
    fun recover() = q.interruptArticleAiJobs()
    fun pick(now: Long, allowHistory: Boolean = true) =
        q.pickArticleAiJob(if (allowHistory && historyEnabled()) 1 else 0, now).executeAsOneOrNull()

    fun nextTime(allowHistory: Boolean = true) =
        q.articleAiNextTime(if (allowHistory && historyEnabled()) 1 else 0).executeAsOne().MIN

    internal fun historicalAttemptsSince(dayStart: Long) =
        q.articleAiHistoricalAttemptsSince(dayStart).executeAsOne()

    internal fun isolateOldAutomatic(now: Long) {
        q.isolateOldAutomaticArticleAiJobs(now - DAY_MS)
        q.isolateExpiredRecentArticleAiJobs(now - RECENT_WINDOW_MS)
    }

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
        pendingFailures(q.articleAiFailedJobs(limit.coerceAtLeast(1).toLong()).executeAsList())

    fun observeFailures(limit: Int): Flow<List<ArticleAiFailure>> =
        combine(q.articleAiFailedJobs(limit.coerceAtLeast(1).toLong()).asFlow().mapToList(Dispatchers.IO),
            observeResultChanges()) { rows, _ -> pendingFailures(rows) }
            .flowOn(Dispatchers.IO)

    private fun pendingFailures(rows: List<com.dailysatori.shared.db.ArticleAiFailedJobs>): List<ArticleAiFailure> =
        rows.mapNotNull { row ->
            val article = db.dailySatoriQueries.selectArticleById(row.article_id).executeAsOneOrNull()
                ?: return@mapNotNull null
            if (findFailedReading(article, row.id) == null) return@mapNotNull null
            ArticleAiFailure(row.id, row.article_id, row.title, row.code, row.attempted_at)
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
        val titleKey = sourceTitle?.let { articleTitleKey(it, standalone = true) }?.takeIf { it == job.title_key && it.isNotEmpty() }
        output.title?.let { translated ->
            titleKey?.let { q.putArticleAiResult(job.body_hash, TITLE_PREFIX + it, VERSION, TARGET, translated, 0) }
        }
        q.markArticleAiSharedCache(cacheCount(job.body_hash, -1), job.body_hash, job.article_id)
    }

    private fun translatedTitle(title: String?, hash: String): String? =
        translatedTitleKind(title)?.let { result(hash, it)?.markdown }

    private fun translatedTitleKind(title: String?): String? =
        articleTitleKey(title, standalone = true).takeIf { it.isNotEmpty() }?.let { TITLE_PREFIX + it }

    private fun cacheCount(hash: String, articleId: Long): Long =
        if (jobs(hash).any { it.article_id == articleId && it.state == "succeeded" }) 0
        else listOf(SUMMARY, TRANSLATION).count { result(hash, it) != null }.toLong()

    private fun effectivePriority(requested: ArticleAiMode?, priority: Long, redo: Boolean): Long = when {
        redo -> REDO
        requested != null && priority == MANUAL -> EXPLICIT
        else -> priority
    }

    private fun canPromote(job: Article_ai_job, priority: Long): Boolean = when (priority) {
        RECENT -> job.priority == HISTORY_PRIORITY && job.requests == 0L
        MANUAL, READING -> job.priority !in MANUAL..REDO && job.priority != priority
        else -> false
    }

    private fun hasSummary(id: Long, hash: String) = upstream(id, hash) != null || result(hash, SUMMARY)?.partial == 0L
    private fun result(hash: String, kind: String) =
        q.articleAiResult(hash, kind, VERSION, TARGET).executeAsOneOrNull()
    private fun jobs(hash: String) = q.articleAiJobs(hash, VERSION, TARGET).executeAsList()

    private fun jobsForTitle(hash: String, titleKey: String) =
        q.articleAiJobsForTitle(hash, titleKey, VERSION, TARGET).executeAsList()

    private fun latestJob(hash: String, titleKey: String) =
        jobsForTitle(hash, titleKey).let { jobs -> jobs.firstOrNull { it.state in active } ?: jobs.firstOrNull() }

    private fun readingJobs(body: ArticleBody, list: ArticleBody, titleKey: String) =
        listOfNotNull(latestJob(body.hash, titleKey), latestJob(list.hash, titleKey))

    internal fun retryFailed(article: Article, failedId: Long?): Long? {
        val failed = findFailedReading(article, failedId) ?: return null
        finish(failed, "queued")
        q.setQueuedArticleAiPriority(if (failed.priority == REDO) REDO else EXPLICIT, failed.id)
        return failed.id
    }

    private fun findFailedReading(article: Article, failedId: Long?): Article_ai_job? {
        val body = input(article)
        val list = listInput(article, body)
        return readingJobs(body, list, titleKey(article.title, body)).firstOrNull {
            it.state == "failed" && (failedId == null || failedId == it.id) && work(it, article, body, list).needed
        }
    }

    internal fun work(job: Article_ai_job, article: Article, body: ArticleBody, list: ArticleBody): ReadingWork {
        val mode = ArticleAiMode.valueOf(job.mode)
        val isList = job.body_hash.startsWith(LIST_PREFIX)
        val source = if (isList) list else body
        val redo = job.priority == REDO
        // A persisted list job owns the heading even if its answer was lost. A later body job
        // must neither try it again automatically nor redo it in parallel with the list job.
        val listOwnsTitle = latestJob(list.hash, job.title_key) != null
        val title = article.title?.takeIf {
            mode.translation && job.title_key.isNotEmpty() && isList == listOwnsTitle &&
                (redo || readingTitle(article, body, list) == null)
        }
        return ReadingWork(
            mode.summary && !hasUpstreamSummary(article.id, body.hash) && (redo || !hasSummary(article.id, body.hash)),
            mode.translation && source.manualProcessable() && (redo || !hasTranslation(source.hash)),
            title,
        )
    }

    internal data class ReadingWork(val summary: Boolean, val translation: Boolean, val title: String?) {
        val needed get() = summary || translation || title != null
    }

    internal fun readingTitle(article: Article, body: ArticleBody, list: ArticleBody = listInput(article, body)): String? =
        translatedTitle(article.title, list.hash) ?: translatedTitle(article.title, body.hash)

    internal fun hasTranslation(hash: String) = result(hash, TRANSLATION)?.partial == 0L

    internal fun savedSection(key: String): ArticleAiOutput = ArticleAiOutput(
        result(key, SUMMARY)?.markdown, result(key, TRANSLATION)?.markdown, ArticleAiUsage(),
        result(key, TITLE_PREFIX)?.markdown,
    )

    internal fun saveSection(key: String, output: ArticleAiOutput) {
        output.summary?.let { q.putArticleAiResult(key, SUMMARY, VERSION, TARGET, it, 0) }
        output.translation?.let { q.putArticleAiResult(key, TRANSLATION, VERSION, TARGET, it, 0) }
        output.title?.let { q.putArticleAiResult(key, TITLE_PREFIX, VERSION, TARGET, it, 0) }
    }

    private fun translationComplete(title: String?, hash: String): Boolean =
        hasTranslation(hash) && (articleTitleKey(title).isEmpty() || translatedTitle(title, hash) != null)

    private fun missing(article: Article, mode: ArticleAiMode, body: ArticleBody): ArticleAiMode? {
        val hash = body.hash
        val summary = mode.summary && !hasSummary(article.id, hash)
        val translation = mode.translation && (!hasTranslation(hash) ||
            articleTitleNeedsTranslation(article.title) && readingTitle(article, body) == null)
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
        private const val RECENT_DAY = "article_ai_recent_day"
        private const val RECENT_CURSOR = "article_ai_recent_cursor"
        private const val RECENT_ADMITTED = "article_ai_recent_admitted"
        private const val DAY_MS = 86_400_000L
        internal const val RECENT_WINDOW_MS = 7 * DAY_MS
        const val HISTORY_PRIORITY = 1L
        const val NEW = 2L
        const val MANUAL = 3L

        const val EXPLICIT = 4L
        internal const val REDO = 5L
        internal const val READING = 6L
        internal const val RECENT = 7L
        internal const val LIST_PREFIX = "list:"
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

data class ArticleAiListPreview(
    val translatedTitle: String?,
    val summary: String?,
    val translation: String?,
    val excerptTranslation: String?,
)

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
    val canTranslate: Boolean = false,
    val excerptTranslation: String? = null,
    val translationPending: Boolean = false,
    val sourceIntroduction: String? = null,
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

package com.dailysatori.service.unifiednews

import co.touchlab.kermit.Logger
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.REMOTE_PROCESSING_READY
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiPurpose
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteDigest
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.Remote_article_sync_item
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import com.dailysatori.service.ai.AiQueueWaitTimeout
import com.dailysatori.service.ai.AiHttpFailure
import com.dailysatori.service.ai.AiRequestObserver
import com.dailysatori.service.ai.monotonicElapsed
import com.dailysatori.service.ai.withAiCallDeadline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import com.dailysatori.service.hotnews.HotNewsService

const val UNIFIED_NEWS_EMPTY_MESSAGE = "当前时间窗口暂无足够可靠的新闻内容可总结"
const val UNIFIED_NEWS_SYNC_NO_MATERIAL_MESSAGE = "远程来源未同步完成，当前时间窗口没有可用于生成的内容"

class UnifiedNewsSummaryService(
    private val aiService: AiService,
    private val aiConfigService: AiConfigService,
    private val articleRepo: ArticleRepository,
    private val remoteNewsSourceRepo: RemoteNewsSourceRepository,
    private val remoteArticleSyncRepo: RemoteArticleSyncRepository,
    private val summaryRepo: UnifiedNewsSummaryRepository,
    private val hotNews: HotNewsService? = null,
    /**
     * Factory for the monotonic elapsed clock; a fresh mark per [generate] call keeps production semantics
     * while letting tests advance the spent budget deterministically.
     */
    private val elapsedFactory: () -> () -> Long = ::monotonicElapsed,
) {
    private val log = Logger.withTag("UnifiedNewsSummary")

    /**
     * [persistGuard] fences the execution before AI admission, again before sending, and at writeback.
     */
    suspend fun generate(
        window: UnifiedNewsWindow,
        force: Boolean = false,
        ignoreSourceTimeFilter: Boolean = false,
        persistGuard: (() -> Boolean)? = null,
        aiSummaryBudgetMs: Long = DEFAULT_AI_SUMMARY_BUDGET_MS,
        /** null: authoritative empty is allowed; otherwise an empty read is a sync failure. */
        retryIfSyncUnavailable: Boolean? = null,
        keepSuccessfulOnNoMaterial: Boolean = false,
        generationTaskId: Long? = null,
        onStage: (suspend (String) -> Unit)? = null,
    ): UnifiedNewsGenerationResult {
        // One monotonic budget for the whole call, started here so collection time is charged to it too.
        val elapsed = elapsedFactory()
        if (!force && hasSuccessfulSummary(window)) {
            return UnifiedNewsGenerationResult(true, UnifiedNewsSummaryStatus.SUCCESS)
        }

        val warnings = mutableListOf<String>()
        if (retryIfSyncUnavailable != null) warnings += "部分远程来源同步未完成，本次仅使用已有可用内容"
        val sources = try {
            collectSources(window, warnings, ignoreSourceTimeFilter)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            log.w(e) { "Unified news source collection failed" }
            return saveFailure(window, emptyList(), warnings, "新闻来源收集失败，请稍后重试",
                persistGuard = persistGuard, keepSuccessful = keepSuccessfulOnNoMaterial)
        }
        val preparedSources = prepareUnifiedNewsSources(sources)
        if (preparedSources.isEmpty()) {
            return if (retryIfSyncUnavailable == null) {
                persistEmpty(window, warnings, persistGuard, keepSuccessfulOnNoMaterial)
            } else {
                val failure = saveFailure(window, emptyList(), warnings, UNIFIED_NEWS_SYNC_NO_MATERIAL_MESSAGE,
                    retryable = retryIfSyncUnavailable, persistGuard = persistGuard,
                    keepSuccessful = keepSuccessfulOnNoMaterial)
                if (failure.exit == null) failure.copy(exit = UnifiedNewsGenerationExit.NO_MATERIAL) else failure
            }
        }
        // Collection is done: the task can report its first stage before any AI wait begins.
        notifyStage(onStage, UNIFIED_NEWS_STAGE_COLLECTED)

        val config = aiConfigService.getConfig(AiPurpose.EXTERNAL_CONTENT)
        if (config == null) {
            return saveFailure(window, preparedSources, warnings, "请先配置默认 AI 服务", retryable = false, persistGuard = persistGuard)
        }

        notifyStage(onStage, UNIFIED_NEWS_STAGE_AI_WAITING)
        if (persistGuard?.invoke() == false) return supersededResult()
        // What is left after collection, minus the margin kept for validation and persisting. This is a
        // budget for admission+request only: with the default 150s a queued request may get less than the
        // inner 120s request timeout, and that is an accepted, explainable outcome rather than silent truncation.
        // Scaled so a short injectable budget keeps the same shape: 150s keeps 15s back, 900ms keeps 90ms.
        val persistMarginMs = minOf(PERSIST_MARGIN_MS, aiSummaryBudgetMs / 10)
        val minSendMs = minOf(MIN_SEND_BUDGET_MS, aiSummaryBudgetMs / 20)
        val aiBudgetMs = aiSummaryBudgetMs - elapsed() - persistMarginMs
        if (aiBudgetMs < minSendMs) {
            // Nothing was sent and nothing failed: the next run continues with a fresh budget.
            return UnifiedNewsGenerationResult(
                success = false,
                status = UnifiedNewsSummaryStatus.FAILED,
                message = "本次收集耗时较长，AI 生成预算不足，稍后自动继续",
                retryable = true,
                deferred = true,
            )
        }
        val content = try {
            // One execution budget for the whole AI call: [withAiCallDeadline] only carries the admission
            // deadline, so this single timeout is what actually bounds collection-to-generated work.
            // withTimeoutOrNull marks *our* budget explicitly, so an inner timeout/cancellation keeps its
            // existing meaning (an external cancellation is never converted into a retryable failure).
            coroutineScope {
                // Real AI lifecycle stages come from the existing observer; the collector keeps stage order and
                // reports each one as it happens, without polling or a second tracking system.
                val stages = Channel<String>(Channel.UNLIMITED)
                // This scope owns the real AI call: a stage sink that reports cancellation (a lost lease) must
                // stop that call, not merely stop reporting. Ordinary sink errors stay advisory.
                val aiScope = this
                val collector = launch {
                    for (stage in stages) {
                        try {
                            onStage?.invoke(stage)
                        } catch (cancelled: CancellationException) {
                            aiScope.cancel(cancelled)
                            throw cancelled
                        } catch (_: Exception) {
                            // Observability only; the business result and its persist/lease guard are unaffected.
                        }
                    }
                }
                try {
                    withTimeoutOrNull(aiBudgetMs.coerceAtLeast(1L)) {
                        withAiCallDeadline(aiBudgetMs, admissionCapMs = AI_SUMMARY_ADMISSION_CAP_MS) {
                            withContext(AiRequestObserver(
                                state = { state -> stages.trySend("ai_" + state) },
                                beforeSend = {
                                    if (persistGuard?.invoke() == false) throw SupersededNewsCall()
                                    stages.trySend("ai_permit")
                                },
                            )) {
                                if (persistGuard?.invoke() == false) throw SupersededNewsCall()
                                aiService.summarize(
                                    content = buildUnifiedNewsPrompt(window, preparedSources),
                                    systemPrompt = "你是 Daily Satori 的新闻编辑，请输出可靠、克制且带引用的中文 Markdown 汇总。",
                                    apiAddress = config.api_address,
                                    apiToken = config.api_token,
                                    modelName = config.model_name,
                                    provider = config.provider,
                                    purpose = AiPurpose.EXTERNAL_CONTENT,
                                )
                            }
                        }
                    }
                } finally {
                    stages.close()
                    collector.join()
                }
            }
        } catch (_: SupersededNewsCall) {
            currentCoroutineContext().ensureActive()
            return supersededResult()
        } catch (timeout: TimeoutCancellationException) {
            // A known inner AI request timeout, not a system cancellation: only explain it while this run is
            // still active. A real parent/system cancellation rethrows from ensureActive().
            currentCoroutineContext().ensureActive()
            return saveFailure(window, preparedSources, warnings, "AI 生成超时，请稍后重试",
                retryable = true, persistGuard = persistGuard)
        } catch (deferred: AiQueueWaitTimeout) {
            if (persistGuard?.invoke() == false) return supersededResult()
            // Congestion sent nothing: report a deferral, never a failure, and keep any saved content.
            return UnifiedNewsGenerationResult(
                success = false,
                status = UnifiedNewsSummaryStatus.FAILED,
                message = deferred.message,
                retryable = true,
                deferred = true,
            )
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            log.w(e) { "Unified news AI generation failed" }
            return saveFailure(
                window, preparedSources, warnings, aiGenerationFailureMessage(e),
                retryable = unifiedNewsAiFailureIsRetryable(e), persistGuard = persistGuard,
            )
        }

        if (content == null) {
            return saveFailure(window, preparedSources, warnings, "AI 生成超时，请稍后重试",
                retryable = true, persistGuard = persistGuard)
        }
        val sanitizedContent = sanitizeGeneratedUnifiedNewsContent(content, preparedSources)
        if (!hasValidCitationTokens(sanitizedContent, preparedSources)) {
            return saveFailure(
                window, preparedSources, warnings, "AI 返回内容缺少有效来源引用，请稍后重试",
                retryable = false, persistGuard = persistGuard,
            )
        }
        val hotRefs = preparedSources.filter { it.sourceType == UnifiedNewsSourceType.HOT_NEWS }.map { it.refKey }.toSet()
        if (hotRefs.isNotEmpty() && citationTokens(sanitizedContent).none { it in hotRefs }) {
            return saveFailure(
                window, preparedSources, warnings, "AI 返回内容缺少有效热点引用，请稍后重试",
                retryable = false, persistGuard = persistGuard,
            )
        }
        notifyStage(onStage, UNIFIED_NEWS_STAGE_VALIDATED)
        val persisted = persistSuccess(window, preparedSources, warnings, sanitizedContent, persistGuard, generationTaskId)
        if (persisted.success) notifyStage(onStage, UNIFIED_NEWS_STAGE_PERSISTED)
        return persisted
    }

    suspend fun generateDaily(
        force: Boolean = false,
        ignoreSourceTimeFilter: Boolean = false,
        now: Instant = Clock.System.now(),
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
        persistGuard: (() -> Boolean)? = null,
        aiSummaryBudgetMs: Long = DEFAULT_AI_SUMMARY_BUDGET_MS,
        retryIfSyncUnavailable: Boolean? = null,
        keepSuccessfulOnNoMaterial: Boolean = false,
        generationTaskId: Long? = null,
        onStage: (suspend (String) -> Unit)? = null,
    ): UnifiedNewsGenerationResult {
        val window = dailyUnifiedNewsWindowFor(now, timeZone)
        require(window.key == UnifiedNewsWindowKey.DAILY)
        return generate(
            window = window,
            force = force,
            ignoreSourceTimeFilter = ignoreSourceTimeFilter,
            persistGuard = persistGuard,
            aiSummaryBudgetMs = aiSummaryBudgetMs,
            generationTaskId = generationTaskId,
            onStage = onStage,
            retryIfSyncUnavailable = retryIfSyncUnavailable,
            keepSuccessfulOnNoMaterial = keepSuccessfulOnNoMaterial,
        )
    }

    /** Execution-time idempotency input: when the newest successful summary was produced. */
    fun latestSuccessfulGeneratedAt(): Long? =
        summaryRepo.getLatestSuccessful()?.let { it.generated_at ?: it.updated_at }

    private fun hasSuccessfulSummary(window: UnifiedNewsWindow): Boolean =
        summaryRepo.getByWindow(window.summaryDate, window.key.value)?.status == UnifiedNewsSummaryStatus.SUCCESS.value

    private suspend fun collectSources(
        window: UnifiedNewsWindow,
        warnings: MutableList<String>,
        ignoreSourceTimeFilter: Boolean,
    ): List<UnifiedNewsSourceItem> {
        val sources = mutableListOf<UnifiedNewsSourceItem>()
        val refCounts = mutableMapOf<String, Int>()
        addSources(sources, refCounts, collectConfiguredRemoteArticles(window, warnings, ignoreSourceTimeFilter))
        addSources(sources, refCounts, collectLocalFavorites(window))
        try {
            addSources(sources, refCounts, hotNews?.summarySources().orEmpty())
            if (hotNews?.boards?.value?.any { it.error != null } == true) {
                warnings += "部分平台热榜暂时不可用，本次汇总基于已获取内容生成"
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { warnings += "部分平台热榜暂时不可用，本次汇总基于已获取内容生成" }
        return sources
    }

    private fun collectLocalFavorites(window: UnifiedNewsWindow): List<UnifiedNewsSourceItem> =
        articleRepo.getFavoritesByDateRangeSync(window.startMs, window.endMs).map { it.toUnifiedSource() }

    private fun collectConfiguredRemoteArticles(
        window: UnifiedNewsWindow,
        warnings: MutableList<String>,
        ignoreSourceTimeFilter: Boolean,
    ): List<UnifiedNewsSourceItem> {
        val articles = mutableListOf<UnifiedNewsSourceItem>()
        remoteNewsSourceRepo.getEnabled().forEach { source ->
            val currentMappings = remoteArticleSyncRepo.getMappingsBySourceDate(source.id, window.summaryDate)
            val usingFallback = currentMappings.isEmpty()
            val mappings = if (usingFallback) {
                remoteArticleSyncRepo.getLatestMappingsBySource(source.id)
                    .filter { isRecentUnifiedNewsSnapshot(it.last_seen_at, window.startMs) }
            } else {
                currentMappings
            }
            if (mappings.isEmpty()) {
                warnRemoteSourceFailure(warnings, source.name, "当前时间窗口无本地同步快照")
                return@forEach
            }
            if (usingFallback) warnRemoteSourceFailure(warnings, source.name, "正在使用最近一次本地同步快照")
            articles += mappings.mapNotNull { mapping ->
                articleRepo.getById(mapping.article_id)?.toUnifiedRemoteSource(
                    mapping = mapping,
                    window = window,
                    // The snapshot date records when an article ranked for this daily feed;
                    // its original publication time can legitimately be older.
                    ignoreSourceTimeFilter = true,
                    sourceFilename = remoteNewsSourceRouteKey(source.id),
                )
            }
        }
        return deduplicateUnifiedNewsSources(articles)
    }

    private fun addSources(
        target: MutableList<UnifiedNewsSourceItem>,
        refCounts: MutableMap<String, Int>,
        sources: List<UnifiedNewsSourceItem>,
    ) {
        sources.forEach { source ->
            val prefix = source.sourceType.prefix
            val next = (refCounts[prefix] ?: 0) + 1
            refCounts[prefix] = next
            target += source.copy(refKey = "$prefix$next")
        }
    }

    private fun persistEmpty(
        window: UnifiedNewsWindow,
        warnings: List<String>,
        persistGuard: (() -> Boolean)? = null,
        keepSuccessful: Boolean,
    ): UnifiedNewsGenerationResult {
        val message = UNIFIED_NEWS_EMPTY_MESSAGE
        val preserved = summaryRepo.preserveExistingContent(
            window = window,
            title = "暂无可总结新闻",
            status = UnifiedNewsSummaryStatus.EMPTY.value,
            message = message,
            sourceWarnings = warnings.distinct().joinToString("\n").ifBlank { null },
            leaseGuard = persistGuard,
            keepSuccessful = keepSuccessful,
        ) ?: return supersededResult()
        if (preserved) return UnifiedNewsGenerationResult(true, UnifiedNewsSummaryStatus.EMPTY, message)
        summaryRepo.saveSummaryWithSources(
            window = window,
            title = "暂无可总结新闻",
            content = "",
            status = UnifiedNewsSummaryStatus.EMPTY.value,
            errorMessage = message,
            sourceWarnings = warnings.distinct().joinToString("\n").ifBlank { null },
            generatedAt = Clock.System.now().toEpochMilliseconds(),
            sources = emptyList(),
            leaseGuard = persistGuard,
        ) ?: return supersededResult()
        return UnifiedNewsGenerationResult(true, UnifiedNewsSummaryStatus.EMPTY, message)
    }

    private fun saveFailure(
        window: UnifiedNewsWindow,
        sources: List<UnifiedNewsSourceItem>,
        warnings: List<String>,
        message: String,
        retryable: Boolean? = null,
        persistGuard: (() -> Boolean)? = null,
        keepSuccessful: Boolean = false,
    ): UnifiedNewsGenerationResult {
        val preserved = summaryRepo.preserveExistingContent(
            window = window,
            title = "统一新闻总结生成失败",
            status = UnifiedNewsSummaryStatus.FAILED.value,
            message = message,
            sourceWarnings = warnings.distinct().joinToString("\n").ifBlank { null },
            leaseGuard = persistGuard,
            keepSuccessful = keepSuccessful,
        ) ?: return supersededResult()
        if (preserved) return UnifiedNewsGenerationResult(false, UnifiedNewsSummaryStatus.FAILED, message, retryable)
        summaryRepo.saveSummaryWithSources(
            window = window,
            title = "统一新闻总结生成失败",
            content = "",
            status = UnifiedNewsSummaryStatus.FAILED.value,
            errorMessage = message,
            sourceWarnings = warnings.distinct().joinToString("\n").ifBlank { null },
            generatedAt = Clock.System.now().toEpochMilliseconds(),
            sources = sources,
            leaseGuard = persistGuard,
        ) ?: return supersededResult()
        return UnifiedNewsGenerationResult(false, UnifiedNewsSummaryStatus.FAILED, message, retryable)
    }

    private fun persistSuccess(
        window: UnifiedNewsWindow,
        sources: List<UnifiedNewsSourceItem>,
        warnings: List<String>,
        content: String,
        persistGuard: (() -> Boolean)? = null,
        generationTaskId: Long?,
    ): UnifiedNewsGenerationResult {
        summaryRepo.saveSummaryWithSources(
            window = window,
            title = "今日统一新闻总结",
            generationTaskId = generationTaskId,
            content = content,
            status = UnifiedNewsSummaryStatus.SUCCESS.value,
            errorMessage = null,
            sourceWarnings = warnings.distinct().joinToString("\n").ifBlank { null },
            generatedAt = Clock.System.now().toEpochMilliseconds(),
            sources = sources,
            leaseGuard = persistGuard,
        ) ?: return supersededResult()
        return UnifiedNewsGenerationResult(true, UnifiedNewsSummaryStatus.SUCCESS)
    }

    private class SupersededNewsCall : CancellationException("Unified news window superseded before send")

    private fun supersededResult(): UnifiedNewsGenerationResult {
        log.w { "Unified news result discarded: window superseded" }
        return UnifiedNewsGenerationResult(
            success = false,
            status = UnifiedNewsSummaryStatus.FAILED,
            message = "本次结果已被更新的新闻窗口取代，未写入",
            retryable = false,
            exit = UnifiedNewsGenerationExit.SUPERSEDED,
        )
    }

    private fun warnRemoteSourceFailure(warnings: MutableList<String>, sourceName: String, message: String) {
        log.w { "$sourceName: $message" }
        warnings += "部分新闻来源暂时不可用，本次汇总基于已获取内容生成"
    }

    /**
     * Stage visibility is advisory: a failing report must never abort generation or change its result, but a
     * cancellation (a lost lease included) always propagates so an old owner can never keep writing.
     */
    private suspend fun notifyStage(onStage: (suspend (String) -> Unit)?, stage: String) {
        try {
            onStage?.invoke(stage)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Observability only; the business result and its persist/lease guard are unaffected.
        }
    }

    /** Fixed, classified texts only: provider bodies, URLs, queries and raw exception text never leak out. */
    private fun aiGenerationFailureMessage(error: Exception): String = when (error) {
        is AiHttpFailure -> when {
            error.status == 401 || error.status == 403 -> "AI 认证或权限失败，请检查 AI 配置"
            error.status == 429 -> "AI 服务限流，稍后自动重试"
            error.status in 500..599 -> "AI 服务暂时不可用，请稍后重试"
            else -> "AI 服务返回错误，请稍后重试"
        }
        is TimeoutCancellationException -> "AI 总结生成超时，请稍后重试"
        else -> "AI 总结生成失败，请稍后重试"
    }
}

fun isRecentUnifiedNewsSnapshot(
    lastSeenAt: Long,
    windowStartMs: Long,
    maxAgeMs: Long = 3 * 24 * 60 * 60 * 1000L,
): Boolean = lastSeenAt in (windowStartMs - maxAgeMs)..windowStartMs

fun parseSourceTimeMillis(value: String): Long? = try {
    Instant.parse(value).toEpochMilliseconds()
} catch (_: Exception) {
    null
}

fun budgetUnifiedNewsSources(
    sources: List<UnifiedNewsSourceItem>,
    maxSources: Int = 30,
    maxContentChars: Int = 8000,
): List<UnifiedNewsSourceItem> = prepareUnifiedNewsSources(
    sources = sources,
    maxSources = maxSources,
    maxContentChars = maxContentChars,
)

/** Single execution budget for the whole AI summary call; the admission reserve comes from the gate. */
const val DEFAULT_AI_SUMMARY_BUDGET_MS = 150_000L

/** This path waits at most this long for a send permit, independent of the gate's global capacity. */
internal const val AI_SUMMARY_ADMISSION_CAP_MS = 15_000L

/** Kept back for validation and persisting so the task returns an explainable result in time. */
private const val PERSIST_MARGIN_MS = 15_000L

/** Below this there is no point queueing: defer instead of failing an unsent generation. */
private const val MIN_SEND_BUDGET_MS = 5_000L

internal const val UNIFIED_NEWS_STAGE_COLLECTED = "collected"
internal const val UNIFIED_NEWS_STAGE_AI_WAITING = "ai_waiting"
internal const val UNIFIED_NEWS_STAGE_VALIDATED = "validated"
internal const val UNIFIED_NEWS_STAGE_PERSISTED = "persisted"

fun prepareUnifiedNewsSources(
    sources: List<UnifiedNewsSourceItem>,
    maxSources: Int = 30,
    maxContentChars: Int = 8000,
    maxPerSourceType: Int = 18,
    minTextChars: Int = 40,
): List<UnifiedNewsSourceItem> {
    val useful = sources
        .filter { it.title.isNotBlank() }
        .filter { it.usefulTextLength() >= minTextChars }
    val deduped = deduplicateUnifiedNewsSources(useful)
    val order = compareByDescending<UnifiedNewsSourceItem> { it.sourceTime ?: 0L }
        .thenByDescending { it.usefulTextLength() }
    val ranked = deduped.sortedWith(order)
    // Keep one readable item per hot platform before filling the shared daily budget.
    val reservedHotNews = ranked.filter { it.sourceType == UnifiedNewsSourceType.HOT_NEWS }
        .distinctBy { it.sourceFilename?.takeIf(String::isNotBlank)?.substringBefore(':') ?: it.refKey }
        .take(minOf(maxSources, maxPerSourceType))
    val remaining = ranked.filterNot { it in reservedHotNews }
        .groupBy { it.sourceType }
        .flatMap { (type, items) ->
            items.take(if (type == UnifiedNewsSourceType.HOT_NEWS) maxPerSourceType - reservedHotNews.size else maxPerSourceType)
        }
        .sortedWith(order)
        .take(maxSources - reservedHotNews.size)
    return (reservedHotNews + remaining).sortedWith(order)
        .map { source -> source.copy(content = source.content.take(maxContentChars)) }
}

fun remoteDigestArticlesToUnifiedSources(
    digests: List<RemoteDigest>,
    window: UnifiedNewsWindow,
    ignoreSourceTimeFilter: Boolean,
): List<UnifiedNewsSourceItem> {
    val articles = digests.flatMap { digest ->
        val digestTime = digest.generatedAt ?: digest.date
        digest.articles.mapNotNull { it.toUnifiedSource(window, ignoreSourceTimeFilter, digestTime) }
    }
    return deduplicateUnifiedNewsSources(articles)
}

fun deduplicateUnifiedNewsSources(items: List<UnifiedNewsSourceItem>): List<UnifiedNewsSourceItem> =
    buildUnifiedNewsDuplicateComponents(items).map { component ->
        component.maxBy { items[it].usefulTextLength() }.let { items[it] }
    }

private fun buildUnifiedNewsDuplicateComponents(items: List<UnifiedNewsSourceItem>): List<List<Int>> {
    val keysByIndex = items.map { it.dedupeKeys() }
    val keyToIndices = mutableMapOf<String, MutableList<Int>>()
    keysByIndex.forEachIndexed { index, keys ->
        keys.forEach { key -> keyToIndices.getOrPut(key) { mutableListOf() } += index }
    }
    val visited = MutableList(items.size) { false }
    return items.indices.mapNotNull { index ->
        if (visited[index]) return@mapNotNull null
        val component = mutableListOf<Int>()
        val stack = mutableListOf(index)
        visited[index] = true
        while (stack.isNotEmpty()) {
            val current = stack.removeAt(stack.lastIndex)
            component += current
            enqueueUnvisitedDuplicateIndices(current, keysByIndex, keyToIndices, visited, stack)
        }
        component
    }
}

private fun enqueueUnvisitedDuplicateIndices(
    current: Int,
    keysByIndex: List<List<String>>,
    keyToIndices: Map<String, List<Int>>,
    visited: MutableList<Boolean>,
    stack: MutableList<Int>,
) {
    keysByIndex[current].forEach { key ->
        keyToIndices[key].orEmpty().forEach { next ->
            if (!visited[next]) {
                visited[next] = true
                stack += next
            }
        }
    }
}

private fun UnifiedNewsSourceItem.dedupeKeys(): List<String> =
    listOfNotNull(
        sourceUrl?.trim()?.substringBefore('#')?.trimEnd('/')?.lowercase()?.takeIf { it.isNotBlank() }?.let { "url:$it" },
        titleDedupeKey(),
    )

private fun UnifiedNewsSourceItem.titleDedupeKey(): String =
    "${sourceType.dbValue}:${title.trim().lowercase()}"

private fun UnifiedNewsSourceItem.usefulTextLength(): Int =
    listOf(title, summary, content)
        .joinToString(" ")
        .trim()
        .length

fun remoteNewsSourceRouteKey(id: Long): String = "remote_news_source:$id"

private fun Article.toUnifiedSource(): UnifiedNewsSourceItem = UnifiedNewsSourceItem(
    refKey = "",
    sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE,
    sourceId = id,
    sourceUrl = url,
    title = ai_title ?: title ?: url ?: "本地收藏 $id",
    summary = ai_content ?: ai_markdown_content?.take(500) ?: title ?: url ?: "收藏文章",
    sourceTime = created_at,
    content = ai_markdown_content ?: ai_content ?: title ?: url.orEmpty(),
)

private fun Article.toUnifiedRemoteSource(
    mapping: Remote_article_sync_item,
    window: UnifiedNewsWindow,
    ignoreSourceTimeFilter: Boolean,
    sourceFilename: String,
): UnifiedNewsSourceItem? {
    val sourceTime = pub_date ?: created_at
    if (!ignoreSourceTimeFilter && sourceTime !in window.startMs..window.endMs) return null
    val ready = mapping.processing_state == REMOTE_PROCESSING_READY
    val original = original_markdown_content?.takeIf(String::isNotBlank)
    return UnifiedNewsSourceItem(
        refKey = "",
        sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
        sourceId = mapping.remote_article_id,
        sourceFilename = sourceFilename,
        sourceUrl = url,
        title = if (ready) ai_title ?: title ?: url ?: "远程文章 ${mapping.remote_article_id}" else title ?: url ?: "远程文章 ${mapping.remote_article_id}",
        summary = if (ready) ai_content ?: original?.take(500) ?: title.orEmpty() else original?.take(500) ?: ai_content ?: title.orEmpty(),
        sourceTime = sourceTime,
        content = if (ready) ai_markdown_content ?: original ?: ai_content.orEmpty() else original ?: ai_markdown_content ?: ai_content.orEmpty(),
    )
}

private fun RemoteArticle.toUnifiedSource(
    window: UnifiedNewsWindow,
    ignoreSourceTimeFilter: Boolean,
    fallbackTime: String? = null,
    sourceFilename: String? = null,
): UnifiedNewsSourceItem? {
    val rawTime = publishedAt ?: processedAt ?: createdAt ?: fallbackTime
    val time = rawTime?.let(::parseSourceTimeMillis) ?: parseDigestDateMillis(fallbackTime) ?: return null
    if (!ignoreSourceTimeFilter && time !in window.startMs..window.endMs) return null
    return UnifiedNewsSourceItem(
        refKey = "",
        sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
        sourceId = id,
        sourceFilename = sourceFilename,
        sourceUrl = url,
        title = title ?: url ?: "远程文章 $id",
        summary = summary ?: viewpoints.joinToString("；").ifBlank { title ?: url ?: "远程文章" },
        sourceTime = time,
        content = content ?: summary ?: viewpoints.joinToString("\n").ifBlank { title.orEmpty() },
    )
}

private fun RemoteArticle.toUnifiedSourceFromDigest(fallback: UnifiedNewsSourceItem): UnifiedNewsSourceItem = UnifiedNewsSourceItem(
    refKey = fallback.refKey,
    sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
    sourceId = id,
    sourceUrl = url ?: fallback.sourceUrl,
    title = title ?: fallback.title,
    summary = summary ?: viewpoints.joinToString("；").ifBlank { fallback.summary },
    sourceTime = fallback.sourceTime,
    content = content ?: summary ?: viewpoints.joinToString("\n").ifBlank { fallback.content },
)

private fun parseDigestDateMillis(value: String?): Long? {
    val date = value?.takeIf { it.length == 10 } ?: return null
    return try {
        LocalDate.parse(date).atStartOfDayIn(TimeZone.currentSystemDefault()).toEpochMilliseconds()
    } catch (_: Exception) {
        null
    }
}

fun crayfishArticleRouteKey(category: String, date: String, articleId: String): String = "$category/$date/articles/$articleId"

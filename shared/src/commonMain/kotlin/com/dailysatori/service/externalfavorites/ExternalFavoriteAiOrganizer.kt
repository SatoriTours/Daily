package com.dailysatori.service.externalfavorites

import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.needsChineseReprocessing
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiPurpose
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.ai.openAiChatCompletionEndpoint
import com.dailysatori.service.ai.usesOpenAiCompatibleChatApi
import com.dailysatori.service.parser.articleAnalysisPrompt
import com.dailysatori.service.retryTransientFailure
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.External_favorite_item
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ExternalFavoriteAiInput(
    val provider: String,
    val title: String,
    val text: String,
    val authorName: String,
    val sourceCreatedAt: Long?,
    val canonicalUrl: String,
    val supplementUrl: String? = null,
    val supplementTitle: String? = null,
    val supplementText: String? = null,
    val supplementSourceType: String? = null,
)

data class ExternalFavoriteAiAnalysis(
    val title: String,
    val summary: String,
    val markdown: String,
)

data class ExternalFavoriteAiProgress(val processed: Int, val total: Int, val failed: Int, val itemId: Long, val deferred: Int = 0)

class ExternalFavoriteAiOrganizer(
    private val itemRepo: ExternalFavoriteItemRepository,
    private val articleRepo: ArticleRepository,
    private val aiConfigService: AiConfigService? = null,
    private val aiService: AiService? = null,
    private val supplementResolver: ExternalFavoriteSupplementResolver? = null,
    private val generateAnalysis: (suspend (ExternalFavoriteAiInput) -> ExternalFavoriteAiAnalysis)? = null,
    private val maxConcurrentAnalysis: Int = DEFAULT_MAX_CONCURRENT_ANALYSIS,
    private val retryDelayMs: Long = DEFAULT_AI_RETRY_DELAY_MS,
    private val itemTimeoutMs: Long = 90_000L,
    private val settingRepo: com.dailysatori.data.repository.SettingRepository? = null,
    private val sourceRepo: com.dailysatori.data.repository.ExternalFavoriteSourceRepository? = null,
) {
    private val articleProcessor = if (aiService != null && settingRepo != null)
        com.dailysatori.service.parser.ArticleAiProcessor(aiService, settingRepo) else null
    suspend fun organizePending(limit: Long = 10, includeFailed: Boolean = false): Int {
        return organizeItems(if (includeFailed) itemRepo.retryableAi(limit) else itemRepo.pendingAi(limit))
    }

    suspend fun organizePendingForSource(sourceId: Long, limit: Long = 10, includeFailed: Boolean = false): Int {
        return organizeItems(if (includeFailed) itemRepo.retryableAiBySource(sourceId, limit) else itemRepo.pendingAiBySource(sourceId, limit))
    }

    suspend fun organizePendingForSource(
        sourceId: Long,
        limit: Long = 10,
        includeFailed: Boolean = false,
        httpLogger: FavoriteSyncHttpLogger = NoopFavoriteSyncHttpLogger,
        taskId: Long? = null,
        verifyLease: () -> Boolean = { true },
        onProgress: suspend (ExternalFavoriteAiProgress) -> Unit = {},
    ): Int {
        val items = if (includeFailed) itemRepo.retryableAiBySource(sourceId, limit) else itemRepo.pendingAiBySource(sourceId, limit)
        return organizeItems(items, httpLogger, taskId, verifyLease, onProgress)
    }

    private suspend fun organizeItems(
        items: List<External_favorite_item>,
        httpLogger: FavoriteSyncHttpLogger = NoopFavoriteSyncHttpLogger,
        taskId: Long? = null,
        verifyLease: () -> Boolean = { true },
        onProgress: suspend (ExternalFavoriteAiProgress) -> Unit = {},
    ): Int = withXContentFetchSession(
        items.filter { it.provider == ExternalFavoriteProvider.X.id }.map { it.source_id }.distinct()
            .map { xOfficialContentRequestLimit(sourceRepo?.getById(it)?.config_json.orEmpty()) }.minOrNull()
            ?: DEFAULT_X_OFFICIAL_CONTENT_LIMIT, httpLogger, taskId,
    ) {
        organizeItemsInSession(items, httpLogger, taskId, verifyLease, onProgress)
    }

    private suspend fun organizeItemsInSession(
        items: List<External_favorite_item>,
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        verifyLease: () -> Boolean,
        onProgress: suspend (ExternalFavoriteAiProgress) -> Unit,
    ): Int {
        var processed = 0
        var failed = 0
        var deferred = 0
        val progressLock = Mutex()
        val work = items.mapNotNull { item ->
            val article = item.article_id?.let(articleRepo::getById)
            if (article == null) {
                itemRepo.markAiState(item.id, ExternalItemAiStatus.failed.name, "missing_article", "Linked article was not found.")
                processed += 1
                failed += 1
                onProgress(ExternalFavoriteAiProgress(processed, items.size, failed, item.id))
                null
            } else {
                ExternalFavoriteAiWork(item, article)
            }
        }

        analyzeWorkItems(work, httpLogger, taskId, verifyLease) { result ->
            progressLock.withLock {
                if (!itemRepo.saveAiResultIfUnchanged(result.item) { saveResult(result) }) {
                    if (result.error is XContentDeferredException) deferred += 1 else failed += 1
                }
                processed += 1
                onProgress(ExternalFavoriteAiProgress(processed, items.size, failed, result.item.id, deferred))
            }
        }
        return processed
    }

    private fun saveResult(result: ExternalFavoriteAiResult): Boolean {
        val item = result.item
        val article = result.article
        val input = result.input
        val analysis = result.analysis
        if (result.unchangedRefresh) {
            itemRepo.clearContentRefreshFlag(item)
            itemRepo.markAiState(item.id, ExternalItemAiStatus.completed.name)
            return true
        }
        if (result.error != null || input == null || analysis == null) {
            if (result.error is FavoriteSendNoLongerOwned || itemRepo.stillHasUnconfirmedAiSend(item)) return false
            val deferred = result.error as? XContentDeferredException
            itemRepo.markAiState(item.id, if (deferred == null) ExternalItemAiStatus.failed.name else ExternalItemAiStatus.pending.name,
                deferred?.reason ?: "ai_failed", result.error?.message.orEmpty().ifBlank { "External favorite AI organization failed." })
            return false
        }
        val aiTitle = analysis.title.trim().ifBlank { article.title ?: input.title.ifBlank { "外部收藏" } }
        val summary = analysis.summary.trim().ifBlank { input.text }
        val markdown = input.toArticleMarkdown(aiTitle, analysis.markdown)
        articleRepo.updateAiTitle(article.id, aiTitle)
        articleRepo.updateAiContent(article.id, summary, aiTitle, article.cover_image_url)
        articleRepo.updateAiMarkdownContent(article.id, markdown)
        articleRepo.updateStatus(article.id, "completed")
        itemRepo.clearContentRefreshFlag(item)
        itemRepo.markAiState(item.id, ExternalItemAiStatus.completed.name)
        return true
    }

    private suspend fun analyzeWorkItems(
        work: List<ExternalFavoriteAiWork>,
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        verifyLease: () -> Boolean,
        onResult: suspend (ExternalFavoriteAiResult) -> Unit,
    ): Unit = coroutineScope {
        val concurrency = maxConcurrentAnalysis.coerceAtLeast(1)
        val semaphore = Semaphore(concurrency)
        work.map { entry ->
            async {
                semaphore.withPermit {
                    onResult(analyzeItemWithTimeout(entry, httpLogger, taskId, verifyLease))
                }
            }
        }.awaitAll()
        Unit
    }

    /**
     * Identity of one logical AI organization call. Its request log line and its single outcome line
     * share id + attempt; internal transport retries are separate HTTP sends and are never renumbered
     * here, and a cancelled call writes no outcome so its request stays honestly unlinked.
     */
    private class ExternalFavoriteAiCall(val requestId: String, val attempt: Int = 1) {
        var requestLogged = false
        var sends = 0
    }

    private class FavoriteSendNoLongerOwned : IllegalStateException("Favorite AI request no longer owns the item")

    private suspend fun analyzeItemWithTimeout(
        entry: ExternalFavoriteAiWork,
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        verifyLease: () -> Boolean,
    ): ExternalFavoriteAiResult {
        // One logical AI call per favorite: the request and its single outcome line share this id.
        val call = ExternalFavoriteAiCall(requestId = com.dailysatori.service.diagnostics.DiagnosticLog.newId())
        return com.dailysatori.service.ai.withAiRequestSession {
            try {
                withTimeoutOrNull(itemTimeoutMs.coerceAtLeast(1)) {
                    // One absolute budget for the whole item (content work, prompt build, every AI call):
                    // the gate defers deterministically before this timeout can expire.
                    com.dailysatori.service.ai.withAiCallDeadline(itemTimeoutMs) {
                        analyzeItem(entry, httpLogger, taskId, call, verifyLease)
                    }
                } ?: run {
                    val timeout = IllegalStateException("单条收藏整理超时，已跳过，可稍后重试")
                    logAiFailure(httpLogger, taskId, entry.item, timeout, call)
                    ExternalFavoriteAiResult(entry.item, entry.article, null, null, timeout)
                }
            } catch (error: CancellationException) {
                // A cancelled call writes no outcome: the request line stays honestly unlinked.
                throw error
            } catch (deferredByQueue: com.dailysatori.service.ai.AiQueueWaitTimeout) {
                // Queue congestion is not a property of this item: keep it pending and send it again later
                // instead of recording a failure the user would have to redo.
                logAiFailure(httpLogger, taskId, entry.item, deferredByQueue, call, statusCode = 503)
                ExternalFavoriteAiResult(entry.item, entry.article, null, null,
                    XContentDeferredException("ai_queue_busy", "AI 服务繁忙，本条未发送，将稍后自动继续"))
            } catch (error: Exception) {
                // Real provider status when known; 599 only for failures that have no HTTP status at all.
                val realStatus = (error as? com.dailysatori.service.ai.AiHttpFailure)?.status
                logAiFailure(httpLogger, taskId, entry.item, error, call, statusCode = realStatus ?: 599)
                if (realStatus != null && realStatus in setOf(400, 401, 402, 403, 404, 429)) {
                    if (call.sends <= 1) itemRepo.recordAiRejection(entry.item, realStatus, error.message.orEmpty())
                    throw error
                }
                ExternalFavoriteAiResult(entry.item, entry.article, null, null, error)
            }
        }
    }

    private suspend fun analyzeItem(
        entry: ExternalFavoriteAiWork,
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        call: ExternalFavoriteAiCall,
        verifyLease: () -> Boolean,
    ): ExternalFavoriteAiResult {
        val item = entry.item
        val input = item.toAiInput().withSupplementIfNeeded(item, httpLogger, taskId)
        if (favoriteRefreshIsUnchanged(item, input.supplementTitle ?: input.title, input.supplementText ?: input.text)) {
            return ExternalFavoriteAiResult(item, entry.article, input, null, null, unchangedRefresh = true)
        }
        logAiRequest(httpLogger, taskId, item, input, aiRequestLogConfig(), call)
        val analysis = retryTransientFailure(
            maxAttempts = AI_MAX_ATTEMPTS,
            initialDelayMs = retryDelayMs,
            shouldRetry = { error -> call.sends == 0 && error !is FavoriteSendNoLongerOwned &&
                isRetryableExternalFavoriteAiFailure(error) },
        ) {
            val observer = com.dailysatori.service.ai.AiRequestObserver(state = {}, beforeSend = {
                if (!verifyLease()) throw CancellationException("Favorite task lease lost")
                if (sourceRepo?.getById(item.source_id)?.enabled == 0L) throw FavoriteSendNoLongerOwned()
                if (call.sends == 0) {
                    if (!itemRepo.recordPaidAiSend(item)) throw FavoriteSendNoLongerOwned()
                } else if (!itemRepo.stillHasUnconfirmedAiSend(item)) {
                    throw FavoriteSendNoLongerOwned()
                }
                call.sends++
            })
            val generated = generateAnalysis?.invoke(input) ?: kotlinx.coroutines.withContext(observer) {
                generateWithAi(input, entry.article.id)
            }
            if (githubAnalysisNeedsChineseRetry(input, generated)) {
                throw IllegalStateException("GitHub 收藏整理未生成有效中文内容")
            }
            generated
        }
        logAiResponse(httpLogger, taskId, item, analysis, call)
        return ExternalFavoriteAiResult(item, entry.article, input, analysis, null)
    }

    private suspend fun generateWithAi(input: ExternalFavoriteAiInput, articleId: Long): ExternalFavoriteAiAnalysis {
        val config = aiConfigService?.getConfig(AiPurpose.EXTERNAL_CONTENT)
            ?: throw IllegalStateException("AI config not set")
        val ai = aiService ?: throw IllegalStateException("AI service not set")
        if (config.api_address.isBlank() || config.api_token.isBlank() || config.model_name.isBlank()) {
            throw IllegalStateException("AI config not set")
        }

        articleProcessor?.let { processor ->
            val original = listOfNotNull(input.text.takeIf { it.isNotBlank() }, input.supplementText?.takeIf { it.isNotBlank() })
                .joinToString("\n\n")
            var title = ""
            var summary = ""
            var markdown = ""
            processor.process(articleId, original, input.title,
                com.dailysatori.service.parser.normalizeAiConfigValues(config.api_address, config.api_token, config.model_name, config.provider),
                onOverview = { title = it.title; summary = it.summary }, onMarkdown = { markdown = it },
                ensureCurrent = { if (articleRepo.getById(articleId) == null) throw CancellationException("文章已删除") },
                sourceUrl = input.canonicalUrl)
            return ExternalFavoriteAiAnalysis(title, summary, markdown)
        }

        val response = ai.summarize(
            content = input.toPromptContent(),
            systemPrompt = externalFavoriteAnalysisPrompt(),
            apiAddress = config.api_address.trim().trimEnd('/'),
            apiToken = config.api_token.trim(),
            modelName = config.model_name.trim(),
            provider = config.provider.trim(),
            purpose = AiPurpose.EXTERNAL_CONTENT,
        )
        return parseAiAnalysis(response)
    }

    private fun logAiRequest(
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        item: External_favorite_item,
        input: ExternalFavoriteAiInput,
        logConfig: ExternalFavoriteAiLogConfig,
        call: ExternalFavoriteAiCall,
    ) {
        httpLogger.logRequest(
            taskId = taskId,
            label = "external_favorite_ai",
            method = "POST",
            url = logConfig.url,
            parameters = buildMap {
                put("provider", logConfig.provider)
                put("model", logConfig.modelName)
                put("externalId", item.external_id)
                put("articleId", item.article_id?.toString().orEmpty())
                put("title", input.title)
                put("body", input.toPromptContent())
            },
            requestId = call.requestId,
            attempt = call.attempt,
            kind = com.dailysatori.service.diagnostics.TASK_HTTP_KIND_BUSINESS_RESULT,
        )
        call.requestLogged = true
    }

    private fun aiRequestLogConfig(): ExternalFavoriteAiLogConfig {
        val config = aiConfigService?.getConfig(AiPurpose.EXTERNAL_CONTENT)
            ?: return ExternalFavoriteAiLogConfig(url = FALLBACK_AI_LOG_URL, provider = "", modelName = "")
        return ExternalFavoriteAiLogConfig(
            url = externalFavoriteAiRequestLogUrl(config),
            provider = config.provider.trim(),
            modelName = config.model_name.trim(),
        )
    }

    private fun logAiResponse(
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        item: External_favorite_item,
        analysis: ExternalFavoriteAiAnalysis,
        call: ExternalFavoriteAiCall,
    ) {
        httpLogger.logResponse(
            taskId = taskId,
            label = "external_favorite_ai",
            statusCode = 200,
            headers = mapOf("externalId" to item.external_id),
            body = """{"title":${jsonString(analysis.title)},"summary":${jsonString(analysis.summary)},"markdown":${jsonString(analysis.markdown)}}""",
            requestId = call.requestId,
            attempt = call.attempt,
            kind = com.dailysatori.service.diagnostics.TASK_HTTP_KIND_BUSINESS_RESULT,
        )
    }

    /** Writes the outcome only when this call really logged a request, so no orphan response appears. */
    private fun logAiFailure(
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        item: External_favorite_item,
        error: Throwable,
        call: ExternalFavoriteAiCall,
        statusCode: Int = 599,
    ) {
        if (!call.requestLogged) return
        httpLogger.logResponse(
            taskId = taskId,
            label = "external_favorite_ai",
            statusCode = statusCode,
            headers = mapOf("externalId" to item.external_id),
            body = error.message.orEmpty().ifBlank { "External favorite AI organization failed." },
            requestId = call.requestId,
            attempt = call.attempt,
            kind = com.dailysatori.service.diagnostics.TASK_HTTP_KIND_BUSINESS_RESULT,
        )
    }

    private fun jsonString(value: String): String =
        JsonPrimitive(value).toString()

    private suspend fun ExternalFavoriteAiInput.withSupplementIfNeeded(
        item: External_favorite_item,
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
    ): ExternalFavoriteAiInput {
        val missingArticleBody = xArticleNeedsBody(item.canonical_url, item.normalized_json) || favoriteHasArticleCache(item)
        val confirmedArticleBody = item.normalizedJsonObject()?.textValue("article_content_complete") == "true"
        cachedFavoriteContent(item)?.let {
            currentXContentFetchSession()?.record("cache_hit")
            return if (confirmedArticleBody && item.text == it.text && title == it.title) this else withFetchedContent(it)
        }
        val expiredArticle = cachedFavoriteContent(item, allowExpired = true)?.articleContentComplete == true
        if (confirmedArticleBody && !expiredArticle) {
            persistFetchedContent(item, ExternalFavoriteSupplement(canonicalUrl, title, item.text, "x_article", true,
                favoriteMetadata(item.normalized_json).textValue("article_modified_at")))
            return this
        }
        val requireArticleBody = missingArticleBody || expiredArticle
        if (!requireArticleBody && hasEnoughExistingFavoriteText(item.text)) return this
        val resolver = supplementResolver ?: if (requireArticleBody) error("未配置 X 文章正文抓取") else return this
        val supplement = try {
            resolver.resolve(item, this, httpLogger, taskId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: XContentDeferredException) {
            throw error
        } catch (error: Exception) {
            if (requireArticleBody) throw IllegalStateException("未能获取 X 文章完整正文，请稍后重试", error)
            null
        }
        val supplementText = supplement?.text?.trim().orEmpty()
        if (supplement == null || supplementText.isBlank() || (requireArticleBody && !supplement.articleContentComplete)) {
            if (requireArticleBody) throw IllegalStateException("未能获取 X 文章完整正文，请稍后重试")
            return this
        }
        persistFetchedContent(item, supplement.copy(text = supplementText))
        return withFetchedContent(supplement.copy(text = supplementText))
    }

    private fun persistFetchedContent(item: External_favorite_item, content: ExternalFavoriteSupplement) {
        val saved = itemRepo.cacheContentIfUnchanged(item, content) {
            val article = item.article_id?.let(articleRepo::getById) ?: return@cacheContentIfUnchanged false
            val original = article.original_markdown_content
            if (original.isNullOrBlank() || original == previousCachedFavoriteBody(item) ||
                (content.articleContentComplete && xArticleOriginalIsPlaceholder(original, item))) {
                articleRepo.updateOriginalMarkdownContent(article.id, content.text)
            }
            true
        }
        if (!saved) throw CancellationException("正文抓取期间收藏来源已更新，将使用新版本重试")
    }

    private fun ExternalFavoriteAiInput.withFetchedContent(supplement: ExternalFavoriteSupplement): ExternalFavoriteAiInput =
        copy(
            title = if (supplement.articleContentComplete) supplement.title?.takeIf { it.isNotBlank() } ?: title else title,
            text = if (supplement.articleContentComplete) "" else text,
            supplementUrl = supplement.url.trim().takeIf { it.isNotBlank() },
            supplementTitle = supplement.title?.trim()?.takeIf { it.isNotBlank() },
            supplementText = supplement.text,
            supplementSourceType = supplement.sourceType.trim().takeIf { it.isNotBlank() },
        )

    private fun External_favorite_item.toAiInput(): ExternalFavoriteAiInput {
        val metadata = normalizedJsonObject()
        val completeArticle = metadata?.textValue("article_content_complete") == "true"
        val textParts = listOf(
            text.trim(),
            metadata?.stringValue("url_title")?.trim()?.takeUnless { completeArticle },
            metadata?.stringValue("url_description")?.trim()?.takeUnless { completeArticle },
        )
            .mapNotNull { it?.takeIf(String::isNotBlank) }
            .distinct()
        return ExternalFavoriteAiInput(
            provider = provider,
            title = title.trim(),
            text = textParts.joinToString("\n\n"),
            authorName = author_name.trim(),
            sourceCreatedAt = source_created_at,
            canonicalUrl = canonical_url?.trim().orEmpty(),
        )
    }

    private fun External_favorite_item.normalizedJsonObject(): JsonObject? =
        runCatching { json.parseToJsonElement(normalized_json).jsonObject }.getOrNull()

    private fun JsonObject.stringValue(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun hasEnoughExistingFavoriteText(value: String): Boolean =
        effectiveFavoriteText(value).length >= MIN_EXISTING_TEXT_CHARS

    private fun effectiveFavoriteText(value: String): String =
        value.lines()
            .map { line ->
                line.trim()
                    .removePrefix("链接：")
                    .removePrefix("链接:")
                    .removePrefix("Link:")
                    .removePrefix("link:")
                    .trim()
            }
            .filterNot { line -> line.matches(Regex("""^(?:https?://|t\.co/)\S+$""", RegexOption.IGNORE_CASE)) }
            .joinToString("")

    private fun ExternalFavoriteAiInput.toPromptContent(): String =
        """
        整理要求：
        - 直接输出内容本身，不要用第三方视角介绍这篇内容。
        - 禁止使用“本文介绍了”“本文整理了”“这篇文章讨论了”等套话。
        - 不要写“谁分享了关于……”这类来源说明，除非作者身份本身就是内容重点。
        - 优先写结论、方法、步骤、清单、注意事项，让读者直接获得信息。

        来源：$provider
        标题：${title.ifBlank { "外部收藏" }}
        作者：${authorName.ifBlank { "未知" }}
        时间：${sourceCreatedAt?.let { Instant.fromEpochMilliseconds(it).toString() } ?: "未知"}
        链接：$canonicalUrl

        原文：
        ${text.ifBlank { "（无正文）" }}

        ${supplementPromptSection()}
        """.trimIndent()

    private fun ExternalFavoriteAiInput.supplementPromptSection(): String =
        supplementText?.trim()?.takeIf { it.isNotBlank() }?.let { body ->
            """
            补充来源：
            - 类型：${supplementSourceType.orEmpty().ifBlank { "web" }}
            - 标题：${supplementTitle.orEmpty().ifBlank { "未知" }}
            - 链接：${supplementUrl.orEmpty().ifBlank { "未知" }}

            补充正文：
            $body
            """.trimIndent()
        }.orEmpty()

    private fun ExternalFavoriteAiInput.toArticleMarkdown(aiTitle: String, aiMarkdown: String): String {
        val author = authorName.ifBlank { "未知" }
        val created = sourceCreatedAt?.let { Instant.fromEpochMilliseconds(it).toString() } ?: "未知"
        val body = text.ifBlank { "（无正文）" }
        val organized = aiMarkdown.trim().ifBlank { "暂无整理结果。" }
        return """
            # ${aiTitle.ifBlank { title.ifBlank { "外部收藏" } }}

            ## 原文

            - 作者：$author
            - 时间：$created
            - 链接：$canonicalUrl

            $body

            ${supplementMarkdownSection()}

            ## AI 整理

            $organized
        """.trimIndent()
    }

    private fun ExternalFavoriteAiInput.supplementMarkdownSection(): String =
        supplementText?.trim()?.takeIf { it.isNotBlank() }?.let { body ->
            """
            ## 补充来源

            - 类型：${supplementSourceType.orEmpty().ifBlank { "web" }}
            - 标题：${supplementTitle.orEmpty().ifBlank { "未知" }}
            - 链接：${supplementUrl.orEmpty().ifBlank { "未知" }}

            $body
            """.trimIndent()
        }.orEmpty()

    private fun parseAiAnalysis(response: String): ExternalFavoriteAiAnalysis {
        val trimmed = response.trim()
        val parsed = runCatching {
            val root = json.parseToJsonElement(trimmed).jsonObject
            ExternalFavoriteAiAnalysis(
                title = root["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                summary = root["summary"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                markdown = root["markdown"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }.getOrNull()
        if (parsed != null && (parsed.title.isNotBlank() || parsed.summary.isNotBlank() || parsed.markdown.isNotBlank())) {
            return parsed
        }
        return ExternalFavoriteAiAnalysis(title = "", summary = trimmed.take(240), markdown = trimmed)
    }

    private companion object {
        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        const val MIN_EXISTING_TEXT_CHARS = 20
        const val DEFAULT_MAX_CONCURRENT_ANALYSIS = 2
        const val AI_MAX_ATTEMPTS = 3
        const val DEFAULT_AI_RETRY_DELAY_MS = 750L
        const val FALLBACK_AI_LOG_URL = "ai://external-favorite/organize"
    }
}

internal fun externalFavoriteAnalysisPrompt(): String = articleAnalysisPrompt()

internal fun githubAnalysisNeedsChineseRetry(
    input: ExternalFavoriteAiInput,
    analysis: ExternalFavoriteAiAnalysis,
): Boolean {
    if (input.provider != ExternalFavoriteProvider.GITHUB.id || !needsChineseReprocessing(input.text)) return false
    return analysis.summary.isBlank() ||
        analysis.markdown.isBlank() ||
        needsChineseReprocessing(analysis.summary) ||
        needsChineseReprocessing(analysis.markdown)
}

internal fun isRetryableExternalFavoriteAiFailure(error: Throwable): Boolean {
    // Congestion never sent anything: it is a deferral for the owner, not something to retry immediately.
    if (error is com.dailysatori.service.ai.AiQueueWaitTimeout) return false
    if (error is com.dailysatori.service.ai.AiHttpFailure) return error.status == 408 || error.status >= 500
    if (error is IllegalArgumentException) return false
    val message = error.message.orEmpty().lowercase()
    if ("config not set" in message || "api token" in message && "missing" in message) return false
    return listOf("http 400", "http 401", "http 403", "http 404").none(message::contains)
}

internal fun externalFavoriteAiRequestLogUrl(config: Ai_config): String {
    val apiAddress = config.api_address.trim().trimEnd('/')
    if (apiAddress.isBlank()) return "ai://external-favorite/organize"
    if (config.provider.trim().equals(com.dailysatori.service.ai.OpenCodeGoProviderId, ignoreCase = true)) {
        return runCatching { com.dailysatori.service.ai.resolveAiRequestRoute(config.provider, config.model_name, apiAddress).endpoint }
            .getOrDefault(apiAddress)
    }
    return if (usesOpenAiCompatibleChatApi(config.provider)) {
        openAiChatCompletionEndpoint(apiAddress)
    } else {
        apiAddress
    }
}

private data class ExternalFavoriteAiLogConfig(
    val url: String,
    val provider: String,
    val modelName: String,
)

private data class ExternalFavoriteAiWork(
    val item: External_favorite_item,
    val article: Article,
)

private data class ExternalFavoriteAiResult(
    val item: External_favorite_item,
    val article: Article,
    val input: ExternalFavoriteAiInput?,
    val analysis: ExternalFavoriteAiAnalysis?,
    val error: Throwable?,
    val unchangedRefresh: Boolean = false,
)

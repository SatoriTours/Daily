package com.dailysatori

import androidx.work.OutOfQuotaPolicy
import com.dailysatori.core.worker.buildArticleSaveWorkRequest
import com.dailysatori.core.worker.shouldRetryArticleResume
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppUrlIntakeTest {
    @Test
    fun extractsFirstHttpUrlFromSharedText() {
        assertEquals(
            "https://example.com/a?b=1",
            extractFirstUrl("看看这个链接 https://example.com/a?b=1 很有意思"),
        )
    }

    @Test
    fun normalizesUrlForDuplicateComparison() {
        assertEquals("https://example.com/a", normalizeArticleUrl(" https://example.com/a/ "))
        assertEquals("http://example.com/a", normalizeArticleUrl("http://example.com/a"))
    }

    @Test
    fun detectsExistingUrlAfterNormalization() {
        assertEquals(
            true,
            articleUrlExists("https://example.com/a/", listOf("https://example.com/a")),
        )
        assertEquals(
            false,
            articleUrlExists("https://example.com/b", listOf("https://example.com/a")),
        )
    }

    @Test
    fun suppressesRepeatedClipboardUrlAfterUserDecision() {
        val state = ClipboardUrlPromptState()

        assertEquals(true, state.shouldPrompt("https://example.com/a"))
        state.markHandled("https://example.com/a")
        assertEquals(false, state.shouldPrompt("https://example.com/a/"))
        assertEquals(true, state.shouldPrompt("https://example.com/b"))
    }

    @Test
    fun skipsClipboardCheckWhenLaunchWasTriggeredByShareText() {
        assertEquals(false, shouldCheckClipboardOnForeground(launchedFromShare = true))
        assertEquals(true, shouldCheckClipboardOnForeground(launchedFromShare = false))
    }

    @Test
    fun suppressesNextClipboardCheckAfterShareHandling() {
        val state = ClipboardCheckGate()

        assertEquals(true, state.shouldCheck())
        state.suppressNextCheck()
        assertEquals(false, state.shouldCheck())
        assertEquals(true, state.shouldCheck())
    }

    @Test
    fun suppressesRepeatedReadsForSameClipboardContent() {
        val gate = ClipboardReadGate()

        assertEquals(true, gate.shouldRead(100L))
        gate.markRead(100L)
        assertEquals(false, gate.shouldRead(100L))
        assertEquals(true, gate.shouldRead(101L))
    }

    @Test
    fun visibleMessagesExplainClipboardPromptAndDuplicateSnackbar() {
        assertEquals("检测到剪切板链接", clipboardPromptTitle())
    }

    @Test
    fun duplicateMessagesExplainWhereTheLinkAlreadyLives() {
        val listed = com.dailysatori.data.repository.ArticleIntakeMatch(
            7, "已存在标题", "completed", "manual", false, false, true, true)
        assertEquals("链接已存在《已存在标题》", duplicateInLibraryMessage(listed))
        assertEquals("打开", duplicateActionLabel(listed))
        assertTrue(duplicateOpensArticle(listed))

        val remote = com.dailysatori.data.repository.ArticleIntakeMatch(
            8, "简报标题", "completed", "remote_news", false, false, false, true)
        assertEquals("链接已在远程新闻：《简报标题》", duplicateInLibraryMessage(remote))
        assertEquals("保存到我的文章", duplicateActionLabel(remote))
        assertFalse(duplicateOpensArticle(remote))
        assertEquals("链接已在远程新闻：《简报标题》", duplicateIntakeMessage(remote))

        val processing = remote.copy(status = "pending")
        assertEquals("链接正在处理《简报标题》", duplicateIntakeMessage(processing))
        assertEquals("链接正在处理", duplicateProcessingMessage(null))
        assertEquals("已保存到我的文章《简报标题》",
            savedToMyArticlesMessage(remote.copy(sourceType = "manual", inMyArticles = true)))
        assertEquals("链接已在收藏", duplicateInLibraryMessage(remote.copy(title = null, inFavorites = true)))
        assertEquals("", articleTitleLabel("  "))
    }

    @Test
    fun shareReceiverMessagesUseToastText() {
        assertEquals("已开始保存文章", shareSaveStartedToastMessage())
        assertEquals("未找到链接", shareInvalidUrlToastMessage())
    }


    @Test
    fun duplicateShareHandsTheArticleOverThroughTheMainActivityIntent() {
        val receiver = File("src/main/kotlin/com/dailysatori/ShareReceiverActivity.kt").readText()
        val activity = File("src/main/kotlin/com/dailysatori/MainActivity.kt").readText()
        val app = File("src/main/kotlin/com/dailysatori/DailySatoriApp.kt").readText()

        assertTrue(File("src/main/kotlin/com/dailysatori/MainActivity.kt").readText()
            .contains("EXTRA_OPEN_ARTICLE"), "跨页面交接必须使用显式 intent extra")
        assertTrue(receiver.contains("putExtra(MainActivity.EXTRA_OPEN_ARTICLE, target.id)"))
        assertTrue(receiver.contains("FLAG_ACTIVITY_CLEAR_TOP"), "详情必须落在首页之上，返回即回首页")
        assertTrue(receiver.contains("FLAG_ACTIVITY_SINGLE_TOP"), "已运行的主活动必须走 onNewIntent")
        assertFalse(receiver.contains("ArticleOpenRequest"), "不允许进程内状态被旧 Activity 抢消费")
        assertTrue(activity.contains("onNewIntent"), "前台/后台已有实例需要从 onNewIntent 接收")
        assertTrue(activity.contains("intent.removeExtra(EXTRA_OPEN_ARTICLE)"), "extras 必须清除，重建不能重放导航")
        assertTrue(app.contains("currentBackStackEntryFlow.first()"), "必须在导航就绪后一次性消费")
        assertTrue(app.contains("onOpenArticleConsumed(articleId)"))
        assertFalse(app.contains("ArticleOpenRequest"))
    }

    @Test
    fun shareReceiverOpensAnExistingArticleInsteadOfStoppingAtTheDuplicateMessage() {
        val source = File("src/main/kotlin/com/dailysatori/ShareReceiverActivity.kt").readText()
        assertTrue(source.contains("MainActivity.EXTRA_OPEN_ARTICLE"))
        assertTrue(source.contains("duplicateIntakeMessage(existing)"))
        assertTrue(source.contains("articleRepo.adoptIntakeIntoMyArticles(url)"))
        assertTrue(source.contains("if (!target.hasBody) return"), "没有可用正文时不打开空文章")
    }

    @Test
    fun shareSaveWorkRunsAsExpeditedUserInitiatedBackgroundWork() {
        val request = buildArticleSaveWorkRequest(
            url = "https://example.com/a",
            normalizedUrl = "https://example.com/a",
        )

        assertEquals(true, request.workSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, request.workSpec.outOfQuotaPolicy)
    }

    @Test
    fun articleProcessingWorkerDoesNotStartForegroundServiceInsideDoWork() {
        val source = File("src/main/kotlin/com/dailysatori/core/worker/ArticleProcessingWorker.kt").readText()

        assertTrue(source.contains("override suspend fun getForegroundInfo(): ForegroundInfo"))
        assertFalse(source.contains("setForeground(createForegroundInfo())"))
    }

    @Test
    fun webViewLoaderReturnsVisibleTextAndHtmlSnapshot() {
        val common = File("../shared/src/commonMain/kotlin/com/dailysatori/platform/WebViewLoader.kt").readText()
        val android = File("../shared/src/androidMain/kotlin/com/dailysatori/platform/WebViewLoader.android.kt").readText()

        assertTrue(common.contains("data class WebViewPageContent"))
        assertTrue(common.contains("readableContent"))
        assertTrue(common.contains("Result<WebViewPageContent>"))
        assertTrue(android.contains("document.body.innerText"))
        assertTrue(android.contains("document.documentElement.outerHTML"))
    }

    @Test
    fun webViewLoaderInjectsReadabilityAndUsesBrowserLikeLoadingSettings() {
        val source = File("../shared/src/androidMain/kotlin/com/dailysatori/platform/WebViewLoader.android.kt").readText()

        assertTrue(source.contains("Readability.js"))
        assertTrue(source.contains("new Readability"))
        assertTrue(source.contains("userAgentString"))
        assertTrue(source.contains("Windows NT 10.0; Win64; x64"))
        assertTrue(source.contains("onReceivedError"))
        assertTrue(source.contains("onReceivedHttpError"))
        assertTrue(source.contains("shouldInterceptRequest"))
    }

    @Test
    fun webViewLoaderWaitsForStableInnerHtmlBeforeCompleting() {
        val source = File("../shared/src/androidMain/kotlin/com/dailysatori/platform/WebViewLoader.android.kt").readText()

        assertTrue(source.contains("document.documentElement.innerHTML"))
        assertTrue(source.contains("stableHtml"))
        assertTrue(source.contains("shouldCompleteWebViewPolling"))
        assertTrue(source.contains("isUsableContent"))
        assertTrue(source.contains("hasUsableContent"))
        assertTrue(source.contains("lastPageContent"))
    }

    @Test
    fun webViewLoaderUsesJsonDecoderForEvaluateJavascriptResult() {
        val source = File("../shared/src/androidMain/kotlin/com/dailysatori/platform/WebViewLoader.android.kt").readText()

        assertTrue(source.contains("JSONTokener"))
        assertFalse(source.contains("replace(\"\\\\n\", \"\\n\")"))
    }

    @Test
    fun webViewLoadingCanBeCancelledByCoroutineCaller() {
        val common = File("../shared/src/commonMain/kotlin/com/dailysatori/platform/WebViewLoader.kt").readText()
        val parser = File("../shared/src/commonMain/kotlin/com/dailysatori/service/parser/ArticleContentFetcher.kt").readText()
        val android = File("../shared/src/androidMain/kotlin/com/dailysatori/platform/WebViewLoader.android.kt").readText()

        assertTrue(common.contains("expect class WebViewLoadHandle"))
        assertTrue(parser.contains("suspendCancellableCoroutine"))
        assertTrue(parser.contains("invokeOnCancellation"))
        assertTrue(android.contains("actual fun cancel()"))
    }

    @Test
    fun articleProcessingWorkerRetriesWhenBackgroundWorkIsCancelled() {
        val source = File("src/main/kotlin/com/dailysatori/core/worker/ArticleProcessingWorker.kt").readText()

        assertTrue(source.contains("CancellationException"))
        assertTrue(source.contains("Result.retry()"))
    }

    @Test
    fun shareCanRetryIncompleteExistingArticles() {
        assertEquals(true, shouldRetryExistingSharedArticle("error"))
        assertEquals(false, shouldRetryExistingSharedArticle("pending"))
        assertEquals(false, shouldRetryExistingSharedArticle("webContentFetched"))
        assertEquals(false, shouldRetryExistingSharedArticle("aiProcessing"))
        assertEquals(false, shouldRetryExistingSharedArticle("retrying"))
        assertEquals(false, shouldRetryExistingSharedArticle("completed"))
    }

    @Test
    fun shareReceiverRetriesExistingArticleBeforeCheckingPendingGate() {
        val source = File("src/main/kotlin/com/dailysatori/ShareReceiverActivity.kt").readText()
        val pendingIndex = source.indexOf("articleProcessingScheduler.isSavePending(url)")
        val retryIndex = source.indexOf("retryExistingArticle(url)")

        assertTrue(retryIndex >= 0)
        assertTrue(pendingIndex >= 0)
        assertTrue(retryIndex < pendingIndex)
    }

    @Test
    fun clipboardFailedArticleRequiresConfirmationAndLookupDoesNotReadBodies() {
        val source = File("src/main/kotlin/com/dailysatori/AppUrlIntakeViewModel.kt").readText()
        val clipboard = source.substringAfter("fun checkClipboard()")
            .substringBefore("fun confirmClipboardUrl()")
        assertTrue(clipboard.contains("articleRepo.findIntakeMatch(url)"))
        assertTrue(clipboard.contains("!shouldRetryExistingSharedArticle(existing.status)"))
        assertTrue(clipboard.contains("clipboardUrl = url"))
        assertFalse(clipboard.contains("enqueueRetrySave"))
        assertFalse(source.contains("getAllSync()"))
    }

    @Test
    fun savePendingMarkerExpiresSoStalePrefsDoNotBlockForever() {
        val source = File("src/main/kotlin/com/dailysatori/core/worker/ArticleProcessingWorker.kt").readText()

        assertTrue(source.contains("SAVE_PENDING_TTL_MS"))
        assertTrue(source.contains("System.currentTimeMillis()"))
        assertTrue(source.contains("getLong(normalizedUrl"))
        assertTrue(source.contains("clearSavePending(normalizedUrl)"))
    }





    @Test
    fun articleInsertUsesAtomicInsertedIdInsteadOfMaxId() {
        val repository = File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/ArticleRepository.kt").readText()
        val queries = File("../shared/src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val insertMethod = repository.substringAfter("fun insert(")
            .substringBefore("fun update(")

        assertTrue(queries.contains("selectArticleByUrl:"))
        assertTrue(insertMethod.contains("insertArticle"))
        assertTrue(insertMethod.contains("selectArticleByUrl"))
        assertTrue(insertMethod.contains("executeAsOne"))
        assertFalse(insertMethod.contains("maxOfOrNull"))
        assertFalse(queries.contains("RETURNING id"))
    }

    @Test
    fun refreshArticleUsesActiveProcessingGuard() {
        val source = File("../shared/src/commonMain/kotlin/com/dailysatori/service/parser/WebpageParserService.kt").readText()
        val refresh = source.substringAfter("suspend fun refreshArticle")
            .substringBefore("suspend fun reprocessArticle")

        assertTrue(refresh.contains("markArticleActive(articleId)"))
        assertTrue(refresh.contains("requestRefreshAfterProcessing(articleId)"))
        assertTrue(refresh.contains("finishQueuedArticle(articleId)"))
        assertTrue(source.contains("articleRepo.updateStatus(articleId, \"pending\")"))
    }

    @Test
    fun refreshOpensTheUrlAgainWhileQueueAndReprocessReuseTheStoredBody() {
        val source = File("../shared/src/commonMain/kotlin/com/dailysatori/service/parser/WebpageParserService.kt").readText()
        val refresh = source.substringAfter("suspend fun refreshArticle(")
            .substringBefore("suspend fun refreshArticleWithXApi")
        val reprocess = source.substringAfter("suspend fun reprocessArticle(")
            .substringBefore("private fun findExistingArticleByUrl(")
        val queue = source.substringAfter("private fun drainProcessingQueue")
            .substringBefore("private fun setProcessingState")

        assertTrue(source.contains("existingArticleOriginalExtractedContent(article)"))
        // 手动刷新必须真的打开页面，不能用已保存的正文顶替。
        assertFalse(refresh.contains("existingArticleOriginalExtractedContent"))
        assertTrue(refresh.contains("val extracted = extractContent(url)"))
        // 抓取成功即使内容相同也重跑 AI。
        assertTrue(refresh.contains("processAiTasks(articleId, extracted, forceAi = true)"))
        // 抓取失败保留原标题与已有内容。
        assertTrue(refresh.contains("restoreArticleAfterFailedRefresh(articleId, article)"))
        // 每篇文章只保留一个刷新意图，队列执行时统一重抓并强制 AI。
        assertTrue(source.contains("refreshIntents += articleId"))
        assertTrue(source.contains("refreshIntents.remove(articleId) == true"))
        assertTrue(source.contains("articleId in refreshIntents && articleId !in pendingProcessingIds"))
        assertTrue(queue.contains("if (refresh) null else existingArticleOriginalExtractedContent(article)"))
        assertTrue(queue.contains("processAiTasks(articleId, extracted, forceAi = refresh)"))
        assertTrue(queue.contains("article.url?.let { extractContent(it) }"))
        // 普通补处理和重译都必须使用数据库中的同一份原文，不能回退到抓取。
        assertTrue(reprocess.contains("val body = article.reusableOriginalBody()"))
        assertTrue(reprocess.contains("val extracted = existingArticleOriginalExtractedContent(article)?.copy(content = body)"))
        assertFalse(reprocess.contains("extractContent("))
        assertTrue(reprocess.contains("processAiTasks(articleId, extracted, retranslate = retranslate)"))
    }


    @Test
    fun resumeQueuesRecoverableArticlesWhenSlotsAreFull() {
        val source = File("../shared/src/commonMain/kotlin/com/dailysatori/service/parser/WebpageParserService.kt").readText()
        val resume = source.substringAfter("suspend fun resumeInterruptedProcessing")
            .substringBefore("suspend fun saveWebpage")

        assertFalse(resume.contains("if (!markArticleActive(article.id)) return@forEach"))
        assertTrue(resume.contains("enqueueArticleProcessing(article.id)"))
    }


    @Test
    fun androidWebViewLoaderSerializesPageLoads() {
        val source = File("../shared/src/androidMain/kotlin/com/dailysatori/platform/WebViewLoader.android.kt").readText()

        assertTrue(source.contains("pendingLoads"))
        assertTrue(source.contains("activeLoad"))
        assertTrue(source.contains("startNextLoad()"))
        assertTrue(source.contains("finishLoad(load)"))
    }


    @Test
    fun shareRetryWorkReplacesExistingStuckWork() {
        val source = File("src/main/kotlin/com/dailysatori/core/worker/ArticleProcessingWorker.kt").readText()

        assertTrue(source.contains("enqueueRetrySave"))
        assertTrue(source.contains("ExistingWorkPolicy.REPLACE"))
    }

    @Test
    fun backgroundShareSaveRetriesTransientFailureBeforeClearingPendingMarker() {
        val source = File("src/main/kotlin/com/dailysatori/core/worker/ArticleProcessingWorker.kt").readText()
        val saveMode = source.substringAfter("MODE_SAVE ->")
            .substringBefore("MODE_RESUME ->")
        val exceptionBranch = saveMode.substringAfter("catch (e: Exception)")
        val retryIndex = exceptionBranch.indexOf("Result.retry()")
        val clearIndex = exceptionBranch.indexOf("clearPendingSave()")

        assertTrue(source.contains("MAX_SAVE_ATTEMPTS"))
        assertTrue(retryIndex >= 0)
        assertTrue(clearIndex >= 0)
        assertTrue(retryIndex < clearIndex)
    }

    @Test
    fun parserResumeModePropagatesCancellationToWorkerRetry() {
        val source = File("../shared/src/commonMain/kotlin/com/dailysatori/service/parser/WebpageParserService.kt").readText()
        val resumeCatch = source.substringAfter("suspend fun resumeInterruptedProcessing")
            .substringBefore("private fun enqueueArticleProcessing")

        assertTrue(resumeCatch.contains("shouldPersistArticleProcessingError"))
        assertTrue(resumeCatch.contains("article(s) remain incomplete"))
    }

    @Test
    fun resumeWorkerRetriesIncompleteArticlesWithABoundedAttemptCount() {
        assertTrue(shouldRetryArticleResume(0))
        assertTrue(shouldRetryArticleResume(1))
        assertFalse(shouldRetryArticleResume(2))

        val source = File("src/main/kotlin/com/dailysatori/core/worker/ArticleProcessingWorker.kt").readText()
        val resumeMode = source.substringAfter("MODE_RESUME ->").substringBefore("else -> Result.failure()")
        assertTrue(resumeMode.contains("shouldRetryArticleResume(runAttemptCount)"))
    }

    @Test
    fun parserDoesNotUseFxTwitterExtraction() {
        val directory = File("../shared/src/commonMain/kotlin/com/dailysatori/service/parser")
        val source = listOf("WebpageParserService.kt", "ArticleContentFetcher.kt", "ExtractedArticleContent.kt")
            .joinToString("\n") { directory.resolve(it).readText() }

        assertFalse(source.contains("api.fxtwitter.com"))
        assertFalse(source.contains("extractTwitterContent"))
    }

    @Test
    fun resumeQueryIncludesLegacyCancellationErrors() {
        val source = File("../shared/src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val query = source.substringAfter("selectRecoverableArticles:")
            .substringBefore("selectArticlesByTag:")

        assertTrue(query.contains("status = 'error'"))
        assertTrue(query.contains("cancelled"))
    }

    @Test
    fun scrollsToTopOnlyAfterArticleWasAdded() {
        assertEquals(false, shouldScrollToTopAfterArticleAdded(0))
        assertEquals(true, shouldScrollToTopAfterArticleAdded(1))
    }

    @Test
    fun countsNewLeadingArticlesAboveRememberedItem() {
        assertEquals(0, countNewLeadingArticles(listOf(10, 9, 8), rememberedTopArticleId = 10))
        assertEquals(2, countNewLeadingArticles(listOf(12, 11, 10, 9), rememberedTopArticleId = 10))
        assertEquals(0, countNewLeadingArticles(listOf(12, 11, 10, 9), rememberedTopArticleId = null))
        assertEquals(0, countNewLeadingArticles(listOf(12, 11, 10, 9), rememberedTopArticleId = 7))
    }

    @Test
    fun showsNewArticleIndicatorOnlyWhenUserIsAwayFromTop() {
        assertEquals(false, shouldShowNewArticlesIndicator(newCount = 0, isAtTop = false))
        assertEquals(false, shouldShowNewArticlesIndicator(newCount = 2, isAtTop = true))
        assertEquals(true, shouldShowNewArticlesIndicator(newCount = 2, isAtTop = false))
    }
}

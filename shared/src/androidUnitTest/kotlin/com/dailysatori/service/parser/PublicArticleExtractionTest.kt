package com.dailysatori.service.parser

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.platform.WebViewLoader
import com.dailysatori.service.externalfavorites.XBookmarksConnector
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PublicArticleExtractionTest {
    @Test
    fun shortLoginAndChallengePagesDoNotBecomeArticleBodies() = runBlocking {
        withFetcher { fetcher, page, _ ->
            page(ExtractedContent("Login", "登录后继续阅读", null, null))
            assertFailsWith<IllegalStateException> {
                fetcher.extractPublicArticle("https://example.com/login")
            }
            page(ExtractedContent("Challenge", "Just a moment...", null, null))
            assertFailsWith<IllegalStateException> {
                fetcher.extractPublicArticle("https://example.com/challenge")
            }
        }
    }

    @Test
    fun validNonXLongBodyStillPasses() = runBlocking {
        withFetcher { fetcher, page, _ ->
            val body = "这是一段足够长的有效正文，用于验证公开文章提取仍然可用。".repeat(20)
            page(ExtractedContent("Valid", body, null, null))
            assertEquals(body, fetcher.extractPublicArticle("https://example.com/article").content)
        }
    }

    @Test
    fun xStatusAndArticleNeverReachThePublicLoader() = runBlocking {
        withFetcher { fetcher, page, calls ->
            assertFailsWith<IllegalStateException> {
                fetcher.extractPublicArticle("https://x.com/daily/status/123")
            }
            assertFailsWith<IllegalStateException> {
                fetcher.extractPublicArticle("https://x.com/i/article/456")
            }
            assertEquals(0, calls.value)
            page(ExtractedContent("unused", "unused", null, null))
        }
    }

    @Test
    fun cancellationIsNotConvertedIntoAFallbackArticle() = runBlocking {
        withFetcher(extractor = { throw CancellationException("cancelled") }) { fetcher, _, _ ->
            assertFailsWith<CancellationException> {
                fetcher.extractPublicArticle("https://example.com/article")
            }
        }
    }

    private fun withFetcher(
        extractor: (suspend (String) -> ExtractedContent)? = null,
        block: suspend (ArticleContentFetcher, (ExtractedContent) -> Unit, Counter) -> Unit,
    ) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val calls = Counter()
            var next: ExtractedContent? = null
            val fetcher = ArticleContentFetcher(
                WebViewLoader(),
                ExternalFavoriteSourceRepository(db),
                XBookmarksConnector(),
                ExternalFavoriteItemRepository(db),
                publicPageExtractor = extractor ?: {
                    calls.value += 1
                    next ?: throw IllegalStateException("no fixture")
                },
            )
            block(fetcher, { next = it }, calls)
        }
    }

    private class Counter { var value = 0 }
}

package com.dailysatori

import com.dailysatori.data.repository.ArticleScopeHit
import com.dailysatori.shared.db.Article
import com.dailysatori.ui.feature.article.ArticlesState
import com.dailysatori.ui.feature.article.OTHER_SOURCE_HITS_LIMIT
import com.dailysatori.ui.feature.article.otherSourceHitsFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArticleScopeHitsTest {
    private fun card(id: Long) = Article(id = id, title = "标题$id", ai_title = null, ai_content = null,
        ai_markdown_content = null, original_markdown_content = null, url = "https://example.com/$id",
        is_favorite = 0, source_type = "local", comment = null, status = "completed", cover_image = null,
        cover_image_url = null, pub_date = null, created_at = id, updated_at = id, origin_cloud_denied = 0)

    private fun hit(id: Long, sourceType: String = "local", inFavorites: Boolean = false,
        inRemoteSync: Boolean = false, inMyArticles: Boolean = true) =
        ArticleScopeHit(id, "标题$id", null, sourceType, inFavorites, inRemoteSync, inMyArticles)

    @Test
    fun alreadyVisibleRowsAreNeverRepeatedAndAreNotCounted() {
        val state = ArticlesState(articles = listOf(card(1), card(2)), searchQuery = "关键词")
        val result = otherSourceHitsFor(state, listOf(hit(1), hit(2), hit(3)))

        assertEquals(listOf(3L), result.otherSourceHits.map { it.id })
        assertFalse(result.otherSourceHitsMore)
    }

    @Test
    fun hintStaysSmallAndAdmitsWhenMoreMatchesExist() {
        val state = ArticlesState(searchQuery = "关键词")
        val result = otherSourceHitsFor(state, (1L..OTHER_SOURCE_HITS_LIMIT + 3).map { hit(it) })

        assertEquals(OTHER_SOURCE_HITS_LIMIT.toInt(), result.otherSourceHits.size)
        assertTrue(result.otherSourceHitsMore, "被截断时必须说明只列出部分")
    }

    @Test
    fun emptyQueryOrNoMatchesProducesNoHintOrPhantomCount() {
        val empty = otherSourceHitsFor(ArticlesState(searchQuery = ""), emptyList())
        assertEquals(emptyList(), empty.otherSourceHits)
        assertFalse(empty.otherSourceHitsMore)

        val blank = otherSourceHitsFor(ArticlesState(searchQuery = "关键词"), emptyList())
        assertEquals(emptyList(), blank.otherSourceHits)
        assertFalse(blank.otherSourceHitsMore)
    }

    @Test
    fun eachHitNamesTheScopeThatActuallyOwnsIt() {
        // A manual article that also exists in a remote-sync view still lives in 我的文章.
        assertEquals("我的文章", hit(1, inRemoteSync = true).originLabel)
        assertEquals("收藏", hit(2, inFavorites = true, inMyArticles = false).originLabel)
        assertEquals("远程新闻", hit(3, sourceType = "remote_news", inMyArticles = false).originLabel)
        assertEquals("远程同步", hit(4, inRemoteSync = true, inMyArticles = false).originLabel)
        assertEquals("今日要闻", hit(5, inMyArticles = false).originLabel)
    }
}

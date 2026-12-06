package com.dailysatori.service.articleai

import com.dailysatori.data.repository.ArticleAiRepository
import kotlin.test.*

/**
 * The history walk reads the whole library, so it must stay bounded: the 2026-12-05 crash was an
 * OutOfMemoryError while every remote body was materialised and scanned at once.
 */
class ArticleAiHistoryWalkTest {
    private fun body(index: Int): String =
        ("History benchmark paragraph " + index + " describes one imported article. ").repeat(24)

    @Test fun walkReadsBoundedKeysetPagesInsteadOfOneWholeLibraryQuery() = withArticleAiFixture {
        val ids = (0 until HISTORY_PAGE * 2 + 3).map { save("walk-page-" + it, body(it)) }
        resetCounters()
        val candidates = repo.historyCandidates()
        val queries = executedSql().filterKeys { it.contains("source_type = 'remote_news'") }
        assertEquals(1, queries.size, "一次历史遍历只应使用一个分页查询：" + queries.keys)
        val (sql, executions) = queries.entries.single()
        assertTrue(sql.contains("LIMIT"), "历史遍历必须分页，不能一次取回整库正文：" + sql)
        assertTrue(sql.contains("id < ?"), "分页必须使用 id 键集上界：" + sql)
        assertTrue(executions >= 2, "多页历史必须分多次查询读取，实际 " + executions + " 次")
        assertFalse(sql.contains("SELECT article.*"), "分页查询不得取回整行正文：" + sql)
        assertEquals(ids.reversed(), candidates.map { it.id }, "最新优先且不重排")
        assertEquals(ids.size, queue.historyStatus().pending)
    }

    @Test fun duplicateBodyAcrossAPageBoundaryKeepsTheNewestArticleOnly() = withArticleAiFixture {
        val total = HISTORY_PAGE + 8
        val bodies = (0 until total).map { body(it) }.toMutableList()
        // Read in reverse insertion order: the last row on page one and the first row on page two.
        val newer = total - HISTORY_PAGE
        val older = newer - 1
        bodies[older] = bodies[newer]
        val ids = bodies.mapIndexed { index, text -> save("walk-dedupe-" + index, text) }
        val candidates = repo.historyCandidates().map { it.id }
        assertEquals(ids.reversed().filter { it != ids[older] }, candidates)
        assertTrue(ids[newer] in candidates)
        assertEquals(ids.size - 1, queue.historyStatus().pending)
    }

    @Test fun lastPageIsExactForFullAndPartialPages() = withArticleAiFixture {
        val full = (0 until HISTORY_PAGE * 2).map { save("walk-full-" + it, body(it)) }
        assertEquals(full.size, repo.historyCandidates().size, "整页结束时不能重复或补出多余候选")
        val extra = save("walk-tail", body(HISTORY_PAGE * 2))
        assertEquals(full.size + 1, repo.historyCandidates().size, "末页不足一页时必须包含剩余的候选")
        assertEquals(extra, repo.historyCandidates().first().id)
    }

    @Test fun startHistoryEnqueuesEveryWalkedCandidateIncludingTheLastPage() = withArticleAiFixture {
        val ids = (0 until HISTORY_PAGE * 2 + 3).map { save("walk-start-" + it, body(it)) }
        assertEquals(ids.size, queue.historyStatus().pending)
        assertTrue(requests.isEmpty())
        queue.startHistory()
        assertEquals(ids.size.toLong(), queuedJobCount(), "历史启动必须把含末页的候选实际入队")
        assertEquals(0, queue.historyStatus().pending, "已入队的文章不再是待处理候选")
    }

    private companion object {
        val HISTORY_PAGE = ArticleAiRepository.HISTORY_PAGE
    }
}

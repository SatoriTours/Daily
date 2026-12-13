package com.dailysatori.service.book

import kotlin.test.assertNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BookIntelligenceServiceTest {
    @Test
    fun outlinesDoNotNeedAWebSearchQuery() {
        val response = """[{"title":"选择也意味着放弃","brief":"每次选择都有代价，需要明确取舍。"}]"""
        assertEquals("选择也意味着放弃", parseBookViewpointOutlineJson(response).singleOrNull()?.title)
    }

    @Test
    fun ignoresMalformedOutlinesLabelsAndInjectedBookTitles() {
        val response = """[
            null,{"title":1234}, {"title":"标签","brief":"这是足够长的解释但不是观点句"},
            {"title":"《三体》里的故事","brief":"不应该用书名来给观点充数"},
            {"title":"看不见的也会影响选择","brief":"隐藏的信息会影响一个人对风险的判断。","searchQuery":"旧字段"}
        ]"""
        assertEquals("看不见的也会影响选择", parseBookViewpointOutlineJson(response).single().title)
        assertTrue(parseBookViewpointOutlineJson("not JSON").isEmpty())
    }

    @Test
    fun optionalThemeIsSeparateFromTheTextAndMergesOnlyItsOwnMetadata() {
        val body = "观点正文。".repeat(15)
        val story = "虚构故事。".repeat(32)
        val prior = """{"outline":{"brief":"保留"},"readingArtTheme":"sea"}"""
        fun parse(value: String) = checkNotNull(parseBookViewpointEnrichmentJson(
            """{"content":"$body","example":"$story","artTheme":$value}""", "观点标题",
        ))
        for (theme in BookArtTheme.entries) {
            val draft = parse("\"${theme.id}\"")
            assertEquals(BookViewpointDraft("观点标题", body, story, theme), draft)
            assertEquals(theme, storedBookArtTheme(draft.outlineJson()))
            assertEquals("""{"outline":{"brief":"保留"},"readingArtTheme":"${theme.id}"}""", draft.outlineJson(prior))
        }
        for (value in listOf("null", "123", "[]", "{}", "\"ocean\"", "\"lake|snow\"")) {
            val draft = parse(value)
            assertEquals(BookViewpointDraft("观点标题", body, story), draft)
            assertEquals("", draft.outlineJson())
            assertEquals("""{"outline":{"brief":"保留"}}""", draft.outlineJson(prior))
            assertEquals("bad", draft.outlineJson("bad"))
        }
    }

    @Test
    fun bodyAndStoryAreRequiredAndAiCannotRewriteTheGivenTitle() {
        val body = "判断之前先分清事实和推测。".repeat(4)
        val story = "小林以为邻居不再理他，后来才知道邻居在照顾家人。".repeat(6)
        val response = """{"title":"改写标题","content":"$body","example":"$story"}"""
        assertEquals(BookViewpointDraft("原题", body, story), parseBookViewpointEnrichmentJson(response, "原题"))
        assertNull(parseBookViewpointEnrichmentJson(response.replace(story, "太短"), "原题"))
        assertNull(parseBookViewpointEnrichmentJson(response.replace(body, ""), "原题"))
        assertNull(parseBookViewpointEnrichmentJson("""{"content":[],"example":{}}""", "原题"))
    }
}

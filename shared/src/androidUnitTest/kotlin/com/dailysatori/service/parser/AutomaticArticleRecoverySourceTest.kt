package com.dailysatori.service.parser

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutomaticArticleRecoverySourceTest {
    @Test
    fun automaticRecoveryUsesPublicPageAndNeverTheXOfficialExtractor() {
        val source = File("src/commonMain/kotlin/com/dailysatori/service/parser/WebpageParserService.kt").readText()
        val resume = source.substringAfter("private suspend fun resumeArticleProcessing")
            .substringBefore("private fun updateArticleAfterExtraction")
        assertTrue(resume.contains("extractPublicArticle(it)"))
        assertFalse(resume.contains("extractContent(it)"))
        assertTrue(resume.indexOf("extractPublicArticle(it)") < resume.indexOf("updateArticleAfterExtraction"))
        assertTrue(resume.indexOf("extractPublicArticle(it)") < resume.indexOf("processAiTasks"))
    }

    @Test
    fun backgroundSupplementConstructionHasNoOfficialXFallback() {
        val source = File("src/commonMain/kotlin/com/dailysatori/service/externalfavorites/ExternalFavoriteSupplementResolver.kt").readText()
        val production = source.substringAfter("constructor(webpageParserService: WebpageParserService)")
            .substringBefore("override suspend fun resolve")
        assertTrue(production.contains("extractPublicArticle(url)"))
        assertFalse(production.contains("fetchPostById"))
        assertFalse(production.contains("refreshAuth"))
    }
}

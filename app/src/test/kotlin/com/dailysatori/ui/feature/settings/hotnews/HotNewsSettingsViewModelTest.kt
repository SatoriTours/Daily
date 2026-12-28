package com.dailysatori.ui.feature.settings.hotnews

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.hotnews.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class HotNewsSettingsViewModelTest {
    @Test fun editorRejectsInvalidAddressesThenPersistsValidFeedAndEnabledState() = withModel { model, service, _ ->
        model.edit(HotNewsPlatform.XIAOHONGSHU)
        assertFalse(model.state.value.saveCompleted)
        model.updateFeedUrl("javascript:alert(1)")
        model.saveFeedUrl()
        assertNotNull(model.state.value.editorError)
        assertFalse(model.state.value.saveCompleted)
        assertEquals(HotNewsPlatform.XIAOHONGSHU, model.state.value.editor)
        assertEquals("", service.preferences.value.source(HotNewsPlatform.XIAOHONGSHU).feedUrl)
        model.updateFeedUrl(" https://feed.example/xiaohongshu/user-id/notes ")
        model.saveFeedUrl()
        withTimeout(5_000) { model.state.first { !it.saving && it.editor == null } }
        assertTrue(model.state.value.saveCompleted)
        model.closeEditor()
        assertFalse(model.state.value.saveCompleted)
        assertEquals("https://feed.example/xiaohongshu/user-id/notes",
            service.preferences.value.source(HotNewsPlatform.XIAOHONGSHU).feedUrl)
        model.setEnabled(HotNewsPlatform.XIAOHONGSHU, false)
        withTimeout(5_000) { model.state.first { !it.saving && !it.preferences.source(HotNewsPlatform.XIAOHONGSHU).enabled } }
        assertFalse(service.preferences.value.source(HotNewsPlatform.XIAOHONGSHU).enabled)
    }

    @Test fun xFeedEditorPersistsTheAddressAndProbesOnlyThatFeedWithoutTranslation() = withModel { model, service, requests ->
        model.edit(HotNewsPlatform.X)
        assertEquals(HotNewsPlatform.X, model.state.value.editor)
        model.updateFeedUrl("https://feeds.example/x?channel=tech")
        model.saveFeedUrl()
        withTimeout(5_000) { model.state.first { !it.saving && it.editor == null } }
        assertEquals("https://feeds.example/x?channel=tech", service.preferences.value.source(HotNewsPlatform.X).feedUrl)
        model.test(HotNewsPlatform.X)
        val result = withTimeout(5_000) { model.state.first { it.testing == null && it.message != null } }
        assertEquals("X：成功获取 1 条内容", result.message)
        // Saving pre-reads the candidate address and the explicit test reads it once more; nothing else
        // is touched and no translation or board write happens.
        assertEquals(
            listOf("https://feeds.example/x?channel=tech", "https://feeds.example/x?channel=tech"),
            requests,
        )
        assertEquals(listOf("https://feeds.example/x?channel=tech"), requests.distinct())
        assertTrue(service.boards.value.all { it.items.isEmpty() })
    }

    @Test fun anHtmlAnswerIsNeverStoredAsThePlatformFeed() = withModel(body = "<html><body>not a feed</body></html>") { model, service, _ ->
        val before = service.preferences.value.source(HotNewsPlatform.XIAOHONGSHU).feedUrl
        model.edit(HotNewsPlatform.XIAOHONGSHU)
        model.updateFeedUrl("https://feeds.example/html")
        model.saveFeedUrl()

        val result = withTimeout(5_000) { model.state.first { !it.saving && it.editorError != null } }

        assertTrue(result.editorError.orEmpty().contains("失败"), result.editorError)
        assertEquals(before, service.preferences.value.source(HotNewsPlatform.XIAOHONGSHU).feedUrl,
            "a candidate that does not read as a feed leaves the stored address untouched")
    }

    @Test fun switchingADisabledSourceToOfficialIsProvenAndKeepsTheFeedOnFailure() =
        withModel(body = "<html><body>no projects</body></html>") { model, service, _ ->
            service.configure(HotNewsPlatform.GITHUB, false, "https://feed.example/gh.rss")
            model.edit(HotNewsPlatform.GITHUB)
            model.updateMode(HOT_NEWS_MODE_OFFICIAL)
            model.saveFeedUrl()

            val result = withTimeout(5_000) { model.state.first { !it.saving && it.editorError != null } }
            assertTrue(result.editorError.orEmpty().contains("失败"), result.editorError)
            val stored = service.preferences.value.source(HotNewsPlatform.GITHUB)
            assertEquals(HOT_NEWS_MODE_RSS, stored.mode, "a failed switch keeps the working feed")
            assertEquals("https://feed.example/gh.rss", stored.feedUrl)
            assertFalse(stored.enabled)
        }

    @Test fun switchingToOfficialKeepsTheStoredAddressForSwitchingBack() =
        withModel(body = """<article class="Box-row"><h2><a href="/acme/rocket">rocket</a></h2>
            <span class="d-inline-block float-sm-right">7 stars today</span></article>""") { model, service, _ ->
            service.configure(HotNewsPlatform.GITHUB, false, "https://feed.example/gh.rss")
            model.edit(HotNewsPlatform.GITHUB)
            model.updateMode(HOT_NEWS_MODE_OFFICIAL)
            model.saveFeedUrl()

            withTimeout(5_000) { model.state.first { !it.saving && it.editor == null } }
            val stored = service.preferences.value.source(HotNewsPlatform.GITHUB)
            assertEquals(HOT_NEWS_MODE_OFFICIAL, stored.mode)
            assertEquals("https://feed.example/gh.rss", stored.feedUrl, "the address is not dropped")
        }

    @Test fun testingXWithoutAFeedPromptsConfigurationWithoutARequest() = withModel { model, _, requests ->
        model.test(HotNewsPlatform.X)
        val result = withTimeout(5_000) { model.state.first { it.testing == null && it.message != null } }
        assertTrue(result.message.orEmpty().contains("配置 RSS"), result.message)
        assertTrue(requests.isEmpty())
    }

    private fun withModel(
        body: String = """<rss version="2.0"><channel><item><title>测试新闻</title><link>https://x.com/sample/status/123</link></item></channel></rss>""",
        block: suspend (HotNewsSettingsViewModel, HotNewsService, List<String>) -> Unit,
    ) = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                val settings = SettingRepository(DailySatoriDatabase(driver))
                val i18n = I18nService(settings).apply {
                    loadTranslation("zh", File("src/main/assets/i18n/zh.yaml").readText())
                    init("zh")
                }
                val requests = mutableListOf<String>()
                HttpClient(MockEngine { request ->
                    requests += request.url.toString()
                    respond(body)
                }).use { http ->
                    val client = HotNewsClient(http)
                    val service = HotNewsService(client, HotNewsStore(settings), { error("Must not call AI") })
                    val model = HotNewsSettingsViewModel(service, client, i18n)
                    try { block(model, service, requests) }
                    finally { model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin() }
                }
            }
        } finally { Dispatchers.resetMain() }
    }
}

package com.dailysatori.ui.feature.book

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.*
import com.dailysatori.service.book.BookReflectionService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class BookReflectionStreamingTest {
    @Test fun stoppingFlushesVisibleButUncheckpointedTextAndRetryFinishes() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val body = ByteChannel(autoFlush = true)
        val headers = headersOf(HttpHeaders.ContentType, "text/event-stream")
        fun chunk(text: String) = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"}}]}\n\n"
        var attempts = 0
        val client = HttpClient(MockEngine {
            if (++attempts == 1) respond(body, headers = headers)
            else respond(chunk("完整") + "data: [DONE]\n\n", headers = headers)
        })
        var model: BookReflectionViewModel? = null
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val config = AIConfigRepository(db)
            config.insert("openai", "https://example.test/v1", "test", "model", 1)
            val repo = BookViewpointAiRepository(db)
            val vm = BookReflectionViewModel(repo, BookReflectionService(AiService(client), AiConfigService(config),
                AiConversationSessionStore(SettingRepository(db))))
            model = vm
            withTimeout(10_000) {
                vm.openViewpoint(1, "书", "作者", "观点", "内容", "")
                val session = vm.state.first { it.activeSession != null }.activeSession!!.id
                vm.sendMessage("测试")
                val stream = (1..50).joinToString("") { chunk("字") }
                body.writeStringUtf8(stream)
                val partial = "字".repeat(50)
                vm.state.first { it.streamingAnswer?.content == partial }
                val checkpoint = repo.getMessagesBySession(session).last()
                assertTrue(checkpoint.content.isNotEmpty() && checkpoint.content.length < 50)
                vm.stopGeneration()
                vm.state.first { !it.isProcessing && it.messages.lastOrNull()?.status == "stopped" }
                val stopped = repo.getMessagesBySession(session).last()
                assertEquals(partial, stopped.content)
                assertEquals("stopped", stopped.status)
                vm.retryLatest()
                vm.state.first { !it.isProcessing && it.messages.lastOrNull()?.content == "完整" }
                assertEquals(1, repo.getMessagesBySession(session).count { it.role == "user" })
            }
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            client.close()
            driver.close()
            Dispatchers.resetMain()
        }
    }
}

package com.dailysatori.ui.feature.aiconfig

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.findProvider
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AiConfigEditViewModelTest {
    @Test fun loadEditDiscardTestAndSaveAreSeparateActions() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine {
            requests += it.url.host
            respond("echoed-draft-key", HttpStatusCode.Unauthorized)
        })
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = AIConfigRepository(db)
            repo.insert("deepseek", "https://api.deepseek.com/v1", "original", "deepseek-flash", 1)
            repo.insert("openai", "https://other.example/v1", "other", "old-model")
            val i18n = I18nService(SettingRepository(db)).apply {
                loadTranslation("zh", File("../shared/src/commonMain/resources/i18n/zh.yaml").readText())
                init("zh")
            }
            val vm = AiConfigEditViewModel(repo, AiService(client), i18n)
            val state = vm.state
            withTimeout(5_000) { state.first { it.editable } }
            assertTrue(state.value.online)
            assertFalse(state.value.canSave)
            vm.updateCustomModelName("deepseek-v4-flash")
            assertFalse(state.value.online)
            vm.selectProvider(findProvider("openai")!!)
            assertTrue(state.value.apiToken.isEmpty())
            vm.discardChanges()
            assertTrue(state.value.online)
            vm.updateAddress("https://api.deepseek.com/another")
            assertTrue(state.value.apiToken.isEmpty())
            assertFalse(state.value.online)
            vm.updateAddress("https://new.example/v1")
            vm.updateApiToken("draft-key")
            assertTrue(requests.isEmpty())
            assertEquals("original", repo.getDefault()?.api_token)
            vm.testConnection()
            withTimeout(5_000) { state.first { !it.isTesting && it.isError } }
            assertFalse(state.value.message.orEmpty().contains("draft-key"))
            assertEquals("original", repo.getDefault()?.api_token)
            vm.save()
            withTimeout(5_000) { state.first { !it.isSaving && !it.hasChanges } }
            assertEquals(listOf("new.example"), requests)
            assertEquals("https://new.example/v1", repo.getDefault()?.api_address)
            assertEquals(3, repo.getAllSync().size)
            vm.viewModelScope.cancel()
        } finally {
            client.close()
            driver.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun addressesWithCredentialsOrQueriesAreNeverReusable() {
        listOf("https://user@host.test", "https://host.test?key=1", "http://host.test", "https://host.test#x")
            .forEach { assertFalse(validAddress(it)) }
        assertTrue(validAddress("http://localhost:11434"))
    }
}

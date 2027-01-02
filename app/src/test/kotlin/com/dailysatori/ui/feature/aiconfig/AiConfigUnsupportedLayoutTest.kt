package com.dailysatori.ui.feature.aiconfig

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.diary.SpeechSettingsService
import com.dailysatori.service.diary.SpeechTranscriptionApi
import com.dailysatori.service.diary.TinyAsrModelState
import com.dailysatori.service.diary.TinyAsrRuntime
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.settings.speech.SpeechSettingsViewModel
import com.dailysatori.ui.theme.DailySatoriTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.io.File
import kotlinx.coroutines.cancel
import kotlin.test.*
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h710dp-xhdpi")
class AiConfigUnsupportedLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun unsupportedLocalEngineShowsClearMessageAndKeepsCloudAvailable() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val driver = AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null)
        val db = DailySatoriDatabase(driver)
        val repo = AIConfigRepository(db)
        val settings = SettingRepository(db)
        val i18n = I18nService(settings).apply {
            loadTranslation("zh", File("src/main/assets/i18n/zh.yaml").readText())
            init("zh")
        }
        val client = HttpClient(MockEngine { error("Unexpected request") })
        val text = AiConfigEditViewModel(repo, AiService(client), i18n)
        val voice = SpeechSettingsViewModel(
            SpeechSettingsService(settings, AiConfigService(repo)), SpeechTranscriptionApi(client), i18n,
            object : TinyAsrRuntime {
                override fun libraryVersion(): Int = 0
                override suspend fun modelState(language: String): TinyAsrModelState = TinyAsrModelState.NotDownloaded
                override suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)?) = error("must not download")
                override suspend fun deleteModel(language: String) = Unit
                override suspend fun transcribeFile(
                    localPath: String, language: String, onProgress: ((Float) -> Unit)?,
                ): String = error("must not transcribe")
                override suspend fun transcribeBytes(
                    bytes: ByteArray, fileName: String, language: String, onProgress: ((Float) -> Unit)?,
                ): String = error("must not transcribe")
            },
        )
        try {
            compose.setContent {
                DailySatoriTheme(darkTheme = false) {
                    AiConfigScreen({}, text, voice, i18n)
                }
            }
            compose.waitUntil(10_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                text.state.value.editable && voice.state.value.loaded
            }
            compose.onNodeWithText("语音模型").performClick()
            compose.onNodeWithText("阿里云百炼").performScrollTo().performClick()
            compose.onNodeWithText("TinyASR（本地离线）").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("当前设备架构不支持本地语音引擎，请改用云端语音服务。").assertIsDisplayed()
            compose.onNodeWithText("下载模型").assertDoesNotExist()
            compose.onNodeWithText("选择音频并测试").assertIsNotEnabled()
            compose.onNodeWithText("保存").assertIsNotEnabled()
        } finally {
            text.viewModelScope.cancel()
            voice.viewModelScope.cancel()
            client.close()
            driver.close()
        }
    }
}

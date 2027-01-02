package com.dailysatori.ui.feature.aiconfig

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h710dp-xhdpi")
class AiConfigLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun switchingTabsAndCancellingNeverSavesOrConnects() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val driver = AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null)
        val db = DailySatoriDatabase(driver)
        val repo = AIConfigRepository(db)
        repo.insert("deepseek", "https://api.deepseek.com/v1", "fixture", "deepseek-flash", 1)
        val settings = SettingRepository(db)
        val i18n = I18nService(settings).apply {
            loadTranslation("zh", File("src/main/assets/i18n/zh.yaml").readText())
            init("zh")
        }
        val requests = AtomicInteger()
        val client = HttpClient(MockEngine { requests.incrementAndGet(); error("Unexpected request") })
        val text = AiConfigEditViewModel(repo, AiService(client), i18n)
        val voice = SpeechSettingsViewModel(
            SpeechSettingsService(settings, AiConfigService(repo)), SpeechTranscriptionApi(client), i18n,
            object : TinyAsrRuntime {
                override fun libraryVersion(): Int = 10
                override suspend fun modelState(language: String): TinyAsrModelState = TinyAsrModelState.NotDownloaded
                override suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)?) = Unit
                override suspend fun deleteModel(language: String) = Unit
                override suspend fun transcribeFile(
                    localPath: String, language: String, onProgress: ((Float) -> Unit)?,
                ): String = "fixture"
                override suspend fun transcribeBytes(
                    bytes: ByteArray, fileName: String, language: String, onProgress: ((Float) -> Unit)?,
                ): String = "fixture"
            },
        )
        val dark = mutableStateOf(false)
        var left = false
        try {
            compose.setContent {
                DailySatoriTheme(darkTheme = dark.value) {
                    AiConfigScreen({ left = true }, text, voice, i18n)
                }
            }
            compose.waitUntil(10_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                text.state.value.editable && voice.state.value.loaded
            }
            compose.onNodeWithText("支持联网找书").assertIsDisplayed()
            compose.onNodeWithText("fixture", substring = true).assertDoesNotExist()
            compose.onNodeWithText("保存").assertIsNotEnabled()
            capture("text")
            compose.onNodeWithText("语音模型").performClick()
            compose.onNodeWithText("转写模型").assertIsDisplayed()
            compose.onNodeWithText("选择音频并测试").assertIsNotEnabled()
            capture("speech")
            compose.runOnIdle { dark.value = true }
            capture("speech-dark")
            compose.onNodeWithText("高级设置").performClick()
            compose.onNodeWithText("自定义模型 ID").performScrollTo().assertIsDisplayed()
            capture("speech-advanced")
            compose.onNodeWithText("阿里云百炼").performScrollTo().performClick()
            compose.onNodeWithText("自定义（OpenAI 兼容）").performClick()
            compose.onNodeWithText("API 地址 *").assertIsDisplayed()
            compose.onNodeWithText("选择音频并测试").assertIsNotEnabled()
            compose.onNodeWithText("保存").assertIsNotEnabled()
            capture("speech-compatible-dark")
            compose.runOnIdle { dark.value = false }
            capture("speech-compatible")
            compose.runOnIdle { dark.value = true }
            compose.onNodeWithText("文字模型").performClick()
            compose.onNodeWithText("高级设置").performClick()
            compose.onNodeWithText("API 地址").performScrollTo().performTextReplacement("http://wrong.example")
            compose.onNodeWithText("请填写有效的 HTTPS 服务地址。").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("测试连接").assertIsNotEnabled()
            capture("text-error-dark")
            compose.onNodeWithText("语音模型").performClick()
            compose.onNodeWithText("文字模型").performClick()
            compose.onNodeWithText("仅 AI 参考", substring = true).assertExists()
            compose.onNodeWithContentDescription("返回").performClick()
            compose.onNodeWithText(androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
                .getString(com.dailysatori.R.string.settings_discard_changes)).performClick()
            compose.runOnIdle {
                assertTrue(left)
                assertTrue(text.state.value.online)
                assertFalse(text.state.value.hasChanges)
                assertEquals(0, requests.get())
                assertEquals(1, repo.getAllSync().size)
            }
        } finally {
            text.viewModelScope.cancel()
            voice.viewModelScope.cancel()
            client.close()
            driver.close()
        }
    }

    @Test fun localTinyAsrProviderShowsModelStatusSizeAndPrivacyWithoutRawKeys() {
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
                override fun libraryVersion(): Int = 10
                override suspend fun modelState(language: String): TinyAsrModelState = TinyAsrModelState.NotDownloaded
                override suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)?) = Unit
                override suspend fun deleteModel(language: String) = Unit
                override suspend fun transcribeFile(
                    localPath: String, language: String, onProgress: ((Float) -> Unit)?,
                ): String = "fixture"
                override suspend fun transcribeBytes(
                    bytes: ByteArray, fileName: String, language: String, onProgress: ((Float) -> Unit)?,
                ): String = "fixture"
            },
        )
        val dark = mutableStateOf(false)
        try {
            compose.setContent {
                DailySatoriTheme(darkTheme = dark.value) {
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
            compose.onNodeWithText("无需 API Key，音频只在本机转写。").assertIsDisplayed()
            compose.onNodeWithText("中文（简体）").assertIsDisplayed()
            compose.onNodeWithText("下载模型").assertExists()
            compose.onNodeWithText("允许将本地转写文本发送给 AI 服务").assertExists()
            compose.onNodeWithText("下载约 38 MB（TinyASR，Apache-2.0）").assertExists()
            compose.onNodeWithText("speech_local_size", substring = true).assertDoesNotExist()
            compose.onNodeWithText("API 密钥").assertDoesNotExist()
            capture("speech-local")
            compose.runOnIdle { dark.value = true }
            capture("speech-local-dark")
        } finally {
            text.viewModelScope.cancel()
            voice.viewModelScope.cancel()
            client.close()
            driver.close()
        }
    }

    private fun capture(name: String) {
        if (System.getenv("DAILY_MODEL_PROOFS") != "1") return
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val file = File("build/test-screenshots/dual-models/$name.png")
        checkNotNull(file.parentFile).mkdirs()
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}

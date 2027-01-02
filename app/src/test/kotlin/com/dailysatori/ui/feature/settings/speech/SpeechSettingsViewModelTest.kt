package com.dailysatori.ui.feature.settings.speech

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.diary.SpeechConfig
import com.dailysatori.service.diary.SpeechSettingsService
import com.dailysatori.service.diary.SpeechTranscriptionApi
import com.dailysatori.service.diary.OpenAiCompatibleSpeechTranscriptionClient
import com.dailysatori.service.diary.SpeechTranscriptionException
import com.dailysatori.service.diary.TinyAsrCatalog
import com.dailysatori.service.diary.TinyAsrModelState
import com.dailysatori.service.diary.TinyAsrRuntime
import com.dailysatori.service.diary.TranscriptionErrorCode
import com.dailysatori.platform.FileManager
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.feature.diary.transcriptionErrorText
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import java.io.File
import com.dailysatori.service.security.SecretValueCipher
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class SpeechSettingsViewModelTest {
    @Test fun savedGeminiEndpointIsIdenticalInDiaryRuntime() = withModel(
        initial = SpeechConfig("gemini", "gemini-2.5-flash", "https://generativelanguage.googleapis.com:8443/custom", "fixture"),
    ) { _, settings ->
        val targets = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            targets += request.url.toString()
            respond("{}", HttpStatusCode.Unauthorized)
        }).use { client ->
            val runtime = OpenAiCompatibleSpeechTranscriptionClient(settings, SpeechTranscriptionApi(client), FileManager())
            val fixture = File.createTempFile("mock-asr", ".wav")
            try {
                fixture.writeBytes(byteArrayOf(1))
                assertFailsWith<SpeechTranscriptionException> { runtime.transcribe(fixture.absolutePath) }
            } finally {
                fixture.delete()
            }
        }
        assertEquals(listOf("https://generativelanguage.googleapis.com:8443/custom/v1beta/models/gemini-2.5-flash:generateContent"), targets)
    }

    @Test fun customProviderRequiresExplicitHttpsBeforeAudioReadTestOrSave() = withModel { model, service ->
        model.selectProvider("openai")
        model.setApiKey("fixture")
        model.selectProvider("compatible")
        assertEquals("", model.state.value.config.apiAddress)
        assertEquals("", model.state.value.config.apiKey)
        for (address in listOf("", "http://proxy.example/v1", "https:///v1")) {
            model.setAddress(address)
            model.setApiKey("fixture")
            assertFalse(model.state.value.canTest)
            assertFalse(model.state.value.canSave)
            model.testConfiguration { error("Invalid address must not open audio") }
            model.save()
            assertFalse(model.state.value.testing || model.state.value.saving)
            assertNull(service.load())
        }
        model.setAddress("https://proxy.example:8443/asr/v1")
        assertFalse(model.state.value.canTest)
        model.setApiKey("fixture")
        assertTrue(model.state.value.canTest && model.state.value.canSave)
    }

    @Test fun savedCompatibleProxyAndGeminiDraftUseOnlyConfirmedAddresses() {
        val sent = mutableListOf<String>()
        val saved = SpeechConfig("compatible", "proxy-asr", "https://proxy.example:9443/asr/v1", "fixture")
        withModel(initial = saved, engine = MockEngine {
            sent += it.url.toString()
            respond("{}", HttpStatusCode.Unauthorized)
        }) { model, service ->
            assertEquals(saved, model.state.value.config)
            model.testConfiguration { byteArrayOf(1) to "fixture.wav" }
            withTimeout(5_000) { model.state.first { !it.testing && it.isError } }
            model.selectProvider("gemini")
            model.setAddress("https://generativelanguage.googleapis.com:8443/custom")
            model.setApiKey("other")
            model.testConfiguration { byteArrayOf(2) to "fixture.wav" }
            withTimeout(5_000) { model.state.first { !it.testing && it.isError } }
            assertEquals(saved, service.load())
            assertEquals(listOf("https://proxy.example:9443/asr/v1/audio/transcriptions",
                "https://generativelanguage.googleapis.com:8443/custom/v1beta/models/gemini-2.5-flash:generateContent"), sent)
        }
    }

    @Test fun testUsesUnsavedKeyAndModelWithoutSavingOrCreatingDiary() = withModel(
        engine = MockEngine { request ->
            assertEquals("Bearer draft-key", request.headers[HttpHeaders.Authorization])
            respond("{\"text\":\"语音测试成功\"}", HttpStatusCode.OK)
        },
    ) { model, service ->
        model.selectProvider("minimax")
        model.setApiKey("draft-key")
        model.testConfiguration { byteArrayOf(1, 2) to "test.wav" }
        val result = withTimeout(5_000) { model.state.first { !it.testing && it.message != null } }
        assertFalse(result.isError)
        assertTrue(result.message.orEmpty().contains("语音测试成功"))
        assertNull(service.load())
        assertTrue(result.hasChanges)
        model.setApiKey("updated-key")
        assertNull(model.state.value.message)
    }

    @Test fun deniedKeyHasActionableErrorWithoutServerEchoedCredentials() = withModel(
        engine = MockEngine { respond("invalid draft-key", HttpStatusCode.Unauthorized) },
    ) { model, service ->
        model.setApiKey("draft-key")
        model.testConfiguration { byteArrayOf(1) to "test.wav" }
        val result = withTimeout(5_000) { model.state.first { !it.testing && it.message != null } }
        assertTrue(result.isError)
        assertTrue(result.message.orEmpty().contains("API Key"))
        assertFalse(result.message.orEmpty().contains("draft-key"))
        assertTrue(result.canTest)
        assertNull(service.load())
    }

    @Test fun inFlightTestPreventsDuplicateCallsEditingAndSaving() = withModel(
        engine = MockEngine { awaitCancellation() },
    ) { model, service ->
        model.setApiKey("draft-key")
        val loaded = CompletableDeferred<Unit>()
        model.testConfiguration { loaded.complete(Unit); byteArrayOf(1) to "test.wav" }
        loaded.await()
        assertTrue(model.state.value.testing)
        assertFalse(model.state.value.canSave)
        model.setApiKey("other-key")
        model.selectProvider("minimax")
        model.save()
        model.testConfiguration { error("Duplicate test must not load audio") }
        assertEquals("draft-key", model.state.value.config.apiKey)
        assertNull(service.load())
        model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
        assertFalse(model.state.value.testing)
    }

    @Test fun emptyOrOversizedAudioDoesNotSendRequest() = withModel { model, _ ->
        model.setApiKey("draft-key")
        for (bytes in listOf(byteArrayOf(), ByteArray(SPEECH_TEST_MAX_BYTES + 1))) {
            model.testConfiguration { bytes to "test.wav" }
            val result = withTimeout(5_000) { model.state.first { !it.testing && it.message != null } }
            assertTrue(result.isError)
            assertTrue(result.message.orEmpty().contains("1 MB"))
        }
    }

    @Test fun invalidConfigurationNeverReadsOrUploadsAudio() = withModel { model, _ ->
        assertFalse(model.state.value.canTest)
        model.testConfiguration { error("Missing Key must not start a test") }
        assertFalse(model.state.value.testing)
        assertNull(model.state.value.message)
    }

    @Test fun modelAndServiceFailuresAreDistinguishable() {
        for ((status, expected) in listOf(HttpStatusCode.NotFound to "模型", HttpStatusCode.ServiceUnavailable to "暂不可用")) {
            withModel(engine = MockEngine { respond("echoed-key", status) }) { model, _ ->
                model.setApiKey("echoed-key")
                model.testConfiguration { byteArrayOf(1) to "test.wav" }
                val result = withTimeout(5_000) { model.state.first { !it.testing && it.message != null } }
                assertTrue(result.isError)
                assertTrue(result.message.orEmpty().contains(expected))
                assertFalse(result.message.orEmpty().contains("echoed-key"))
            }
        }
    }


    @Test fun discardingChangesRestoresSavedValuesAndClearsProviderDrafts() = withModel(
        SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "saved-key"),
    ) { model, service ->
        model.setApiKey("unsaved-key")
        model.selectProvider("dashscope")
        model.setApiKey("other-key")
        model.discardChanges()
        assertEquals("saved-key", model.state.value.config.apiKey)
        assertFalse(model.state.value.hasChanges)
        model.selectProvider("dashscope")
        assertEquals("", model.state.value.config.apiKey)
        assertEquals("saved-key", service.load()?.apiKey)
    }

    @Test fun customAddressAndModelAreExplicitAndChangingPathClearsKey() = withModel { model, _ ->
        model.setApiKey("draft")
        model.selectProvider("compatible")
        assertEquals("", model.state.value.config.apiKey)
        model.setAddress("https://custom.example/v1")
        model.setCustomModel("custom-asr")
        model.setApiKey("new")
        assertTrue(model.state.value.canTest)
        model.setAddress("https://custom.example/v2")
        assertFalse(model.state.value.canTest)
        assertEquals("", model.state.value.config.apiKey)
    }

    @Test fun modelSelectionOnlyAcceptsProviderModels() = withModel { model, _ ->
        model.setCustomModel("not-a-documented-model")
        model.setApiKey("draft")
        assertFalse(model.state.value.canTest)
        model.setCustomModel("")
        assertTrue(model.state.value.canTest)
        model.selectProvider("gemini")
        val original = model.state.value.config.model
        model.setModel("arbitrary-chat-model")
        assertEquals(original, model.state.value.config.model)
    }

    @Test fun oldProxyCredentialsAreNotMovedToTheOfficialEndpoint() = withModel(
        SpeechConfig("minimax", "asr-1.0", "https://proxy.example.com/v1", "proxy-key"),
    ) { model, service ->
        assertEquals("https://proxy.example.com/v1", model.state.value.config.apiAddress)
        model.setAddress("https://api.minimax.cn/v1")
        assertEquals("", model.state.value.config.apiKey)
        assertEquals("https://proxy.example.com/v1", service.load()?.apiAddress)
        assertFalse(model.state.value.canSave)
    }

    @Test fun switchingProvidersAlwaysClearsKeysAndDoesNotSaveWithoutAnExplicitSave() = withModel { model, service ->
        model.setApiKey("aliyun-key")
        model.selectProvider("minimax")
        assertEquals("", model.state.value.config.apiKey)
        assertEquals("asr-1.0", model.state.value.config.model)
        model.setApiKey("minimax-key")
        model.selectProvider("dashscope")
        assertEquals("", model.state.value.config.apiKey)
        model.selectProvider("minimax")
        assertEquals("", model.state.value.config.apiKey)
        assertNull(service.load())
        assertFalse(model.state.value.canSave)
    }

    @Test fun savePersistsSelectedProviderAndCanBeReloaded() = withModel { model, service ->
        model.selectProvider("siliconflow")
        model.setModel("TeleAI/TeleSpeechASR")
        model.setApiKey("silicon-key")
        val savedCallback = CompletableDeferred<Unit>()
        model.save {
            assertFalse(model.state.value.hasChanges)
            savedCallback.complete(Unit)
        }
        withTimeout(5_000) { savedCallback.await() }
        val saved = withTimeout(5_000) { model.state.first { !it.saving && it.message != null } }
        assertFalse(saved.isError)
        assertEquals("siliconflow", service.load()?.provider)
        assertEquals("TeleAI/TeleSpeechASR", service.load()?.model)
        assertEquals("silicon-key", service.load()?.apiKey)
        assertFalse(saved.hasChanges)
        assertFalse(saved.canSave)
    }

    @Test fun invalidKeyCannotBeSavedAndEditingClearsValidationMessage() = withModel { model, service ->
        assertFalse(model.state.value.canSave)
        model.save()
        assertTrue(model.state.value.isError)
        assertNull(service.load())
        model.setApiKey("valid-key")
        assertNull(model.state.value.message)
        assertTrue(model.state.value.canSave)
    }

    @Test fun openingPageLoadsSavedModelAndCredentials() = withModel(
        SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "saved-key"),
    ) { model, _ ->
        assertEquals("minimax", model.state.value.config.provider)
        assertEquals("saved-key", model.state.value.config.apiKey)
    }

    @Test fun localProviderDefaultsToMandarinWithoutKeyAndPersistsLanguageSwitch() = withModel { model, service ->
        model.selectProvider(TinyAsrCatalog.PROVIDER_ID)
        assertTrue(model.state.value.config.provider == TinyAsrCatalog.PROVIDER_ID)
        assertEquals("zh-Hans", model.state.value.config.model)
        assertEquals("", model.state.value.config.apiAddress)
        assertEquals("", model.state.value.config.apiKey)
        assertTrue(model.state.value.canTest)
        assertTrue(model.state.value.canSave)
        model.setModel("en")
        assertEquals("en", model.state.value.config.model)
        val saved = CompletableDeferred<Unit>()
        model.save { saved.complete(Unit) }
        withTimeout(5_000) { saved.await() }
        val result = withTimeout(5_000) { model.state.first { !it.saving && it.message != null } }
        assertFalse(result.isError)
        assertEquals(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "en", "", ""), service.load())
    }

    @Test fun localTestUsesRuntimeProgressAndNeverCallsHttp() {
        val runtime = FakeTinyAsrRuntime()
        withModel(runtime = runtime, engine = MockEngine { error("Local test must not send HTTP") }) { model, service ->
            model.selectProvider(TinyAsrCatalog.PROVIDER_ID)
            model.testConfiguration { byteArrayOf(1, 2, 3) to "sample.m4a" }
            val result = withTimeout(5_000) { model.state.first { !it.testing && it.message != null } }
            assertFalse(result.isError)
            assertTrue(result.message.orEmpty().contains("本地转写结果"))
            assertEquals(listOf("zh-Hans"), runtime.ensureCalls)
            assertEquals(listOf("sample.m4a" to "zh-Hans"), runtime.byteCalls)
            assertTrue(result.localModelState is TinyAsrModelState.Ready)
            assertNull(service.load())
        }
    }

    @Test fun localDownloadFailureIsSafeAndRetryable() {
        val runtime = FakeTinyAsrRuntime()
        withModel(runtime = runtime) { model, _ ->
            model.selectProvider(TinyAsrCatalog.PROVIDER_ID)
            runtime.ensureFailure = SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, retryable = true, message = "raw /secret/path",
            )
            model.downloadLocalModel()
            val failed = withTimeout(5_000) {
                model.state.first { !it.localDownloading && it.localModelState is TinyAsrModelState.Failed }
            }
            val state = failed.localModelState as TinyAsrModelState.Failed
            assertEquals(TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, state.errorCode)
            assertFalse(failed.message.orEmpty().contains("secret"))
            assertTrue(failed.editable)
            runtime.ensureFailure = null
            model.downloadLocalModel()
            val ready = withTimeout(5_000) {
                model.state.first { !it.localDownloading && it.localModelState is TinyAsrModelState.Ready }
            }
            assertTrue(ready.localModelState is TinyAsrModelState.Ready)
            assertEquals(2, runtime.ensureCalls.size)
        }
    }

    @Test fun localNoSpeechUsesAccurateMessageAndCloudRejectionStaysUnchanged() {
        val runtime = FakeTinyAsrRuntime()
        withModel(runtime = runtime) { model, _ ->
            model.selectProvider(TinyAsrCatalog.PROVIDER_ID)
            runtime.transcribeFailure = SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_NO_SPEECH, retryable = false, message = "No speech recognized",
            )
            model.testConfiguration { byteArrayOf(1) to "silence.wav" }
            val result = withTimeout(5_000) { model.state.first { !it.testing && it.message != null } }
            assertTrue(result.isError)
            assertTrue(result.message.orEmpty().contains("未识别到清晰语音"))
            assertFalse(result.message.orEmpty().contains("服务拒绝"))
            assertEquals(
                "未识别到清晰语音，请靠近麦克风说话后重新录音",
                transcriptionErrorText(TranscriptionErrorCode.LOCAL_NO_SPEECH),
            )
            assertEquals("转写请求被服务拒绝", transcriptionErrorText(TranscriptionErrorCode.REQUEST_REJECTED))
        }
    }

    @Test fun localTestFailureHidesRawErrorAndPrivacySwitchPersists() {
        val runtime = FakeTinyAsrRuntime()
        withModel(runtime = runtime) { model, service ->
            model.selectProvider(TinyAsrCatalog.PROVIDER_ID)
            runtime.transcribeFailure = SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_ENGINE_FAILED, retryable = false, message = "raw engine error",
            )
            model.testConfiguration { byteArrayOf(1) to "sample.wav" }
            val failed = withTimeout(5_000) { model.state.first { !it.testing && it.message != null } }
            assertTrue(failed.isError)
            assertFalse(failed.message.orEmpty().contains("raw engine error"))
            assertFalse(failed.localAiSharing)
            assertFalse(service.isLocalAiSharingEnabled())
            model.setLocalAiSharing(true)
            val enabled = withTimeout(5_000) { model.state.first { it.localAiSharing && !it.localAiSharingBusy } }
            assertTrue(enabled.localAiSharing)
            assertTrue(service.isLocalAiSharingEnabled())
            model.setLocalAiSharing(false)
            withTimeout(5_000) { model.state.first { !it.localAiSharing && !it.localAiSharingBusy } }
            assertFalse(service.isLocalAiSharingEnabled())
        }
    }

    @Test fun switchingBackToCloudKeepsCloudDraftAndSavedConfig() = withModel(
        initial = SpeechConfig("minimax", "asr-1.0", "https://proxy.example/v1", "saved-key"),
    ) { model, service ->
        model.selectProvider(TinyAsrCatalog.PROVIDER_ID)
        assertEquals("zh-Hans", model.state.value.config.model)
        model.selectProvider("minimax")
        val state = model.state.value
        assertEquals("minimax", state.config.provider)
        assertEquals("asr-1.0", state.config.model)
        assertEquals("https://proxy.example/v1", state.config.apiAddress)
        assertEquals("", state.config.apiKey)
        val saved = service.load()!!
        assertEquals("minimax", saved.provider)
        assertEquals("asr-1.0", saved.model)
        assertEquals("https://proxy.example/v1", saved.apiAddress)
        assertEquals("saved-key", saved.apiKey)
    }

    @Test fun unsupportedRuntimeBlocksLocalActionsButKeepsCloudAvailable() {
        val runtime = FakeTinyAsrRuntime().apply { version = 0 }
        withModel(
            initial = SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""),
            runtime = runtime,
        ) { model, service ->
            assertFalse(model.state.value.localSupported)
            assertFalse(model.state.value.canTest)
            assertFalse(model.state.value.canSave)
            model.downloadLocalModel()
            assertTrue(runtime.ensureCalls.isEmpty())
            model.testConfiguration { error("Unsupported local engine must not read audio") }
            assertTrue(model.state.value.isError)
            assertTrue(model.state.value.message.orEmpty().contains("不支持"))
            model.save()
            assertTrue(model.state.value.isError)
            assertTrue(runtime.ensureCalls.isEmpty() && runtime.byteCalls.isEmpty())

            model.selectProvider("minimax")
            model.setApiKey("cloud-key")
            assertTrue(model.state.value.canTest && model.state.value.canSave)
            val saved = CompletableDeferred<Unit>()
            model.save { saved.complete(Unit) }
            withTimeout(5_000) { saved.await() }
            val stored = service.load()
            assertEquals("minimax", stored?.provider)
            assertEquals("cloud-key", stored?.apiKey)
        }
    }

    @Test fun savingLocalKeepsCloudConfigAndRestartRestoresOnlySameCloudService() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val client = HttpClient(MockEngine { error("Unexpected speech request") })
        val created = mutableListOf<SpeechSettingsViewModel>()
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val service = SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db)))
            val cloud = SpeechConfig("minimax", "asr-1.0", "https://proxy.example/v1", "saved-key")
            service.save(cloud)
            val i18n = I18nService(SettingRepository(db)).apply {
                loadTranslation("zh", File("../shared/src/commonMain/resources/i18n/zh.yaml").readText())
                init("zh")
            }
            val runtime = FakeTinyAsrRuntime()
            fun open(): SpeechSettingsViewModel =
                SpeechSettingsViewModel(service, SpeechTranscriptionApi(client), i18n, runtime).also { created += it }
            val first = open()
            withTimeout(5_000) { first.state.first { it.loaded } }
            first.selectProvider(TinyAsrCatalog.PROVIDER_ID)
            first.setModel("en")
            val saved = CompletableDeferred<Unit>()
            first.save { saved.complete(Unit) }
            withTimeout(5_000) { saved.await() }
            assertEquals(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "en", "", ""), service.load())
            assertEquals(cloud, service.loadCloudConfig())

            val second = open()
            val loaded = withTimeout(5_000) { second.state.first { it.loaded } }
            assertEquals("en", loaded.config.model)
            second.selectProvider("minimax")
            assertEquals(cloud, second.state.value.config)
            second.selectProvider("openai")
            assertEquals("", second.state.value.config.apiKey)
            second.selectProvider("minimax")
            assertEquals(cloud.copy(apiKey = ""), second.state.value.config)
            second.setAddress("https://other.example/v1")
            assertEquals("", second.state.value.config.apiKey)
        } finally {
            created.forEach { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
            client.close()
            driver.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun bailianRefreshMergesModelsAndPreservesBuiltinsSelectedAndSavedConfig() = withModel(
        initial = SpeechConfig("dashscope", "qwen-audio-5.0-asr",
            "https://ws123.cn-beijing.maas.aliyuncs.com/api/v1", "saved-key"),
        engine = MockEngine { request ->
            assertEquals("https://ws123.cn-beijing.maas.aliyuncs.com/api/v1/models",
                request.url.toString().substringBefore('?'))
            assertEquals("ASR", request.url.parameters["capabilities"])
            assertEquals("1", request.url.parameters["page_no"])
            assertEquals("20", request.url.parameters["page_size"])
            assertEquals("Bearer saved-key", request.headers[HttpHeaders.Authorization])
            respond("{\"output\":{\"total\":4,\"models\":[{\"model\":\"qwen-audio-4-asr\"}," +
                "{\"model\":\"qwen-audio-3.2-asr\"},{\"model\":\"qwen-audio-3.2-asr\"}," +
                "{\"model\":\"qwen-audio-4-asr-realtime\"}]}}", HttpStatusCode.OK)
        },
    ) { model, service ->
        assertEquals("qwen-audio-5.0-asr", model.state.value.config.model)
        val saved = service.load()
        model.refreshModels()
        val result = withTimeout(5_000) {
            model.state.first { !it.refreshingModels && it.refreshMessage != null }
        }
        assertFalse(result.refreshError)
        assertTrue(result.refreshMessage.orEmpty().contains("已更新"))
        assertEquals(listOf("qwen-audio-5.0-asr", "qwen-audio-4-asr", "qwen-audio-3.2-asr",
            "qwen-audio-3.1-asr-flash", "qwen-audio-3.0-asr-flash", "qwen3-asr-flash"), result.modelOptions)
        assertEquals(saved, service.load())
        assertFalse(result.hasChanges)
        assertFalse(result.refreshMessage.orEmpty().contains("saved-key"))
    }

    @Test fun bailianRefreshEmptyAndFailureKeepExistingModels() {
        var calls = 0
        withModel(
            initial = SpeechConfig("dashscope", "qwen-audio-4-asr", "https://dashscope.aliyuncs.com", "saved-key"),
            engine = MockEngine {
                calls++
                when (calls) {
                    1 -> respond("{\"output\":{\"total\":1,\"models\":[{\"model\":\"qwen-audio-4.2-asr\"}]}}",
                        HttpStatusCode.OK)
                    2 -> respond("{\"output\":{\"total\":0,\"models\":[]}}", HttpStatusCode.OK)
                    else -> respond("echo saved-key", HttpStatusCode.Unauthorized)
                }
            },
        ) { model, _ ->
            model.refreshModels()
            var result = withTimeout(5_000) {
                model.state.first { !it.refreshingModels && it.refreshMessage != null }
            }
            assertFalse(result.refreshError)
            assertTrue("qwen-audio-4.2-asr" in result.modelOptions)
            model.refreshModels()
            result = withTimeout(5_000) {
                model.state.first { !it.refreshingModels && it.refreshError && it.refreshMessage?.contains("未返回") == true }
            }
            assertTrue("qwen-audio-4.2-asr" in result.modelOptions)
            assertTrue("qwen-audio-4-asr" in result.modelOptions)
            model.refreshModels()
            result = withTimeout(5_000) {
                model.state.first { !it.refreshingModels && it.refreshError && it.refreshMessage?.contains("鉴权") == true }
            }
            assertTrue("qwen-audio-4.2-asr" in result.modelOptions)
            assertFalse(result.refreshMessage.orEmpty().contains("saved-key"))
        }
    }

    @Test fun bailianRefreshIncompletePaginationPreservesExistingModels() {
        var calls = 0
        withModel(
            initial = SpeechConfig("dashscope", "qwen-audio-4-asr", "https://dashscope.aliyuncs.com", "saved-key"),
            engine = MockEngine {
                calls++
                when (calls) {
                    1 -> respond("{\"output\":{\"total\":1,\"models\":[{\"model\":\"qwen-audio-4.2-asr\"}]}}",
                        HttpStatusCode.OK)
                    2 -> respond("{\"output\":{\"total\":21,\"models\":[" +
                        (0 until 19).joinToString(",") { "{\"model\":\"other-$it\"}" } +
                        ",{\"model\":\"qwen-audio-9.9-asr\"}]}}", HttpStatusCode.OK)
                    else -> respond("{\"output\":{\"total\":21,\"models\":[]}}", HttpStatusCode.OK)
                }
            },
        ) { model, _ ->
            model.refreshModels()
            var result = withTimeout(5_000) {
                model.state.first { !it.refreshingModels && it.refreshMessage != null }
            }
            assertFalse(result.refreshError)
            assertTrue("qwen-audio-4.2-asr" in result.modelOptions)
            model.refreshModels()
            result = withTimeout(5_000) {
                model.state.first { !it.refreshingModels && it.refreshError && it.refreshMessage?.contains("刷新失败") == true }
            }
            assertFalse(result.refreshMessage.orEmpty().contains("已更新"))
            assertTrue("qwen-audio-4.2-asr" in result.modelOptions)
            assertFalse("qwen-audio-9.9-asr" in result.modelOptions)
        }
    }

    @Test fun switchingProviderCancelsInFlightRefreshWithoutLeakingModels() {
        val started = CompletableDeferred<Unit>()
        var requests = 0
        withModel(
            initial = SpeechConfig("dashscope", "qwen-audio-4-asr", "https://dashscope.aliyuncs.com", "key"),
            engine = MockEngine {
                requests++
                started.complete(Unit)
                awaitCancellation()
            },
        ) { model, _ ->
            model.refreshModels()
            withTimeout(5_000) { started.await() }
            assertTrue(model.state.value.refreshingModels)
            model.refreshModels()
            model.selectProvider("minimax")
            val result = model.state.value
            assertEquals(1, requests)
            assertFalse(result.refreshingModels)
            assertEquals("minimax", result.config.provider)
            assertTrue(result.modelOptions.none { it.contains("qwen-audio") })
            assertNull(result.refreshMessage)
            assertFalse(result.refreshError)
        }
    }

    @Test fun refreshIsOnlyAvailableForBailianWithValidAddressAndKey() = withModel(
        engine = MockEngine { error("No model refresh request expected") },
    ) { model, _ ->
        model.refreshModels()
        assertTrue(model.state.value.refreshError)
        assertTrue(model.state.value.refreshMessage.orEmpty().contains("API Key"))
        assertFalse(model.state.value.refreshingModels)
        model.selectProvider("minimax")
        model.setApiKey("key")
        model.refreshModels()
        assertNull(model.state.value.refreshMessage)
        assertFalse(model.state.value.refreshError)
        assertFalse(model.state.value.refreshingModels)
    }

    private fun withModel(
        initial: SpeechConfig? = null,
        engine: MockEngine = MockEngine { error("Unexpected speech request") },
        runtime: FakeTinyAsrRuntime = FakeTinyAsrRuntime(),
        test: suspend (SpeechSettingsViewModel, SpeechSettingsService) -> Unit,
    ) = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var model: SpeechSettingsViewModel? = null
        val client = HttpClient(engine)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val service = SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db)))
            initial?.let(service::save)
            val i18n = I18nService(SettingRepository(db)).apply {
                loadTranslation("zh", File("../shared/src/commonMain/resources/i18n/zh.yaml").readText())
                init("zh")
            }
            val viewModel = SpeechSettingsViewModel(service, SpeechTranscriptionApi(client), i18n, runtime).also { model = it }
            withTimeout(5_000) { viewModel.state.first { it.loaded } }
            test(viewModel, service)
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            driver.close()
            client.close()
            Dispatchers.resetMain()
        }
    }

    private class FakeTinyAsrRuntime : TinyAsrRuntime {
        val states = mutableMapOf<String, TinyAsrModelState>()
        val ensureCalls = mutableListOf<String>()
        val transcribeCalls = mutableListOf<String>()
        val byteCalls = mutableListOf<Pair<String, String>>()
        var ensureFailure: SpeechTranscriptionException? = null
        var transcribeFailure: SpeechTranscriptionException? = null
        var result = "本地转写结果"
        var version = 10
        override fun libraryVersion(): Int = version
        override suspend fun modelState(language: String): TinyAsrModelState =
            states[language] ?: TinyAsrModelState.NotDownloaded
        override suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)?) {
            ensureCalls += language
            onProgress?.invoke(0.25f)
            onProgress?.invoke(0.5f)
            ensureFailure?.let { throw it }
            states[language] = TinyAsrModelState.Ready
            onProgress?.invoke(1f)
        }
        override suspend fun deleteModel(language: String) { states.remove(language) }
        override suspend fun transcribeFile(localPath: String, language: String, onProgress: ((Float) -> Unit)?): String {
            transcribeCalls += localPath
            transcribeFailure?.let { throw it }
            return result
        }
        override suspend fun transcribeBytes(
            bytes: ByteArray, fileName: String, language: String, onProgress: ((Float) -> Unit)?,
        ): String {
            byteCalls += fileName to language
            transcribeFailure?.let { throw it }
            return result
        }
    }

    private object TestCipher : SecretValueCipher {
        override fun encrypt(value: String) = "encrypted:$value"
        override fun decrypt(value: String) = value.removePrefix("encrypted:")
        override fun isEncrypted(value: String) = value.startsWith("encrypted:")
    }
}

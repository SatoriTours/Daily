package com.dailysatori.service.diary

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.platform.FileManager
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TinyAsrPolicyTest {
    private class Fixture : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val db: DailySatoriDatabase = DailySatoriDatabase(driver).also { db ->
            DailySatoriDatabase.Schema.create(driver)
            db
        }
        val settingsService = SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db)))

        override fun close() = driver.close()
    }

    private class FakeRuntime(
        var state: TinyAsrModelState = TinyAsrModelState.NotDownloaded,
        var failure: SpeechTranscriptionException? = null,
        val results: MutableMap<String, String> = mutableMapOf(),
    ) : TinyAsrRuntime {
        val ensured = mutableListOf<String>()
        val transcribed = mutableListOf<String>()
        override fun libraryVersion(): Int = TinyAsrCatalog.LIBRARY_VERSION
        override suspend fun modelState(language: String): TinyAsrModelState = state
        override suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)?) {
            ensured += language
            failure?.let { throw it }
            onProgress?.invoke(1f)
            state = TinyAsrModelState.Ready
        }
        override suspend fun deleteModel(language: String) { state = TinyAsrModelState.NotDownloaded }
        override suspend fun transcribeFile(localPath: String, language: String, onProgress: ((Float) -> Unit)?): String {
            transcribed += localPath
            failure?.let { throw it }
            return results[language] ?: "本地转写"
        }
        override suspend fun transcribeBytes(bytes: ByteArray, fileName: String, language: String, onProgress: ((Float) -> Unit)?): String {
            transcribed += fileName
            failure?.let { throw it }
            return results[language] ?: "测试转写"
        }
    }

    @Test fun catalogPinsTwoUsableLanguagesAndHelperModels() {
        assertEquals("zh-Hans", TinyAsrCatalog.DEFAULT_MODEL)
        assertEquals(listOf("zh-Hans", "en"), TinyAsrCatalog.modelIds)
        assertTrue(TinyAsrCatalog.filesFor("zh-Hans").any { it.unpackedName == "zh.tzf" })
        assertTrue(TinyAsrCatalog.filesFor("en").any { it.unpackedName == "en-ru-uk.tzf" })
        for (file in TinyAsrCatalog.filesFor("zh-Hans")) {
            assertTrue(file.url.startsWith(TinyAsrCatalog.BASE_URL))
            assertEquals(64, file.compressedSha256.length)
            assertEquals(64, file.unpackedSha256.length)
            assertEquals(TinyAsrCatalog.LIBRARY_VERSION, file.version)
        }
    }

    @Test fun localClientUsesOnlyRuntimeAndPropagatesRetryableFailures() = runBlocking {
        Fixture().use { fixture ->
            fixture.settingsService.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "en", "", ""))
            val runtime = FakeRuntime(results = mutableMapOf("en" to "hello"))
            val client = TinyAsrSpeechTranscriptionClient(fixture.settingsService, runtime, FileManager())
            val audio = java.io.File.createTempFile("tinyasr-test", ".m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            try {
                assertEquals(SpeechTranscriptionAvailability.Available, client.availability())
                val outcome = client.transcribeWithPolicy(audio.absolutePath)
                assertEquals("hello", outcome.text)
                assertEquals(SpeechTranscriptOrigin.LOCAL, outcome.origin)
                assertFalse(outcome.allowsAutomaticAiEnrichment)
                assertEquals(listOf(audio.absolutePath), runtime.transcribed)

                runtime.failure = SpeechTranscriptionException(
                    TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED, retryable = true, message = "offline",
                )
                val failure = assertFailsWith<SpeechTranscriptionException> { client.transcribe(audio.absolutePath) }
                assertEquals(TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED, failure.code)
                assertTrue(failure.retryable)
            } finally {
                audio.delete()
            }
        }
    }

    @Test fun policyBindsToActualLocalRunEvenIfSettingsSwitchToCloudMidInference() = runBlocking {
        Fixture().use { fixture ->
            fixture.settingsService.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
            val localStarted = CompletableDeferred<Unit>()
            val releaseLocal = CompletableDeferred<Unit>()
            var remoteCalls = 0
            var localCalls = 0
            val local = SpeechTranscriptionClient { _ ->
                localCalls++
                localStarted.complete(Unit)
                releaseLocal.await()
                "本地文字"
            }
            val remote = SpeechTranscriptionClient { _ ->
                remoteCalls++
                "云端文字"
            }
            val configured = ConfiguredSpeechTranscriptionClient(fixture.settingsService, remote, local)
            val work = async { configured.transcribeWithPolicy("/audio/local.m4a") }
            localStarted.await()
            // Switch the saved provider to cloud while local inference is still running.
            fixture.settingsService.save(
                SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "cloud-key"),
            )
            releaseLocal.complete(Unit)
            val outcome = work.await()
            assertEquals("本地文字", outcome.text)
            assertEquals(SpeechTranscriptOrigin.LOCAL, outcome.origin)
            assertFalse(outcome.allowsAutomaticAiEnrichment)
            assertEquals(1, localCalls)
            assertEquals(0, remoteCalls)
            // A completed local transcript later retried after switching to cloud remains protected.
            assertFalse(configured.allowsAutomaticAiEnrichment(SpeechTranscriptOrigin.LOCAL))
            assertTrue(configured.allowsAutomaticAiEnrichment(SpeechTranscriptOrigin.CLOUD))
            // Cloud configuration itself stayed intact when switching provider mid-flight.
            assertEquals("https://api.minimax.cn/v1", fixture.settingsService.load()?.apiAddress)
            assertEquals("cloud-key", fixture.settingsService.load()?.apiKey)
        }
    }

    @Test fun localSharingConsentIsRequiredOnlyForLocalTranscripts() = runBlocking {
        Fixture().use { fixture ->
            fixture.settingsService.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
            val local = SpeechTranscriptionClient { "local" }
            val remote = SpeechTranscriptionClient { "remote" }
            val configured = ConfiguredSpeechTranscriptionClient(fixture.settingsService, remote, local)
            assertFalse(configured.transcribeWithPolicy("/a.m4a").allowsAutomaticAiEnrichment)
            fixture.settingsService.setLocalAiSharingEnabled(true)
            assertTrue(configured.transcribeWithPolicy("/a.m4a").allowsAutomaticAiEnrichment)
            assertTrue(configured.allowsAutomaticAiEnrichment(SpeechTranscriptOrigin.LOCAL))
            fixture.settingsService.save(
                SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "cloud-key"),
            )
            val cloud = configured.transcribeWithPolicy("/a.m4a")
            assertEquals("remote", cloud.text)
            assertEquals(SpeechTranscriptOrigin.CLOUD, cloud.origin)
            assertTrue(cloud.allowsAutomaticAiEnrichment)
            assertTrue(configured.allowsAutomaticAiEnrichment(SpeechTranscriptOrigin.CLOUD))
        }
    }

    @Test fun cloudApiAndCloudClientRefuseLocalConfigurationDirectly() = runBlocking {
        Fixture().use { fixture ->
            fixture.settingsService.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
            var requests = 0
            val http = HttpClient(MockEngine { requests++; error("cloud request must not happen") })
            try {
                val api = SpeechTranscriptionApi(http)
                val apiFailure = assertFailsWith<SpeechTranscriptionException> {
                    api.transcribe(fixture.settingsService.load()!!, byteArrayOf(1), "a.wav")
                }
                assertEquals(TranscriptionErrorCode.CONFIG_INVALID, apiFailure.code)
                assertEquals(0, requests)

                val cloudClient = OpenAiCompatibleSpeechTranscriptionClient(
                    fixture.settingsService, api, FileManager(),
                )
                assertEquals(
                    SpeechTranscriptionAvailability.Unavailable(TranscriptionErrorCode.CONFIG_INVALID),
                    cloudClient.availability(),
                )
                val clientFailure = assertFailsWith<SpeechTranscriptionException> { cloudClient.transcribe("/tmp/a.m4a") }
                assertEquals(TranscriptionErrorCode.CONFIG_INVALID, clientFailure.code)
                assertEquals(0, requests)
            } finally {
                http.close()
            }
        }
    }

    @Test fun localFailureNeverFallsBackToCloudUpload() = runBlocking {
        Fixture().use { fixture ->
            fixture.settingsService.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
            fixture.settingsService.setLocalAiSharingEnabled(true)
            var remoteCalls = 0
            val local = SpeechTranscriptionClient { throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_ENGINE_FAILED, retryable = true, message = "boom",
            ) }
            val remote = SpeechTranscriptionClient { _ -> remoteCalls++; "should not happen" }
            val configured = ConfiguredSpeechTranscriptionClient(fixture.settingsService, remote, local)
            val error = assertFailsWith<SpeechTranscriptionException> { configured.transcribe("/a.m4a") }
            assertEquals(TranscriptionErrorCode.LOCAL_ENGINE_FAILED, error.code)
            assertEquals(0, remoteCalls)
        }
    }
}

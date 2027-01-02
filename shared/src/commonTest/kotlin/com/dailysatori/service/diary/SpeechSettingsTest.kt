package com.dailysatori.service.diary

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.security.SecretFieldProcessor
import com.dailysatori.service.security.SecretValueCipher
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.*

class SpeechSettingsTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private val db = DailySatoriDatabase(driver).also { DailySatoriDatabase.Schema.create(driver) }
    private val settings = SettingRepository(db)
    private val aiConfigs = AIConfigRepository(db)
    private val service = SpeechSettingsService(settings, AiConfigService(aiConfigs))

    @AfterTest fun close() = driver.close()

    @Test fun compatibleNeedsAnExplicitTargetButSavedOfficialAndProxyTargetsRemainValid() {
        val provider = speechProviders.single { it.id == "compatible" }
        val fresh = provider.newConfig().copy(apiKey = "fixture")
        assertFailsWith<IllegalArgumentException> { service.save(fresh) }
        assertNull(service.load())
        for (address in listOf("https://api.openai.com/v1", "https://proxy.example:8443/asr/v1")) {
            val confirmed = fresh.copy(apiAddress = address)
            service.save(confirmed)
            val reopened = SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db)))
            assertEquals(confirmed, reopened.load())
        }
    }

    @Test fun independentSpeechConfigIsAtomicInsideProtectedDatabaseWithoutChangingChatDefault() {
        aiConfigs.insert("deepseek", "https://api.deepseek.com", "chat-key", "deepseek-flash", 1)
        val config = SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "speech-key")
        service.save(config)
        assertEquals(config, service.load())
        assertEquals(config, kotlinx.serialization.json.Json.decodeFromString<SpeechConfig>(settings.get(SettingKeys.speechConfig)!!))
        assertEquals("deepseek", aiConfigs.getDefault()?.provider)
        assertFalse(config.toString().contains("speech-key"))
    }

    @Test fun textOnlyGeminiIsNotASpeechConfiguration() {
        aiConfigs.insert("gemini", "https://generativelanguage.googleapis.com", "old-key", "gemini-2.5-flash", 1)
        assertNull(service.load())
        service.save(SpeechConfig("siliconflow", "FunAudioLLM/SenseVoiceSmall", "https://api.siliconflow.cn/v1", "new-key"))
        assertEquals("siliconflow", service.load()?.provider)
    }

    @Test fun corruptExplicitSettingsNeverSilentlyUseAnotherProvidersKey() {
        aiConfigs.insert("openai", "https://api.openai.com/v1", "old-key", "chat-model", 1)
        settings.upsert(SettingKeys.speechConfig, "encrypted:invalid json")
        assertNull(service.load())
    }

    @Test fun legacyCustomTranscriptionModelIsPreserved() {
        aiConfigs.insert("openai", "https://api.openai.com/v1", "old-key", "chat-model", 1)
        settings.upsert(SettingKeys.speechModel, "custom-asr")
        val config = service.load()!!
        assertEquals("compatible", config.provider)
        assertEquals("custom-asr", config.model)
        assertNull(config.validationError())
    }

    @Test fun savingTextFreezesConfirmedLegacySpeechAndPreservesOldTextRows() {
        settings.upsert(SettingKeys.speechModel, "whisper-1")
        aiConfigs.insert("openai", "https://api.openai.com/v1", "original", "chat", 1)
        val before = assertNotNull(service.load())
        assertEquals("original", before.apiKey)
        aiConfigs.saveText("openai", "https://proxy.example/v1", "replacement", "new-chat")
        assertEquals(before, SpeechSettingsService(settings, AiConfigService(AIConfigRepository(db))).load())
        assertEquals("new-chat", aiConfigs.getDefault()?.model_name)
        assertEquals(2, aiConfigs.getAllSync().size)
        assertEquals("original", aiConfigs.getAllSync().single { it.model_name == "chat" }.api_token)
    }

    @Test fun missingLegacyCredentialsCannotBindToANewTextKey() {
        settings.upsert(SettingKeys.speechModel, "whisper-1")
        aiConfigs.saveText("openai", "https://api.openai.com/v1", "new", "chat")
        assertNull(service.load())
        assertEquals("whisper-1", settings.get(SettingKeys.speechModel))
    }

    @Test fun freshInstallAndBlankLegacyValuesNeverEnableSpeechOnTextSave() {
        aiConfigs.saveText("openai", "https://api.openai.com/v1", "first", "chat")
        assertNull(service.load())
        assertFalse(service.hasSavedConfig())
        settings.upsert(SettingKeys.speechModel, " ")
        aiConfigs.saveText("openai", "https://api.openai.com/v1", "next", "next-chat")
        assertNull(service.load())
        assertEquals("next", aiConfigs.getDefault()?.api_token)
    }

    @Test fun explicitSpeechRemainsIndependentWhenAnotherTextProviderIsSaved() {
        val speech = SpeechConfig("compatible", "custom-asr", "https://speech.example/v1", "speech")
        service.save(speech)
        aiConfigs.saveText("openai", "https://api.openai.com/v1", "text", "chat")
        assertEquals(speech, service.load())
        settings.upsert(SettingKeys.speechConfig, "{broken")
        settings.upsert(SettingKeys.speechModel, "whisper-1")
        aiConfigs.saveText("deepseek", "https://api.deepseek.com/v1", "new", "deepseek-flash")
        assertNull(service.load())
        assertEquals("{broken", settings.get(SettingKeys.speechConfig))
    }

    @Test fun ambiguousOrUntrustedLegacyCredentialsRequireConfirmation() {
        settings.upsert(SettingKeys.speechModel, "whisper-1")
        aiConfigs.insert("openai", "https://proxy.example/v1", "old", "chat", 1)
        assertNull(service.load())
        aiConfigs.insert("openai", "https://api.openai.com/v1", "second", "chat2")
        assertNull(service.load())
        aiConfigs.saveText("deepseek", "https://api.deepseek.com", "third", "deepseek-flash")
        assertNull(service.load())
    }

    @Test fun copiedWhitespaceIsTrimmedBeforeSaving() {
        service.save(SpeechConfig("minimax", " asr-1.0 ", " https://api.minimax.cn/v1/ ", " key\n"))
        assertEquals(SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "key"), service.load())
    }

    @Test fun localModelIsSelectableWithoutCredentialsAndClearsStrayFields() {
        val fresh = speechProviders.single { it.id == TinyAsrCatalog.PROVIDER_ID }.newConfig()
        assertEquals("zh-Hans", fresh.model)
        assertEquals("", fresh.apiAddress)
        assertEquals("", fresh.apiKey)
        assertNull(fresh.validationError())
        assertNotNull(fresh.copy(model = "ja").validationError())
        assertNotNull(fresh.copy(apiKey = "stray").validationError())
        service.save(fresh.copy(apiAddress = "https://ignored.example", apiKey = "stray"))
        assertEquals(fresh, service.load())
        assertFailsWith<IllegalArgumentException> { service.save(fresh.copy(model = "missing")) }
        val english = fresh.copy(model = "en")
        service.save(english)
        assertEquals(english, SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db))).load())
        assertFalse(service.isLocalAiSharingEnabled())
        service.setLocalAiSharingEnabled(true)
        assertTrue(SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db))).isLocalAiSharingEnabled())
        service.setLocalAiSharingEnabled(false)
        assertFalse(service.isLocalAiSharingEnabled())
    }

    @Test fun localSavePreservesCloudSlotAndRestartResolvesSelection() {
        val cloud = SpeechConfig("minimax", "asr-1.0", "https://proxy.example/v1", "cloud-key")
        service.save(cloud)
        val local = SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "en", "", "")
        service.save(local)
        assertEquals(local, service.load())
        assertEquals(cloud, service.loadCloudConfig())
        assertTrue(settings.get(SettingKeys.speechConfig)!!.contains("cloud-key"))
        assertEquals("en", settings.get(SettingKeys.speechLocalSelection))
        assertFalse(settings.get(SettingKeys.speechLocalSelection)!!.contains("cloud-key"))

        val reopened = SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db)))
        assertEquals(local, reopened.load())
        assertEquals(cloud, reopened.loadCloudConfig())

        // Saving a cloud config again clears the local marker and restores the active cloud selection.
        reopened.save(cloud)
        assertNull(settings.get(SettingKeys.speechLocalSelection))
        assertEquals(cloud, reopened.load())

        // Old builds stored local selection in speech_config; keep loading it and migrate on next save.
        val legacyLocal = SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", "")
        settings.upsert(SettingKeys.speechConfig, kotlinx.serialization.json.Json.encodeToString(legacyLocal))
        val legacy = SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db)))
        assertEquals(legacyLocal, legacy.load())
        assertNull(legacy.loadCloudConfig())
        legacy.save(local)
        assertNull(settings.get(SettingKeys.speechConfig))
        assertEquals("en", settings.get(SettingKeys.speechLocalSelection))
        assertEquals(local, legacy.load())
    }

    @Test fun localSaveNeverMovesCloudCredentialsIntoLocalMarker() {
        val cloud = SpeechConfig("openai", "whisper-1", "https://proxy.example/v1", "secret-key")
        service.save(cloud)
        val dirtyLocal = SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "https://proxy.example/v1", "secret-key")
        assertNotNull(dirtyLocal.validationError())
        service.save(dirtyLocal)
        assertEquals(TinyAsrCatalog.PROVIDER_ID, service.load()?.provider)
        assertEquals("", service.load()?.apiKey)
        assertEquals(cloud, service.loadCloudConfig())
        assertEquals("zh-Hans", settings.get(SettingKeys.speechLocalSelection))
        assertEquals(cloud, service.loadCloudConfig())
        assertFalse(settings.get(SettingKeys.speechLocalSelection)!!.contains("secret-key"))
        assertTrue(settings.get(SettingKeys.speechConfig)!!.contains("secret-key"))
    }

    @Test fun legacyCloudConfigSurvivesLocalSaveAndDatabaseReopen() {
        aiConfigs.insert("openai", "https://api.openai.com/v1", "fixture-legacy", "gpt-4o-mini", 1)
        settings.upsert(SettingKeys.speechModel, "whisper-1")
        val legacyCloud = assertNotNull(service.load())
        assertEquals("fixture-legacy", legacyCloud.apiKey)
        service.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "en", "", ""))
        val reopened = SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db)))
        assertEquals(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "en", "", ""), reopened.load())
        assertEquals(legacyCloud, reopened.loadCloudConfig())
    }

    @Test fun oldEncryptedSpeechConfigurationIsStrictlyConvertedOnce() {
        val config = SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "speech-key")
        settings.upsert(SettingKeys.speechConfig, TestCipher.encrypt(kotlinx.serialization.json.Json.encodeToString(config)))
        SecretFieldProcessor(driver, TestCipher).decryptLegacyFields()
        assertEquals(config, service.load())
        assertEquals(0, SecretFieldProcessor(driver, TestCipher).decryptLegacyFields().updated)
    }

    @Test fun validationRejectsMissingCredentialsInsecureAddressesAndWrongModelFamilies() {
        val valid = SpeechConfig("dashscope", "qwen-audio-3.1-asr-flash", "https://dashscope.aliyuncs.com", "key")
        assertNull(valid.validationError())
        assertNotNull(valid.copy(apiKey = " ").validationError())
        assertNotNull(valid.copy(apiAddress = "http://example.com").validationError())
        assertNotNull(valid.copy(model = "qwen-audio-3.1-asr-flash-message").validationError())
        assertNotNull(valid.copy(model = "qwen-audio-3.1-asr-flash-filetrans").validationError())
        assertNotNull(valid.copy(provider = "deepseek").validationError())
        assertFailsWith<IllegalArgumentException> { service.save(valid.copy(apiKey = "")) }
    }

    @Test fun dashscopeDefaultsToQwenAudio4AndPreservesSavedFutureModels() {
        val default = speechProviders.single { it.id == "dashscope" }.newConfig()
        assertEquals("qwen-audio-4-asr", default.model)
        assertNull(default.copy(apiKey = "key").validationError())
        val future = SpeechConfig("dashscope", "qwen-audio-5.2-asr-flash",
            "https://ws123.cn-beijing.maas.aliyuncs.com/api/v1", "key")
        assertNull(future.validationError())
        service.save(future)
        assertEquals(future, SpeechSettingsService(SettingRepository(db), AiConfigService(AIConfigRepository(db))).load())
        for (bad in listOf("qwen-audio-4-asr-realtime", "qwen-audio-4-asr-async", "qwen-audio-asr-flash",
            "qwen-audio-4.0-asr-realtime", "qwen-audio-4-asr-filetrans")) {
            assertNotNull(future.copy(model = bad).validationError(), bad)
        }
    }

    @Test fun refreshedBailianModelsPreserveBuiltinsAndSelectedInVersionOrder() {
        val provider = speechProviders.single { it.id == "dashscope" }
        val filtered = filterBailianAsrModels(listOf(
            "qwen-audio-3.1-asr-flash", "qwen-audio-4-asr", "other", "qwen-audio-4-asr-realtime",
            "qwen-audio-4-asr", "qwen-audio-3.2-asr",
        ))
        assertEquals(listOf("qwen-audio-4-asr", "qwen-audio-3.2-asr", "qwen-audio-3.1-asr-flash"), filtered)
        val options = speechModelOptions(provider, filtered, listOf("qwen-audio-5.0-asr", "qwen-audio-3.0-asr-flash"))
        assertEquals(listOf("qwen-audio-5.0-asr", "qwen-audio-4-asr", "qwen-audio-3.2-asr",
            "qwen-audio-3.1-asr-flash", "qwen-audio-3.0-asr-flash", "qwen3-asr-flash"), options)
    }

    private object TestCipher : SecretValueCipher {
        override fun encrypt(value: String) = "encrypted:$value"
        override fun decrypt(value: String) = value.removePrefix("encrypted:")
        override fun isEncrypted(value: String) = value.startsWith("encrypted:")
    }
}

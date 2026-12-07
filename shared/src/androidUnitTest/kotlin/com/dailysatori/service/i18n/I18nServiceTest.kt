package com.dailysatori.service.i18n

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class I18nServiceTest {
    @Test fun missingKeyNeverReadsOrUsesTheOtherLanguage() = withSettings { settings ->
        settings.upsert("app_language", "en")
        val service = I18nService(settings)
        service.init()
        val reads = mutableListOf<String>()
        service.installTranslationLoader({ _, e -> throw AssertionError(e) }) { file ->
            reads += file
            if (file == "en.txt") "title\tEnglish" else "extra\t中文"
        }
        assertEquals("English", service.t("title"))
        assertEquals("extra", service.t("extra"))
        service.loadTranslationBundle("zh", "extra\t中文")
        assertEquals("extra", service.t("extra"))
        // A second argument is a format argument now, never the fallback of a missing key.
        assertEquals("extra", service.t("extra", "custom"))
        assertEquals("custom", service.tOrDefault("extra", "custom"))
        assertEquals(listOf("en.txt"), reads)
    }

    @Test fun firstLookupRetriesFailedEnglishOnceAcrossConcurrentReaders() = withSettings { settings ->
        settings.upsert("app_language", "en")
        val service = I18nService(settings)
        service.init()
        val reads = mutableListOf<String>()
        val failures = mutableListOf<String>()
        service.installTranslationLoader({ lang, _ -> failures += lang }) { file ->
            reads += file
            if (reads.size <= 2) throw java.io.IOException("unavailable")
            check(file == "en.txt")
            "title\tEnglish"
        }
        assertEquals("en", service.getCurrentLanguage())
        assertEquals(listOf("en.txt", "en.yaml"), reads)
        val readers = List(8) { java.util.concurrent.CompletableFuture.supplyAsync { service.t("title") } }
        readers.forEach { assertEquals("English", it.get(3, java.util.concurrent.TimeUnit.SECONDS)) }
        assertEquals(listOf("en.txt", "en.yaml", "en.txt"), reads)
        assertEquals(listOf("en"), failures)
    }

    @Test fun permanentFailureDoesNotPublishPartialDataOrSpinOnLookups() = withSettings { settings ->
        settings.upsert("app_language", "en")
        val service = I18nService(settings)
        service.init()
        service.loadTranslationBundle("zh", "title\t中文")
        val reads = mutableListOf<String>()
        service.installTranslationLoader({ _, _ -> }) { name ->
            reads += name
            if (name.endsWith(".txt")) "title\tpartial\nbroken" else ""
        }
        repeat(40) {
            assertEquals("unavailable", service.tOrDefault("title", "unavailable"))
            assertEquals("title", service.t("title"))
        }
        assertEquals(listOf("en.txt", "en.yaml", "en.txt", "en.yaml"), reads)
        assertEquals("en", service.getCurrentLanguage())
        assertEquals("en", settings.get("app_language"))
    }

    @Test fun failedSwitchKeepsValidResourcesThenExplicitRetryCanUseYaml() = withSettings { settings ->
        settings.upsert("app_language", "zh")
        val service = I18nService(settings)
        service.init()
        val reads = mutableListOf<String>()
        var yamlAvailable = false
        service.installTranslationLoader({ _, _ -> }) { file ->
            reads += file
            assertEquals("zh", service.getCurrentLanguage())
            when (file) {
                "zh.txt" -> "title\t中文"
                "en.txt" -> "title\tpartial\nbroken"
                "en.yaml" -> if (yamlAvailable) "title: English" else throw java.io.IOException("not ready")
                else -> error(file)
            }
        }
        assertFalse(service.setLanguage("en"))
        assertEquals("zh", service.getCurrentLanguage())
        assertEquals("zh", settings.get("app_language"))
        assertEquals("中文", service.t("title"))
        yamlAvailable = true
        assertTrue(service.setLanguage("en"))
        assertEquals("en", settings.get("app_language"))
        assertEquals("English", service.t("title"))
        assertTrue(service.setLanguage("zh"))
        assertEquals("中文", service.t("title"))
        assertEquals(listOf("zh.txt", "en.txt", "en.yaml", "en.txt", "en.yaml"), reads)
    }

    @Test fun loadingEnglishAfterChineseKeepsDefaultDiagnosticsInChinese() = withSettings { settings ->
        val service = I18nService(settings)
        service.init()
        loadTranslations(service, "zh", "en")

        assertEquals("zh", service.getCurrentLanguage())
        assertEquals("诊断管理", service.t("diagnostics.title"))
        assertEquals("导出最近半小时日志与崩溃现场", service.t("diagnostics.subtitle"))
        assertEquals("导出最近 30 分钟日志", service.t("diagnostics.exportRecent"))
        assertEquals("已保存到所选位置", service.t("diagnostics.saved"))
        assertEquals("取消", service.t("diagnostics.cancel"))
    }

    @Test fun savedLanguageWinsRegardlessOfTranslationLoadingOrder() = withSettings { settings ->
        settings.upsert("app_language", "en")
        val service = I18nService(settings)
        service.init()
        loadTranslations(service, "en", "zh")

        assertEquals("en", service.getCurrentLanguage())
        assertEquals("Diagnostics", service.t("diagnostics.title"))
    }

    @Test fun changingLanguageSelectsTheCorrespondingLoadedTranslations() = withSettings { settings ->
        val service = I18nService(settings)
        loadTranslations(service, "zh", "en")
        service.setLanguage("zh")

        assertEquals("诊断管理", service.t("diagnostics.title"))
        assertEquals("zh", settings.get("app_language"))
        service.setLanguage("en")
        assertEquals("Diagnostics", service.t("diagnostics.title"))
    }

    @Test fun completionFeedbackStaysCompactForLongTasksWithLinks() = withSettings { settings ->
        val service = I18nService(settings)
        loadTranslations(service, "zh", "en")
        val content = "这个周末提醒我注册一个图区的 Google 账号，然后购买它的会员。".repeat(20) +
            "https://x.com/Lniosytest/status/210787423749277786"
        for (language in listOf("zh", "en")) {
            service.setLanguage(language)
            val message = service.t("reminder_ui.completed_message", *arrayOf(content))
            assertTrue(message.length <= 30, "Completion feedback must not repeat the task: $language")
            assertFalse(message.contains("https://"))
            assertTrue(service.t("reminder_ui.cycle_completed").length <= 30)
        }
    }

    @Test fun resourceSyntaxOutsideTheFastReaderFallsBackToYamlParsing() = withSettings { settings ->
        val service = I18nService(settings)
        service.init()
        // Four-space nesting is valid YAML that the startup reader deliberately refuses.
        service.loadTranslation("zh", "group:\n    deep: \"\u503c\"\n")
        assertEquals("\u503c", service.t("group.deep"))
    }

    @Test fun startupBundleProvidesTheSameStringsAsTheYamlResources() = withSettings { settings ->
        val service = I18nService(settings)
        service.init()
        for (language in listOf("zh", "en")) {
            service.loadTranslationBundle(language, File("../app/src/main/assets/i18n/$language.txt").readText())
        }
        assertEquals("诊断管理", service.t("diagnostics.title"))
        service.setLanguage("en")
        assertEquals("Diagnostics", service.t("diagnostics.title"))
    }

    private fun loadTranslations(service: I18nService, vararg languages: String) {
        languages.forEach { language ->
            service.loadTranslation(language, File("src/commonMain/resources/i18n/$language.yaml").readText())
        }
    }

    private fun withSettings(block: (SettingRepository) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            block(SettingRepository(DailySatoriDatabase(driver)))
        } finally {
            driver.close()
        }
    }
}

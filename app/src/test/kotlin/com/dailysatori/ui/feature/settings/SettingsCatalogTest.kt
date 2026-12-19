package com.dailysatori.ui.feature.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import java.io.File
import com.dailysatori.service.phone.PhoneOptions
import com.dailysatori.ui.feature.settings.reminder.ReminderDeliveryAccess
import com.dailysatori.service.i18n.I18nService
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase

class SettingsCatalogTest {
    @Test fun homeHasSixteenDistinctRowsAndFiveContextualActions() {
        assertEquals(listOf(4, 5, 4, 3), settingsHomeEntries.groupBy { it.group }.values.map { it.size })
        assertEquals(16, settingsHomeEntries.map { it.title }.distinct().size)
        assertEquals(16, settingsHomeEntries.map { it.destination }.distinct().size)
        assertEquals(5, settingsHomeEntries.count { it.action != null })
        val application = settingsHomeEntries.takeLast(3)
        assertEquals(listOf(SettingsAction.CHECK_UPDATE, SettingsAction.EXPORT_LOGS, null),
            application.map { it.action })
    }

    @Test fun optionalIntakeDoesNotPromptForUnusedPermissions() {
        val summary = HomeSummary(smsGranted = false, notificationGranted = false, smsEnabled = true)
        val rows = permissionRows(summary, ReminderDeliveryAccess(true, true))
        assertEquals(listOf("read_sms"), rows.filter { it.status == "denied" }.map { it.key })
        assertEquals("optional", rows.single { it.key == "read_notifications" }.status)
    }

    @Test fun shortcutsFindTheirOwnTargets() {
        fun first(query: String) = searchSettings(query) { it }.first().destination
        assertEquals(SettingsDestination(SettingsPage.BACKUP_SETTINGS, "transfer"), first("换手机"))
        assertEquals(SettingsDestination(SettingsPage.BACKUP_RESTORE), first("还原"))
        assertEquals(SettingsDestination(SettingsPage.AUTHORIZATION, "notification"), first("微信"))
        assertEquals(SettingsPage.SPEECH, first("转文字").page)
        assertEquals(SettingsPage.WEB_SERVICE, first("Token").page)
        assertEquals(SettingsPage.AUTHORIZATION, first("自动记账").page)
        assertEquals(SettingsDestination(SettingsPage.CONTENT_SOURCES, "add"), first("添加来源"))
    }

    @Test fun searchFindsDirectUpdateAndLogExportActions() {
        assertEquals(SettingsAction.CHECK_UPDATE, searchSettings("检查更新") { it }.single().action)
        val export = searchSettings("导出日志") { it }.single()
        assertEquals(SettingsAction.EXPORT_LOGS, export.action)
        assertEquals(SettingsPage.DIAGNOSTICS, export.destination.page)
    }

    @Test fun relatedPagesArePeersAndReturnDirectlyToSettings() {
        val oldPages = setOf("HOT_NEWS", "REMOTE_NEWS", "EXTERNAL_FAVORITES")
        assertTrue(SettingsPage.entries.none { it.name in oldPages })
        assertEquals(listOf(SettingsPage.BACKUP_SETTINGS, SettingsPage.BACKUP_RESTORE),
            SettingsPage.BACKUP_RESTORE.groupPages())
        assertEquals(listOf(SettingsPage.AI_CONFIG, SettingsPage.SPEECH), SettingsPage.SPEECH.groupPages())
        assertTrue(searchSettings("模型 分配") { it }.isEmpty())
        SettingsPage.entries.forEach { assertEquals(SettingsPage.MAIN, it.parent()) }
    }

    @Test fun searchFindsPermissionSectionAndEnglishKeywords() {
        val sms = searchSettings(" 短信权限 ") { it }.single()
        assertEquals(SettingsDestination(SettingsPage.AUTHORIZATION, "sms"), sms.destination)
        assertTrue(searchSettings("API KEY") { it }.any { it.destination.page == SettingsPage.AI_CONFIG })
        listOf("GitHub", "Hacker News", "小红书", "今日头条", "知乎", "V2EX", "Linux DO", "RSSHub",
            "热榜", "远程新闻", "remote news", "hot news").forEach { query ->
            assertTrue(searchSettings(query) { it }.any { it.destination.page == SettingsPage.CONTENT_SOURCES })
        }
        assertTrue(searchSettings("restore") { it }.any { it.destination.page == SettingsPage.BACKUP_RESTORE })
        listOf("import", "导入", "Flutter").forEach { query ->
            assertTrue(searchSettings(query) { it }.isEmpty())
        }
        assertTrue(searchSettings("zz-not-a-setting") { it }.isEmpty())
        assertTrue(searchSettings("  ") { it }.isEmpty())
    }

    @Test fun updateProgressTranslationsFormatKnownAndUnknownBytes() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val service = I18nService(SettingRepository(DailySatoriDatabase(driver)))
            service.loadTranslation("zh", File("src/main/assets/i18n/zh.yaml").readText())
            service.init("zh")
            assertEquals("正在下载 25% · 1.0 KB / 2.0 KB",
                service.t("settings_design.update_downloading_known", 25, "1.0 KB", "2.0 KB"))
            assertEquals("已下载 1.0 KB · 总大小未知",
                service.t("settings_design.update_downloading_unknown", "1.0 KB" as Any))
        }
    }

    @Test fun localizedTitlesAreSearchable() {
        assertTrue(searchSettings("Voix") { if (it == "settings_design.speech") "Voix" else it }
            .any { it.destination.page == SettingsPage.SPEECH })
    }

    @Test fun intakeReportsOnlyTheEnabledUsesForEachSource() {
        val both = PhoneOptions(enabled = true, todos = true, ledger = true)
        assertEquals(null, both.copy(enabled = false).purposeKey("sms"))
        assertEquals("sms_both", both.purposeKey("sms"))
        assertEquals("sms_todo", both.copy(ledger = false).purposeKey("sms"))
        assertEquals("notification_ledger", both.copy(todos = false).purposeKey("notification"))
        assertEquals("no_uses", both.copy(todos = false, ledger = false).purposeKey("sms"))
    }

    @Test fun notificationAccessIsResolvedBeforeTimingAndChannelIssues() {
        val access = ReminderDeliveryAccess(false, false, setOf("quiet"))
        assertEquals("notify_missing", access.problem())
        assertEquals("time_missing", access.copy(notificationsAllowed = true).problem())
        assertEquals("channel_missing", ReminderDeliveryAccess(true, true, setOf("quiet")).problem())
        assertEquals(null, ReminderDeliveryAccess(true, true).problem())
    }

    @Test fun startupBundlesContainTheSameHomeLabelsAsYaml() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val i18n = I18nService(SettingRepository(DailySatoriDatabase(driver)))
            for (lang in listOf("zh", "en")) {
                val dir = File("src/main/assets/i18n")
                i18n.loadTranslation(lang, dir.resolve("$lang.yaml").readText())
                i18n.init(lang)
                val keys = settingsHomeEntries.flatMap { listOf(it.homeTitle(), it.description) }.distinct()
                val expected = keys.associateWith { i18n.t(it) }
                i18n.loadTranslationBundle(lang, dir.resolve("$lang.txt").readText())
                assertEquals(expected, keys.associateWith { i18n.t(it) })
                keys.forEach { assertFalse(it == i18n.t(it), "Missing label $it") }
                assertTrue(i18n.t("settings_home.tag_count", "x", 24).contains("24"))
            }
        }
    }

    @Test fun settingsTranslationsParseAndMatchPackagedResources() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val service = I18nService(SettingRepository(DailySatoriDatabase(driver)))
            val keySets = listOf("zh", "en").map { lang ->
                val asset = File("src/main/assets/i18n/$lang.yaml").readText()
                val shared = File("../shared/src/commonMain/resources/i18n/$lang.yaml").readText()
                fun section(content: String, root: String) = content.substringAfter("\n$root:\n")
                    .lineSequence().takeWhile { it.isBlank() || it.startsWith(" ") }.joinToString("\n")
                service.loadTranslation(lang, asset)
                service.init(lang)
                listOf("settings_design", "settings_home", "news_sources", "models").flatMap { root ->
                    val translated = section(asset, root)
                    assertTrue(translated.isNotBlank())
                    assertEquals(translated, section(shared, root))
                    Regex("^  ([a-z_]+):", RegexOption.MULTILINE).findAll(translated).map { match ->
                        val key = "$root.${match.groupValues[1]}"
                        assertFalse(service.t(key) == key, "Missing translation: $lang/$key")
                        key
                    }.toList()
                }.toSet()
            }
            assertEquals(keySets[0], keySets[1])
        }
    }
}

package com.dailysatori.service.i18n

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A value passed to a translation must be substituted, never used as the fallback of a missing key.
 * The templates are the shipped ones, so a wrong placeholder shows up here instead of on screen.
 */
class I18nFormatRenderingTest {
    @Test
    fun valuesAreSubstitutedInBothLanguages() {
        withBundles { i18n, lang ->
            when (lang) {
                "zh" -> {
                    assertEquals("当前 RSS", i18n.t("content_sources.current_prefix", "RSS"))
                    assertEquals("已关联「远程新闻」", i18n.t("content_sources.menu_linked_with", "远程新闻"))
                    assertEquals("42 条", i18n.t("content_sources.count", 42L))
                    val unlink = i18n.t("content_sources.unlink_body_named", "远程新闻")
                    assertTrue(unlink.contains("远程新闻"))
                    assertFalse(unlink.contains("%s"), "no raw placeholder leaks: " + unlink)
                }
                else -> {
                    assertEquals("current RSS", i18n.t("content_sources.current_prefix", "RSS"))
                    assertEquals("Linked with \"Remote news\"", i18n.t("content_sources.menu_linked_with", "Remote news"))
                    assertEquals("42 items", i18n.t("content_sources.count", 42L))
                    val unlink = i18n.t("content_sources.unlink_body_named", "Remote news")
                    assertTrue(unlink.contains("Remote news"))
                    assertFalse(unlink.contains("%s"))
                }
            }
        }
    }

    @Test
    fun aMissingKeyStillHonoursAnExplicitFallback() {
        withBundles { i18n, _ ->
            assertEquals("取消", i18n.tOrDefault("button.missing_key_for_test", "取消"))
        }
    }

    private fun withBundles(block: (I18nService, String) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            val i18n = I18nService(SettingRepository(DailySatoriDatabase(driver)))
            val root = "src/commonMain/resources/i18n/"
            i18n.loadTranslation("zh", File(root + "zh.yaml").readText())
            i18n.loadTranslation("en", File(root + "en.yaml").readText())
            i18n.init("zh")
            block(i18n, "zh")
            i18n.setLanguage("en")
            block(i18n, "en")
        } finally {
            driver.close()
        }
    }
}

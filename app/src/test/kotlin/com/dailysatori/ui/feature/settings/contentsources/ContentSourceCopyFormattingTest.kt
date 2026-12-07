package com.dailysatori.ui.feature.settings.contentsources

import android.app.Application
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.DailySatoriDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The list and its link dialogs must render real values, not the raw template. The bundles used here are
 * the shipped ones, so a missing or misplaced placeholder shows up as a failure instead of on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ContentSourceCopyFormattingTest {
    @Test
    fun chineseRowsAndDialogsRenderTheirValues() {
        withI18n("zh") { i18n ->
            assertEquals("当前 RSS", i18n.t("content_sources.current_prefix", "RSS"))
            assertEquals("已关联「远程新闻」", i18n.t("content_sources.menu_linked_with", "远程新闻"))
            assertTrue(i18n.t("content_sources.unlink_body_named", "远程新闻").contains("远程新闻"))
            assertFalse(i18n.t("content_sources.unlink_body_named", "远程新闻").contains("%s"))
            assertTrue(i18n.t("content_sources.link_body_account", "X 收藏").contains("X 收藏"))
            assertFalse(i18n.t("content_sources.link_body_news", "远程新闻").contains("%s"))
            assertEquals("42 条", i18n.t("content_sources.count", 42L))
        }
    }

    @Test
    fun englishRowsAndDialogsRenderTheirValues() {
        withI18n("en") { i18n ->
            assertEquals("current RSS", i18n.t("content_sources.current_prefix", "RSS"))
            assertEquals("Linked with \"Remote news\"", i18n.t("content_sources.menu_linked_with", "Remote news"))
            val unlink = i18n.t("content_sources.unlink_body_named", "Remote news")
            assertTrue(unlink.contains("Remote news"))
            assertFalse(unlink.contains("%s"))
            assertFalse(i18n.t("content_sources.link_body_account", "X favorites").contains("%s"))
            assertEquals("42 items", i18n.t("content_sources.count", 42L))
        }
    }

    @Test
    fun theStartupFlatBundleFormatsTheSameWayAsTheYaml() {
        withI18n("zh", flat = true) { i18n ->
            assertEquals("当前 RSS", i18n.t("content_sources.current_prefix", "RSS"))
            assertEquals("42 条", i18n.t("content_sources.count", 42L))
        }
    }

    private fun withI18n(lang: String, flat: Boolean = false, block: (I18nService) -> Unit) {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, ApplicationProvider.getApplicationContext(), null).use { driver ->
            val i18n = I18nService(SettingRepository(DailySatoriDatabase(driver)))
            if (flat) {
                i18n.loadTranslationBundle(lang, File("src/main/assets/i18n/" + lang + ".txt").readText())
            } else {
                i18n.loadTranslation(lang, File("src/main/assets/i18n/" + lang + ".yaml").readText())
            }
            i18n.init(lang)
            block(i18n)
        }
    }
}

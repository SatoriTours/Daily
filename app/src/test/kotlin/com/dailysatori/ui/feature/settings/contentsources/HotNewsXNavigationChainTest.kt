package com.dailysatori.ui.feature.settings.contentsources

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.hotnews.HotNewsClient
import com.dailysatori.service.hotnews.HotNewsService
import com.dailysatori.service.hotnews.HotNewsStore
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.settings.hotnews.HotNewsSettingsScreen
import com.dailysatori.ui.feature.settings.hotnews.HotNewsSettingsViewModel
import com.dailysatori.ui.theme.DailySatoriTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.compose.KoinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class HotNewsXNavigationChainTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun singlePlatformEditorOpensWithoutTheOldListAndClosesBackToContentManagement() {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, ApplicationProvider.getApplicationContext(), null).use { driver ->
            val settings = SettingRepository(DailySatoriDatabase(driver))
            val i18n = I18nService(settings).apply {
                loadTranslation("zh", File("src/main/assets/i18n/zh.yaml").readText())
                init("zh")
            }
            HttpClient(MockEngine { error("Opening settings must not fetch a feed") }).use { http ->
                val client = HotNewsClient(http)
                val model = HotNewsSettingsViewModel(
                    HotNewsService(client, HotNewsStore(settings), { error("Opening settings must not call AI") }),
                    client,
                    i18n,
                )
                var backCount = 0
                try {
                    composeRule.setContent {
                        KoinApplication(application = { modules(module { single { i18n } }) }) {
                            DailySatoriTheme(darkTheme = false) {
                                HotNewsSettingsScreen(
                                    onBack = { backCount++ },
                                    initialPlatform = "x",
                                    viewModel = model,
                                )
                            }
                        }
                    }
                    // The editor is the same single-platform form, never the old full platform list.
                    composeRule.onNodeWithText("X 热点").assertIsDisplayed()
                    composeRule.onNodeWithText("RSS / Atom 完整地址").assertIsDisplayed()
                    composeRule.onNodeWithText("平台 RSS").assertDoesNotExist()
                    composeRule.runOnIdle { assertEquals(0, backCount) }
                    composeRule.onNodeWithContentDescription("返回").performClick()
                    composeRule.waitForIdle()
                    composeRule.runOnIdle { assertEquals(1, backCount) }
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        }
    }

    @Test fun productionNewsShortcutsOpenTheHotListGroupInContentManagement() {
        val navHost = File("src/main/kotlin/com/dailysatori/core/navigation/NavHost.kt").readText()
        val hotNewsContent = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/HotNewsContent.kt").readText()
        val homeScreen = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()

        assertTrue(
            navHost.contains(
                "onOpenHotNewsSettings = { navController.navigate(HotNewsSettingsRoute(hotlistsFirst = true)) }",
            ),
            "the reading page opens the single content management route for any platform key",
        )
        val route = navHost.substringAfter("measuredDestination<HotNewsSettingsRoute>")
            .substringBefore("measuredDestination<")
        assertTrue(route.contains("ContentSourcesSettingsScreen("))
        assertFalse(route.contains("HotNewsSettingsScreen("))
        assertTrue(route.contains("hotlistsFirst = route.hotlistsFirst"))
        assertFalse(hotNewsContent.contains("HotNewsSettingsScreen("))
        assertEquals(2, Regex("""onOpenHotNewsSettings\s*=""").findAll(homeScreen).count())
    }
}

package com.dailysatori.ui.feature.settings.contentsources

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.navigation.HotNewsSettingsRoute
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
import kotlinx.serialization.Serializable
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

@Serializable
internal data object TestHotNewsFeedRoute

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class HotNewsXNavigationChainTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun hotNewsShortcutOpensTheActualXFeedEditorAndReturnsToPlatformSettings() {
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
                try {
                    composeRule.setContent {
                        KoinApplication(application = { modules(module { single { i18n } }) }) {
                            val nav = rememberNavController()
                            DailySatoriTheme(darkTheme = false) {
                            NavHost(nav, startDestination = TestHotNewsFeedRoute) {
                                composable<TestHotNewsFeedRoute> {
                                    Text("配置热点来源", Modifier.clickable { nav.navigate(HotNewsSettingsRoute()) })
                                }
                                composable<HotNewsSettingsRoute> {
                                    HotNewsSettingsScreen(onBack = { nav.popBackStack() }, viewModel = model)
                                }
                                }
                            }
                        }
                    }
                    composeRule.onNodeWithText("配置热点来源").performClick()
                    composeRule.onNodeWithText("平台 RSS").assertIsDisplayed()
                    composeRule.onNodeWithText("管理 X 授权").assertDoesNotExist()
                    composeRule.onNode(hasText("配置 RSS 订阅") and hasAnyAncestor(hasTestTag("hot-news-source-x")))
                        .performClick()
                    // The editor shows the same default name the row does; RSS is the only way X is read here.
                    composeRule.onNodeWithText("X 热点").assertIsDisplayed()
                    composeRule.onNodeWithText("RSS / Atom 完整地址").assertIsDisplayed()
                    composeRule.onNode(isDialog()).assertDoesNotExist()
                    composeRule.runOnIdle { model.closeEditor() }
                    composeRule.onNodeWithText("平台 RSS").assertIsDisplayed()
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        }
    }

    @Test fun productionNewsShortcutsUseThePlatformSettingsRoute() {
        val routes = File("src/main/kotlin/com/dailysatori/core/navigation/Routes.kt").readText()
        val navHost = File("src/main/kotlin/com/dailysatori/core/navigation/NavHost.kt").readText()
        val hotNewsContent = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/HotNewsContent.kt").readText()
        val homeScreen = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()

        assertTrue(routes.contains("data class HotNewsSettingsRoute(val platform: String? = null, val adding: Boolean = false)"))
        assertTrue(navHost.contains("measuredDestination<HotNewsSettingsRoute>"))
        assertTrue(
            navHost.contains(
                "onOpenHotNewsSettings = { platformKey -> navController.navigate(HotNewsSettingsRoute(platform = platformKey)) }",
            ),
            "the reading page must open the failing platform's own settings",
        )
        assertFalse(hotNewsContent.contains("HotNewsSettingsScreen("))
        assertEquals(2, Regex("""onOpenHotNewsSettings\s*=""").findAll(homeScreen).count())
    }
}

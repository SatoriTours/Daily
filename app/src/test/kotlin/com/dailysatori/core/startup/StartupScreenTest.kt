package com.dailysatori.core.startup

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dailysatori.service.security.PreparationProgress
import com.dailysatori.service.security.PreparationStep
import com.dailysatori.ui.theme.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class StartupScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun slowOpenShowsOnlyKnownWorkAndCanRecoverFromFailure() {
        val state = mutableStateOf(StartupState.Preparing)
        val progress = mutableStateOf<PreparationProgress?>(null)
        var retried = false
        compose.setContent {
            DailySatoriTheme(darkTheme = progress.value != null) {
                StartupScreen(state.value, progress.value, onRetry = { retried = true }, onDiagnostics = {})
            }
        }
        compose.onNodeWithText("正在打开 Daily Satori").assertIsDisplayed()
        compose.onNodeWithText("数据准备", substring = true).assertDoesNotExist()

        compose.runOnIdle { progress.value = PreparationProgress(PreparationStep.MIGRATE, emptyList()) }
        compose.onNodeWithText("升级数据库结构").assertIsDisplayed()
        compose.onNodeWithText("正在打开 Daily Satori").assertDoesNotExist()

        compose.runOnIdle { state.value = StartupState.Failed }
        compose.onNodeWithText("数据准备未完成").assertIsDisplayed()
        compose.onNodeWithText("导出诊断").assertIsDisplayed()
        compose.onNodeWithText("重试").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(retried) }
    }
}

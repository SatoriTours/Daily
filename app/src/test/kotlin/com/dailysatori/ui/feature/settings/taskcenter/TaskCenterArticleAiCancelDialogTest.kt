package com.dailysatori.ui.feature.settings.taskcenter

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.dailysatori.ui.theme.DailySatoriTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A no-op preview must be reported as "nothing cancelled", never as success. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class TaskCenterArticleAiCancelDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(state: TaskCenterArticleAiCancelState) {
        compose.setContent {
            DailySatoriTheme(darkTheme = false) {
                TaskCenterArticleAiCancelDialog(state = state, onDismiss = {}, onConfirm = {})
            }
        }
    }

    @Test
    fun anEmptyQueuePreviewIsANoOpWithOnlyKeep() {
        show(TaskCenterArticleAiCancelState.Empty)
        compose.onNodeWithText("当前没有可取消的文章队列调度").assertIsDisplayed()
        compose.onNodeWithText("保留").assertIsDisplayed()
        compose.onNodeWithText("取消队列").assertDoesNotExist()
    }

    @Test
    fun aRacedPreviewReportsNothingCancelledInsteadOfSuccess() {
        show(TaskCenterArticleAiCancelState.Noop)
        compose.onNodeWithText("队列已变化，没有取消任何任务").assertIsDisplayed()
        compose.onNodeWithText("取消队列").assertDoesNotExist()
    }
}

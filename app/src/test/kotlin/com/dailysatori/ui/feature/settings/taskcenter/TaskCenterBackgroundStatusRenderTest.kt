package com.dailysatori.ui.feature.settings.taskcenter

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dailysatori.ui.theme.DailySatoriTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class TaskCenterBackgroundStatusRenderTest {
    @get:Rule val compose = createComposeRule()

    @Test fun compactStatusShowsReasonAndExpandsDetailsOnTap() {
        compose.setContent {
            DailySatoriTheme {
                Surface {
                    Column {
                        TaskCenterBackgroundStatusContent(
                            successText = "最近内容任务完成 today 13:32",
                            nextCheckText = "下次检查预计 today 14:30",
                            reason = "系统限制后台运行，可在系统设置允许后台活动",
                            detailText = "后台检查时间由系统预计调度，可能延后。",
                            errorReason = true,
                        )
                    }
                }
            }
        }
        val primary = compose.onNodeWithText("最近内容任务完成 today 13:32 · 下次检查预计 today 14:30")
        primary.assertExists()
        compose.onNodeWithText("系统限制后台运行，可在系统设置允许后台活动").assertExists()
        compose.onNodeWithText("后台检查时间由系统预计调度，可能延后。").assertDoesNotExist()
        primary.performClick()
        compose.onNodeWithText("后台检查时间由系统预计调度，可能延后。").assertExists()
    }
}

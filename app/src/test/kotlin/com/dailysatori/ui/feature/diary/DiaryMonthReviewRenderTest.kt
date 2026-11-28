package com.dailysatori.ui.feature.diary

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.dailysatori.shared.db.Diary_record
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
class DiaryMonthReviewRenderTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun monthlyReviewShowsSummaryWithoutEntryTags() {
        val diary = Diary_record(1, "记录一次讨论。", "管理, 产品, 点子", null, null, 0, 0, null)
        compose.setContent {
            DailySatoriTheme {
                DiaryMonthHeader(listOf(diary), "这个月你把想法落到了实处。")
            }
        }

        compose.onNodeWithText("这个月你把想法落到了实处。").assertExists()
        listOf("#管理", "#产品", "#点子").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }
}

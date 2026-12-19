package com.dailysatori.ui.feature.article

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.ArticleAiView
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.service.articleai.ArticleBodyKind
import com.dailysatori.service.articleai.ArticleLanguage
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.theme.DailySatoriTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.sql.Driver
import java.sql.DriverManager
import kotlin.math.abs
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN")
class ArticleAiReaderRenderTest {
    /** 规则统一管理 Activity、帧时钟、语义点击与滚动，无手工送帧与 sleep。 */
    @get:Rule
    val compose = createComposeRule()

    @Test fun summaryAndTranslationAreContinuousAndShortTranslationAppearsOnce() = withReaderDatabase { db ->
        val original = (1..20).joinToString("\n\n") { "Original paragraph $it reports the complete library story." }
        val remote = RemoteArticle(1, TITLE, "https://example.org/story", content = original)
        val articles = ArticleRepository(db)
        val id = assertNotNull(articles.saveRemoteArticleForSync(remote)).article.id
        val article = assertNotNull(articles.getById(id))
        val repo = ArticleAiRepository(db, SettingRepository(db)).apply { record(article, remote) }
        val hash = repo.input(article).hash
        val legacySummary = "**核心内容：** 缓存摘要样文\n\n**为什么重要（分析）：** 旧版分析。"
        val oneTranslation = "缓存译文样文\n\n末尾细节完整保留。"
        db.articleAiQueries.putArticleAiResult(hash, "summary", 1, "zh-Hans", legacySummary, 0)
        db.articleAiQueries.putArticleAiResult(hash, "translation", 1, "zh-Hans", "$oneTranslation\n\n$oneTranslation", 1)
        val cached = repo.view(article)
        val readingView = mutableStateOf(cached.copy(shortBody = false))
        composeReader(readingView, original)
        compose.onNodeWithText("缓存摘要样文").assertExists()
        compose.onNodeWithText("旧版分析。", substring = true).assertDoesNotExist()
        compose.onNodeWithText("缓存译文样文").assertExists()
        compose.onNodeWithText("末尾细节完整保留。").assertExists()
        compose.onNodeWithText("仅处理文章前部", substring = true).assertExists()
        compose.onNodeWithText(TITLE).assertExists()
        compose.runOnIdle { readingView.value = cached.copy(translatedTitle = "缓存译文的中文标题") }
        compose.onNodeWithText("缓存译文的中文标题").assertExists()
        compose.onNodeWithText(TITLE).assertDoesNotExist()
        compose.runOnIdle { readingView.value = cached.copy(translation = null, translatedTitle = "缓存译文的中文标题") }
        compose.onNodeWithText("缓存译文的中文标题").assertExists()
        compose.onNodeWithText(TITLE).assertDoesNotExist()
        compose.runOnIdle { readingView.value = cached }
        compose.onNodeWithText("查看原文").assertDoesNotExist()
        compose.onNodeWithText("example.org", substring = true).assertDoesNotExist()
        compose.runOnIdle { readingView.value = cached.copy(shortBody = true, translationPartial = false) }
        compose.onNodeWithText("缓存摘要样文").assertDoesNotExist()
        assertEquals(1, compose.onAllNodesWithText("缓存译文样文").fetchSemanticsNodes().size)
        compose.runOnIdle { assertFalse(readingView.value.canRequestReading()) }
        compose.runOnIdle { readingView.value = cached.copy(summary = null, translation = null) }
        compose.onNodeWithText("Original paragraph 1 reports", substring = true).assertExists()
        compose.runOnIdle { assertTrue(readingView.value.canRequestReading()) }
    }

    @Test fun arrivingTranslationKeepsTheVisibleParagraphAndItsRelativeOffset() = withReaderDatabase {
        val original = (1..14).joinToString("\n\n") { i ->
            "English passage $i " + "The garden path winds past the trees beside the quiet river. ".repeat(if (i == 3) 8 else 3)
        }
        val translated = (1..14).joinToString("\n\n") { i ->
            "中文第 ${i} 段 " + "花园的小径沿着安静的河岸。".repeat(if (i == 3) 11 else 4)
        }
        val initial = ArticleAiView(ArticleBodyKind.BODY, ArticleLanguage.FOREIGN, 400, null, null,
            false, false, false, "running", null, null, "", original = original)
        val view = mutableStateOf(initial)
        composeReader(view, original)
        val english = compose.onNodeWithText("English passage 3", substring = true)
        val scroller = compose.onNode(hasScrollAction())
        val viewport = scroller.fetchSemanticsNode()
        val top = viewport.positionInRoot.y
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, viewport.size.height * 0.5f) }
        compose.waitForIdle()
        val block = english.fetchSemanticsNode()
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) {
            it(0f, block.positionInRoot.y - top + block.size.height * 0.35f)
        }
        compose.waitForIdle()
        fun fraction(label: String): Float {
            val text = compose.onNodeWithText(label, substring = true).fetchSemanticsNode()
            return (top - text.positionInRoot.y) / text.size.height
        }
        val before = fraction("English passage 3")
        assertTrue(before in 0.25f..0.45f, "The test must begin inside the third paragraph: $before")
        compose.runOnIdle {
            view.value = initial.copy(translatedTitle = "花园步道", summary = "新增摘要展示消息。".repeat(10),
                sourceSummary = true, jobState = "queued")
        }
        assertTrue(abs(fraction("English passage 3") - before) < 0.03f, "Header-only changes must not shift original text")
        compose.runOnIdle { view.value = view.value.copy(jobState = "succeeded", translation = translated) }
        compose.waitForIdle()
        val after = fraction("中文第 3 段")
        assertTrue(abs(after - before) < 0.12f, "Read the same part of paragraph 3: $before -> $after")

        val revised = translated.replace("中文第", "重译第").replace("花园的小径沿着安静的河岸。", "绿道沿河伸展。")
        compose.runOnIdle { view.value = view.value.copy(translation = revised) }
        val afterRedo = fraction("重译第 3 段")
        assertTrue(abs(afterRedo - after) < 0.12f, "Retranslation must keep the current paragraph: $after -> $afterRedo")

        compose.runOnIdle { view.value = view.value.copy(translation = "简短译文第一段。\n\n简短译文第二段。") }
        compose.onNodeWithText("简短译文第二段。").assertExists()
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -viewport.size.height.toFloat()) }
        compose.onNodeWithText("花园步道").assertExists()
    }

    private fun composeReader(view: androidx.compose.runtime.State<ArticleAiView>, original: String) {
        compose.setContent {
            DailySatoriTheme {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    ArticleAiReader(view.value, TITLE, original)
                }
            }
        }
    }

    private fun withReaderDatabase(test: (DailySatoriDatabase) -> Unit) {
        // Robolectric 沙箱与普通用例用不同类加载器解析 JDBC 驱动，而 DriverManager 的驱动扫描只
        // 执行一次：先跑的一方决定后续能否连接 jdbc:sqlite。两种类加载器各注册一次，结果不再依赖
        // 用例执行顺序（不改变任何阅读页断言）。
        listOfNotNull(ClassLoader.getSystemClassLoader(), javaClass.classLoader).distinct().forEach { loader ->
            runCatching {
                val driverType = Class.forName("org.sqlite.JDBC", true, loader)
                DriverManager.registerDriver(driverType.getDeclaredConstructor().newInstance() as Driver)
            }
        }
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val db = DailySatoriDatabase(driver)
            DailySatoriDatabase.Schema.create(driver)
            val settings = SettingRepository(db)
            val i18n = I18nService(settings).apply {
                init("zh")
                loadTranslation("zh", File("src/main/assets/i18n/zh.yaml").readText())
            }
            // 全局 Koin 由本用例单一拥有：此处启动，finally 回收（失败路径同样不遗留）。
            startKoin { modules(module { single { i18n } }) }
            try {
                test(db)
            } finally {
                stopKoin()
            }
        }
    }

    private companion object {
        const val TITLE = "A long fixture title: the complete library news is available for reading"
    }
}

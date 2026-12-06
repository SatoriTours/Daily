package com.dailysatori.service.articleai

import com.dailysatori.service.externalfavorites.sha256Hex
import kotlin.test.*

/**
 * The 2026-12-05 crash stack ended in the per-character scan of [analyzeArticleBody]. Counting may get
 * cheaper, but the numbers, the language decision and the whole-body fingerprint must stay identical,
 * including supplementary-plane Han characters.
 */
class ArticleAiPolicyStatsTest {
    private val han = Regex("[\\p{IsHan}]")
    private val kana = Regex("[\\p{IsHiragana}\\p{IsKatakana}]")
    private val hangul = Regex("[\\p{IsHangul}]")
    private val words = Regex("[\\p{L}\\p{M}]+(?:['’-][\\p{L}\\p{M}]+)*")

    /** The counting rule as it stood before the fix, used as an independent reference. */
    private fun referenceUnits(prose: String): Int {
        val chinese = han.findAll(prose).count()
        val other = words.findAll(prose.replace(han, " ").replace(kana, " ").replace(hangul, " "))
            .map { it.value }.toList()
        return chinese + other.size +
            words.findAll(prose.replace(han, " ").replace(Regex("[^ぁ-ヿ가-힣]+"), " ")).count()
    }

    private fun referenceHash(body: String): String =
        sha256Hex(body.replace(Regex("\\s+"), " ").trim())

    private fun mixedBody(): String = buildString {
        repeat(15) { index ->
            append("第").append(index).append("段中文正文用于验证长文本统计保持不变，包含标点与数字。\n")
            append("東京大学が新研究を発表しました。第").append(index).append("段の日本語。\n")
            append("한국의 최신 소식을 전합니다 ").append(index).append("\n")
            append("English paragraph ").append(index).append(" describes one imported article body.\n")
            append("补充平面字符：𠀀").append(index).append("。\n")
        }
    }

    @Test fun longMixedBodyKeepsExactUnitsAndTheWholeFingerprint() {
        val body = mixedBody()
        val analyzed = analyzeArticleBody(body)
        assertEquals(referenceUnits(body), analyzed.units, "混排长正文的计数规则必须保持不变")
        assertEquals(ArticleLanguage.FOREIGN, analyzed.language, "混排长正文的语言判定必须保持不变")
        assertEquals(referenceHash(body), analyzed.hash, "指纹必须覆盖完整正文且不做截断")
    }

    @Test fun veryLongBodyIsFingerprintedWhole() {
        val body = buildString {
            while (length < 200_000) append("一段普通的中文正文，包含标点与 English words。")
        }
        assertEquals(referenceHash(body), analyzeArticleBody(body).hash, "超长正文的指纹不得截断")
    }

    @Test fun pureScriptBodiesKeepTheirUnits() {
        val cases = listOf(
            ScriptCase("chinese", "这是中文正文。".repeat(400), 2_400, ArticleLanguage.CHINESE),
            ScriptCase("japanese", "東京大学が新研究を発表しました。".repeat(300), 3_600, ArticleLanguage.FOREIGN),
            ScriptCase("korean", "한국의 최신 소식을 전합니다. ".repeat(300), 1_200, ArticleLanguage.FOREIGN),
            ScriptCase("english", "An imported article body describes one paragraph. ".repeat(300), 2_100,
                ArticleLanguage.FOREIGN),
            ScriptCase("supplementary", "补充平面：" + "𠀀".repeat(300) + "。", 304, ArticleLanguage.CHINESE),
        )
        for (case in cases) {
            val analyzed = analyzeArticleBody(case.body)
            assertEquals(case.units, analyzed.units, "计数必须与旧规则一致：" + case.name)
            assertEquals(referenceUnits(case.body), analyzed.units, "计数必须与旧规则一致：" + case.name)
            assertEquals(case.language, analyzed.language, "语言判定必须保持不变：" + case.name)
        }
    }

    @Test fun veryLongHanBodyIsCountedPerRunInsteadOfPerCharacter() {
        val body = "汉".repeat(50_000)
        // The crashed stack walked one match per character; counting per contiguous run keeps the same
        // number while allocating one match per run.
        assertEquals(50_000, Regex("[\\p{IsHan}]").findAll(body).count(), "逐字匹配是旧实现的分配热点")
        assertEquals(1, Regex("[\\p{IsHan}]+").findAll(body).count(), "按连续片段匹配才能避免每字一个 MatchResult")
        assertEquals(50_000, analyzeArticleBody(body).units, "按片段计数不得改变单位数")
    }

    private data class ScriptCase(
        val name: String,
        val body: String,
        val units: Int,
        val language: ArticleLanguage,
    )
}

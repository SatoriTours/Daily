package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.AssistantModelVisibility

/** One local article the user can open right now. */
internal data class LocalArticleHit(val id: Long, val title: String, val hasBody: Boolean, val canSendToCloud: Boolean)

/** A host-composed reply that needs no model and no cloud consent. */
internal data class LocalLookupReply(val text: String, val articles: List<LocalArticleHit>)

/**
 * Two-stage host routing for the personal assistant:
 * 1. recognize only "find my article" / "already-saved link" / "explicit article follow-up";
 * 2. resolve it with local identity data (existence + exclusion only, never the cloud policy).
 *
 * Local display is allowed for records the assistant may read locally; [LocalArticleHit.canSendToCloud]
 * only decides whether the body question may continue to the model. Everything else is NotHandled and
 * keeps the original flow (default intake, ordinary chat, mixed save/reminder directives).
 */
internal class AssistantLocalLookup(
    private val driver: SqlDriver,
    private val privacy: AssistantPrivacyRepository,
    private val cloudEnabled: Boolean,
) {
    private val store = AssistantStore(driver)

    fun answer(sessionId: String, turnId: Long, input: String): LocalLookupReply? {
        if (isWriteDirective(input)) return null
        val contentQuestion = CONTENT.containsMatchIn(input) || QUESTION_CONTENT.containsMatchIn(input)
        val articleQuestion = contentQuestion && ARTICLE_POINTER.containsMatchIn(input)
        val urls = URL.findAll(input).map { it.value.trimEnd('.', ',', ';', '!', '?', '/') }.distinct().toList()
        val quoted = quotedKeywordOf(input)

        // Resolve targets first: exact URL, then an explicit title fragment, then a same-session anchor.
        val byUrl = urls.mapNotNull { localByUrl(it.trim().trimEnd('/')) }
        val targetForQuestion = byUrl.firstOrNull()
        if (urls.isNotEmpty()) {
            val explicitAsk = EXPLICIT_ARTICLE_INTENT.containsMatchIn(input) || URL_EXISTS_ASK.containsMatchIn(input)
            if (byUrl.isEmpty()) {
                // An exact queued save already exists: it is being saved, not missing, and has no openable row.
                if (urls.any { exactSaveTaskQueued(store, it) }) return LocalLookupReply(QUEUED_TEXT, emptyList())
                // A link that is not in the library keeps the project's default intake semantics unless
                // the user explicitly asked whether it is stored.
                return if (explicitAsk && !contentQuestion) LocalLookupReply(NO_MATCH_TEXT, emptyList()) else null
            }
            if (!explicitAsk && !articleQuestion && !isBareLink(input)) return null
            return if (contentQuestion) {
                if (!articleQuestion) return null
                askBody(listOf(byUrl.first()), targetForQuestion)
            } else lookup(byUrl)
        }

        val explicitFind = EXPLICIT_ARTICLE_INTENT.containsMatchIn(input) ||
            (FIND_VERB.containsMatchIn(input) && ARTICLE_POINTER.containsMatchIn(input))
        if (quoted != null) {
            // A bare 《title》 mention is ordinary discussion; only an explicit find or article question uses it.
            val wantsArticle = explicitFind || (contentQuestion && ARTICLE_POINTER.containsMatchIn(input))
            if (!wantsArticle) return null
            val hits = localByKeyword(quoted)
            if (hits.isNotEmpty()) return if (contentQuestion) askBody(hits, hits.first()) else lookup(hits)
            return LocalLookupReply(NO_MATCH_TEXT, emptyList())
        }
        if (FOLLOW_UP.containsMatchIn(input) && (contentQuestion || FIND_VERB.containsMatchIn(input))) {
            val anchored = sessionAnchors(sessionId, turnId)
            if (anchored.isNotEmpty()) {
                return if (contentQuestion) askBody(anchored, anchored.first()) else lookup(anchored)
            }
            return if (contentQuestion) LocalLookupReply(NO_MATCH_TEXT, emptyList()) else null
        }
        if (!explicitFind) return null
        val keyword = derivedKeywordOf(input)
        val hits = keyword?.let(::localByKeyword).orEmpty()
        return when {
            hits.isEmpty() -> LocalLookupReply(NO_MATCH_TEXT, emptyList())
            contentQuestion -> askBody(hits, hits.first())
            else -> lookup(hits)
        }
    }

    private fun lookup(hits: List<LocalArticleHit>): LocalLookupReply {
        val candidates = hits.take(MAX_CANDIDATES)
        if (candidates.size > 1) {
            return LocalLookupReply(
                "找到 " + candidates.size + " 篇，请选择要打开哪一篇：" +
                    candidates.joinToString("；") { "《" + it.title + "》article/" + it.id },
                candidates,
            )
        }
        val hit = candidates.single()
        val cloudNote = if (hit.canSendToCloud) "" else "（来源未获云端授权，仅本机可读）"
        return LocalLookupReply(
            "本机已有：《" + hit.title + "》（article/" + hit.id + "），状态：" +
                (if (hit.hasBody) "正文可读" else "暂无可用正文") + cloudNote + "。可在 App 内打开。",
            candidates,
        )
    }

    private fun askBody(hits: List<LocalArticleHit>, target: LocalArticleHit?): LocalLookupReply? {
        val hit = target ?: hits.first()
        return when {
            // Only a body question that may go to the cloud continues on the model path.
            hit.hasBody && hit.canSendToCloud && cloudEnabled -> null
            !hit.hasBody -> LocalLookupReply(
                "《" + hit.title + "》在本机没有可用正文，无法在这里说明内容；可以在 App 内打开这篇。" +
                    "（article/" + hit.id + "）",
                listOf(hit),
            )
            else -> LocalLookupReply(
                "《" + hit.title + "》在本机有正文" +
                    (if (hit.canSendToCloud) "，但未启用云端分析" else "，内容来自未获云端授权的来源") +
                    "，无法在这里总结；可以在 App 内打开阅读。（article/" + hit.id + "）",
                listOf(hit),
            )
        }
    }

    // Local identity only: the record must exist and not be excluded. Cloud policy is a separate flag.
    private val localColumns = "SELECT a.id, a.title, a.original_markdown_content, a.ai_markdown_content, a.ai_content, " +
        AssistantModelVisibility.articleShareable("a") + " FROM article a WHERE "

    private fun localById(id: String): LocalArticleHit? = store.rows(
        localColumns + "a.id = CAST(? AS INTEGER) AND " + NOT_EXCLUDED, id,
    ) { row(it) }.firstOrNull()

    private fun localByUrl(key: String): LocalArticleHit? = store.rows(
        localColumns + "rtrim(trim(a.url), '/') = ? AND " + NOT_EXCLUDED +
            " ORDER BY a.created_at DESC, a.id DESC LIMIT 1", key,
    ) { row(it) }.firstOrNull()

    private fun localByKeyword(keyword: String): List<LocalArticleHit> = store.rows(
        localColumns + "(a.title LIKE ? ESCAPE '\\' OR a.ai_title LIKE ? ESCAPE '\\') AND " + NOT_EXCLUDED +
            " ORDER BY a.created_at DESC, a.id DESC LIMIT ?",
        like(keyword), like(keyword), (MAX_CANDIDATES + 1).toLong(),
    ) { row(it) }

    /** Same-session article anchors from earlier turns, re-read from the current database. */
    private fun sessionAnchors(sessionId: String, turnId: Long): List<LocalArticleHit> = store.rows(
        "SELECT source_id FROM assistant_reference WHERE source_type = 'article' AND turn_id IN (" +
            "SELECT id FROM assistant_turn WHERE session_id = ? AND id < ? ORDER BY id DESC LIMIT 3) " +
            "ORDER BY turn_id DESC LIMIT 8", sessionId, turnId,
    ) { it.getString(0)!! }.distinct().mapNotNull(::localById)

    private fun row(cursor: app.cash.sqldelight.db.SqlCursor): LocalArticleHit = LocalArticleHit(
        cursor.getLong(0)!!, title(cursor.getString(1)),
        com.dailysatori.data.repository.ArticleBodyText.usableBody(
            cursor.getString(2), cursor.getString(3), cursor.getString(4)) != null,
        cursor.getLong(5) == 1L,
    )

    private fun isBareLink(input: String): Boolean =
        URL.replace(input, "").replace(Regex("[\\s，。；、）\\]]+"), "").isBlank()

    private fun quotedKeywordOf(input: String): String? = QUOTED.find(input)
        ?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.trim()?.take(SEARCH_CHARS)

    private fun derivedKeywordOf(input: String): String? = input.replace(URL, " ")
        .replace(REQUEST_WORDS, " ")
        .replace(Regex("[\\p{Punct}，。；：、？！“”‘’《》「」\\s]+"), " ")
        .trim()
        .takeIf { it.length in 2..SEARCH_CHARS }

    private fun isWriteDirective(input: String): Boolean =
        REMINDER_WORDS.containsMatchIn(input) || hasExplicitArticleSaveDirective(input, input)

    private fun title(value: String?): String = LINK_IN_TEXT.replace(value.orEmpty().replace(Regex("\\s+"), " ").trim(), "[链接]")
        .trim().ifBlank { "无标题" }.take(120)

    private fun like(value: String): String = "%" + value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    private companion object {
        const val MAX_CANDIDATES = 3
        const val SEARCH_CHARS = 60
        val URL = Regex("https?://[^\\s<>\"，。；、）)]+", RegexOption.IGNORE_CASE)
        val LINK_IN_TEXT = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
        val QUOTED = Regex("《([^》]{2,60})》|「([^」]{2,60})」|“([^”]{2,60})”|\"([^\"]{2,60})\"")
        // Stage 1: only explicit "find my article" phrasings. No generic 查/搜 fallback.
        val EXPLICIT_ARTICLE_INTENT = Regex(
            "帮我(找|查|搜)(一下)?(这|那)?(篇|个)?(文章|链接)?|找一下(这|那)?篇|找(这|那)篇文章|" +
                "有没有(这|那)?篇|有没有(这|那)?个链接|这篇文章在不在|存了(吗|没有)|收藏了(吗|没有)|在哪一篇|哪一篇",
            RegexOption.IGNORE_CASE,
        )
        val URL_EXISTS_ASK = Regex(
            "这(个|条)?(链接|网址|url).{0,10}(存|收藏|有|在|存在|重复)|(存在|重复).{0,8}(链接|网址|url)|" +
                "我(存|收藏)(了|过)|在不在(我)?(的)?(资料|文章|收藏)",
            RegexOption.IGNORE_CASE,
        )
        val FIND_VERB = Regex("找|查|搜|有没有|在不在|存了|收藏了|在哪|哪一篇|哪篇")
        val ARTICLE_POINTER = Regex("文章|这篇|那篇|链接|标题")
        val FOLLOW_UP = Regex("这篇|那篇|这(篇|个)文章|该文章|这个链接")
        val CONTENT = Regex("讲的?了?什么|讲了啥|内容|说了?什么|总结|概括|大意|要点")
        val QUESTION_CONTENT = Regex("是什么|什么意思|讲了|说了|介绍")
        val REMINDER_WORDS = Regex("提醒我|待办|闹钟|remind me", RegexOption.IGNORE_CASE)
        val REQUEST_WORDS = Regex("帮我|帮忙|麻烦|请|给我|找一下|找一找|查找|找|查一下|查|搜一下|搜索|搜|有没有|在不在|存了|收藏了|在哪|哪一篇|哪篇|一下|的文章|文章|这篇|那篇|这个|那个|链接")
        const val NOT_EXCLUDED = "NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = 'article' " +
            "AND x.source_id = CAST(a.id AS TEXT))"
        const val QUEUED_TEXT = "这个链接正在保存，还不能打开；保存完成后即可在 App 内查看。"
        const val NO_MATCH_TEXT = "本机没有找到这条记录，可能尚未保存完成；可以稍后再试。"
    }
}

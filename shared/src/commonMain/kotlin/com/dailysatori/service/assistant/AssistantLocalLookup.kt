package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.AssistantModelVisibility
import com.dailysatori.service.assistant.data.articleEvidence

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

    fun answer(sessionId: String, turnId: Long, input: String): LocalLookupReply? =
        resolve(sessionId, turnId, input) {}

    /** Only identities, never the host-composed answer, cross into model preparation. */
    fun modelTargets(turn: AssistantTurn, input: String): List<LocalArticleHit> {
        var targets = emptyList<LocalArticleHit>()
        resolve(turn.sessionId, turn.id, input) { targets = it }
        return targets
    }

    private fun resolve(sessionId: String, turnId: Long, input: String,
        onCloud: (List<LocalArticleHit>) -> Unit): LocalLookupReply? {
        val intent = QUOTED.replace(URL.replace(input, " [input_link_0] "), " ")
        if (isWriteDirective(intent) || OTHER_SOURCE.containsMatchIn(intent) || AssistantRetrievalPlan.applicable(intent)) return null
        val ordinals = ORDINAL.findAll(intent).map { "一二三四五六七八九".indexOf(it.groupValues[1]).takeIf { i -> i >= 0 }
            ?: (it.groupValues[1].toInt() - 1) }.distinct().toList()
        val compare = COMPARE.containsMatchIn(intent)
        val contentQuestion = CONTENT.containsMatchIn(intent) || QUESTION_CONTENT.containsMatchIn(intent) || compare
        val articleQuestion = contentQuestion && ARTICLE_POINTER.containsMatchIn(intent)
        val urls = URL.findAll(input).map { it.value.trimEnd('.', ',', ';', '!', '?', '/') }.distinct().take(MAX_CANDIDATES).toList()
        val quoted = quotedKeywordOf(input)

        // Resolve targets first: exact URL, then an explicit title fragment, then a same-session anchor.
        val byUrl = urls.mapNotNull { localByUrl(it.trim().trimEnd('/')) }
        if (urls.isNotEmpty()) {
            val explicitAsk = EXPLICIT_ARTICLE_INTENT.containsMatchIn(intent) || URL_EXISTS_ASK.containsMatchIn(intent)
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
                askBody(byUrl, compare, onCloud)
            } else lookup(byUrl)
        }

        val explicitFind = EXPLICIT_ARTICLE_INTENT.containsMatchIn(intent) ||
            (FIND_VERB.containsMatchIn(intent) && ARTICLE_POINTER.containsMatchIn(intent))
        if (quoted != null) {
            // A bare 《title》 mention is ordinary discussion; only an explicit find or article question uses it.
            val wantsArticle = explicitFind || (contentQuestion && (articleQuestion || input.contains('《')))
            if (!wantsArticle) return null
            val hits = localByKeyword(quoted)
            if (hits.isNotEmpty()) return if (contentQuestion) askBody(hits, compare, onCloud) else lookup(hits)
            return LocalLookupReply(NO_MATCH_TEXT, emptyList())
        }
        if (ordinals.isNotEmpty() || CONTINUATION.containsMatchIn(intent) ||
            FOLLOW_UP.containsMatchIn(intent) && (contentQuestion || FIND_VERB.containsMatchIn(intent))) {
            val hits = followUp(sessionId, turnId, ordinals, compare)
            if (hits.isEmpty() && ordinals.isEmpty() && CONTINUATION.containsMatchIn(intent)) return null
            if (hits.isEmpty()) return LocalLookupReply(
                if (ordinals.isEmpty()) NO_MATCH_TEXT else "没有找到对应的候选，请重新指定要查看的文章。", emptyList())
            return if (contentQuestion || CONTINUATION.containsMatchIn(intent)) askBody(hits, compare, onCloud) else lookup(hits)
        }
        if (!explicitFind || !ARTICLE_POINTER.containsMatchIn(intent)) return null
        val keyword = derivedKeywordOf(input.substringBefore("，").substringBefore("？"))
        val hits = keyword?.let { localByKeyword(it).ifEmpty { localByContent(it) } }.orEmpty()
        return when {
            hits.isEmpty() -> LocalLookupReply(NO_MATCH_TEXT, emptyList())
            contentQuestion -> askBody(hits, compare, onCloud)
            else -> lookup(hits)
        }
    }

    private fun followUp(sessionId: String, turnId: Long, ordinals: List<Int>, compare: Boolean): List<LocalArticleHit> {
        // Resolve indexes before looking up records; a deleted/excluded entry never shifts the list.
        val ids = sessionAnchors(sessionId, turnId, needsList = ordinals.isNotEmpty() || compare)
        val selected = if (ordinals.isEmpty()) ids else ordinals.map { ids.getOrNull(it) ?: return emptyList() }
        val targets = if (compare && ordinals.size == 1) {
            val current = sessionAnchors(sessionId, turnId, needsList = false).singleOrNull()
                ?.takeIf { it in ids } ?: return emptyList()
            (listOf(current) + selected).distinct()
        } else selected
        return targets.map { localById(it) ?: return emptyList() }
    }

    private fun lookup(hits: List<LocalArticleHit>): LocalLookupReply {
        val candidates = hits.take(MAX_CANDIDATES)
        if (candidates.size > 1) {
            return LocalLookupReply(
                "找到 " + candidates.size + " 篇，请选择要打开哪一篇：" +
                    candidates.mapIndexed { i, hit -> "${i + 1}.《${hit.title}》article/${hit.id}" }.joinToString("；"),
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

    private fun askBody(hits: List<LocalArticleHit>, compare: Boolean, onCloud: (List<LocalArticleHit>) -> Unit): LocalLookupReply? {
        if (hits.size > 1 && !compare) return lookup(hits)
        if (compare && hits.size < 2) return LocalLookupReply("请再指定一篇要比较的文章。", hits)
        if (cloudEnabled && hits.all { it.hasBody && it.canSendToCloud }) {
            onCloud(hits.take(MAX_CANDIDATES))
            return null
        }
        if (hits.size > 1) return LocalLookupReply("缺少可用正文或云端授权，无法比较所选文章。", hits.take(MAX_CANDIDATES))
        val hit = hits.single()
        return when {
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
    private val localColumns = "SELECT r.id, r.title, " + AssistantModelVisibility.articleShareable("r") +
        ", " + articleEvidence.values.joinToString() + " FROM article r WHERE "

    private fun localById(id: String): LocalArticleHit? = store.rows(
        localColumns + "r.id = CAST(? AS INTEGER) AND " + NOT_EXCLUDED, id,
    ) { row(it) }.firstOrNull()

    private fun localByUrl(key: String): LocalArticleHit? = store.rows(
        localColumns + "rtrim(trim(r.url), '/') = ? AND " + NOT_EXCLUDED +
            " ORDER BY CASE WHEN r.url=? THEN 0 ELSE 1 END,r.created_at DESC,r.id DESC LIMIT 1", key, key,
    ) { row(it) }.firstOrNull()

    private fun localByKeyword(keyword: String): List<LocalArticleHit> = store.rows(
        localColumns + "(r.title LIKE ? ESCAPE '\\' OR r.ai_title LIKE ? ESCAPE '\\') AND " + NOT_EXCLUDED +
            " ORDER BY CASE WHEN r.title=? OR r.ai_title=? THEN 0 ELSE 1 END, r.is_favorite DESC, r.created_at DESC, r.id DESC LIMIT ?",
        like(keyword), like(keyword), keyword, keyword, (MAX_CANDIDATES + 1).toLong(),
    ) { row(it) }.let { hits -> hits.filter { it.title == keyword }.ifEmpty { hits } }

    private fun localByContent(keyword: String): List<LocalArticleHit> = store.rows(
        localColumns + NOT_EXCLUDED + articleEvidence.values.joinToString(" OR ", " AND (", ")") { "$it LIKE ? ESCAPE '\\'" } +
            " ORDER BY r.is_favorite DESC,r.created_at DESC,r.id DESC LIMIT $MAX_CANDIDATES",
        *Array(articleEvidence.size) { like(keyword) },
    ) { row(it) }

    /** Same-session article anchors from earlier turns, re-read from the current database. */
    private fun sessionAnchors(sessionId: String, turnId: Long, needsList: Boolean): List<String> = store.rows(
        """SELECT source_id FROM assistant_reference WHERE source_type='article' AND turn_id=(
            SELECT t.id FROM assistant_turn t WHERE t.session_id=? AND t.id<? AND t.response_message_id IS NOT NULL
            AND (SELECT COUNT(*) FROM assistant_reference r WHERE r.turn_id=t.id AND r.source_type='article') >= ?
            AND NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type='chat'
                AND x.source_id IN (CAST(t.id AS TEXT),CAST(t.response_message_id AS TEXT)))
            ORDER BY t.id DESC LIMIT 1) ORDER BY rowid LIMIT 8""", sessionId, turnId, if (needsList) 2 else 1,
    ) { it.getString(0)!! }

    private fun row(cursor: app.cash.sqldelight.db.SqlCursor): LocalArticleHit = LocalArticleHit(
        cursor.getLong(0)!!, title(cursor.getString(1)),
        articleEvidence.keys.indices.any { com.dailysatori.data.repository.ArticleBodyText.isReadableBody(cursor.getString(3 + it)) },
        cursor.getLong(2) == 1L,
    )

    private fun isBareLink(input: String): Boolean =
        URL.replace(input, "").replace(Regex("[\\s，。；、）\\]]+"), "").isBlank()

    private fun quotedKeywordOf(input: String): String? = QUOTED.find(input)
        ?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.trim()?.take(SEARCH_CHARS)

    private fun derivedKeywordOf(input: String): String? = input.replace(URL, " ")
        .replace(REQUEST_WORDS, " ")
        .replace(Regex("^\\s*关于|的\\s*$"), " ")
        .replace(Regex("[\\p{Punct}，。；：、？！“”‘’《》「」\\s]+"), " ")
        .trim()
        .takeIf { it.length in 2..SEARCH_CHARS }

    private fun isWriteDirective(input: String): Boolean =
        hasReminderDirective(input) || hasExplicitArticleSaveDirective(input, input)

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
        val FIND_VERB = Regex("找|查|搜|翻出|调出|有没有|在不在|存了|收藏了|在哪|哪一篇|哪篇")
        val CONTINUATION = Regex("^(?:请)?(?:接着|继续)(?:上一个|上面那篇|上一篇|刚才那篇)")
        val ARTICLE_POINTER = Regex("文章|这篇|那篇|链接|标题")
        val FOLLOW_UP = Regex("这篇|那篇|这(篇|个|两篇|几篇)文章|该文章|这个链接|这两篇|这几篇")
        val ORDINAL = Regex("第([一二三四五六七八九1-9])篇")
        val COMPARE = Regex("比较|对比|区别|异同|差异")
        val OTHER_SOURCE = Regex("这本书|书籍|读书笔记|阅读笔记|日记|提醒|待办")
        val CONTENT = Regex("讲的?了?什么|讲了啥|内容|说了?什么|总结|概括|大意|要点")
        val QUESTION_CONTENT = Regex("是什么|什么意思|讲了|说了|介绍|多少|如何|为什么|怎么|哪些|提到|数据|细节|结论|观点")
        val REQUEST_WORDS = Regex("帮我|帮忙|麻烦|请|给我|翻出|调出|找一下|找一找|查找|找|查一下|查|搜一下|搜索|搜|有没有|在不在|存了|收藏了|在哪|哪一篇|哪篇|一下|的文章|文章|这篇|那篇|这个|那个|链接")
        const val NOT_EXCLUDED = "NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = 'article' " +
            "AND x.source_id = CAST(r.id AS TEXT))"
        const val QUEUED_TEXT = "这个链接正在保存，还不能打开；保存完成后即可在 App 内查看。"
        const val NO_MATCH_TEXT = "本机没有找到这条记录，可能尚未保存完成；可以稍后再试。"
    }
}

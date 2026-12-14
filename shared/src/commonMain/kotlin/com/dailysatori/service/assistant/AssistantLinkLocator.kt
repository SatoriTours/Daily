package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.AssistantModelVisibility

/**
 * Exact durable save-queue identity, shared by the model locator and the local lookup so both agree on
 * "still saving". A prefix of the URL never counts.
 */
internal fun exactSaveTaskQueued(store: AssistantStore, url: String): Boolean {
    val db = com.dailysatori.shared.db.DailySatoriDatabase(store.connection)
    return com.dailysatori.data.repository.AsyncTaskRepository(db).activeArticleSave(url) != null
}

/** Local identity, bounded title and state of one resolved link handle. */
internal data class AssistantLinkFacts(val text: String, val articles: List<AssistantReference>)

/**
 * Resolves the host-issued input_link_N handles against local records.
 *
 * URLs never leave the device, and only content the host can prove cloud-shareable is described:
 * remote/briefing imports and authenticated favorites are reported as protected without exposing a
 * title, record id or body, so this new path can never widen the existing cloud boundary.
 */
internal class AssistantLinkLocator(driver: SqlDriver, private val privacy: AssistantPrivacyRepository) {
    private val store = AssistantStore(driver)

    fun facts(input: String): AssistantLinkFacts {
        val links = inputLinks(input)
        if (links.isEmpty()) return AssistantLinkFacts("", emptyList())
        val lines = mutableListOf<String>()
        val cited = mutableListOf<AssistantReference>()
        links.forEach { (handle, url) ->
            val key = normalized(url)
            val shared = shareableMatch(key)
            val protected = shared == null && (protectedArticleExists(key) || favoriteExists(key))
            lines += describe(handle, url, key, shared, protected)
            shared?.let { cited += AssistantReference("article", it.first.toString(), it.second) }
        }
        return AssistantLinkFacts(lines.joinToString("\n").take(MAX_FACTS_CHARS), cited)
    }

    private fun describe(
        handle: String,
        url: String,
        key: String,
        shared: Pair<Long, String>?,
        protected: Boolean,
    ): String = when {
        shared != null -> handle + " -> 本机已有 article/" + shared.first + "《" + shared.second + "》；" +
            "来源：我的文章；" + shareableState(shared.first)
        protected -> handle + " -> 该链接的内容来自未获云端授权的来源（远程订阅或已认证收藏），" +
            "本对话不提供标题、ID 或正文；可在 App 内查看"
        isQueued(key) -> handle + " -> 该链接正在后台保存（任务排队或执行中），本机暂时还没有可读文章"
        else -> handle + " -> 本机暂无可确认记录，可能尚未收藏或保存完成；不能据此断言文章不存在"
    }

    /** Returns (id, title) only when the record passes the shared cloud policy. */
    private fun shareableMatch(key: String): Pair<Long, String>? = store.rows(
        "SELECT a.id, a.title FROM article a WHERE rtrim(trim(a.url), '/') = ? AND " +
            AssistantModelVisibility.articleShareable("a") + " ORDER BY CASE WHEN a.url = ? THEN 0 ELSE 1 END LIMIT 1",
        key, key,
    ) { it.getLong(0)!! to title(it.getString(1)) }.firstOrNull()

    /** Excluded rows must not even reveal existence, so they are filtered here as well. */
    private fun protectedArticleExists(key: String): Boolean = store.text(
        "SELECT 1 FROM article a WHERE rtrim(trim(a.url), '/') = ? " +
            "AND NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = 'article' " +
            "AND x.source_id = CAST(a.id AS TEXT)) LIMIT 1", key,
    ) != null

    private fun favoriteExists(key: String): Boolean = store.text(
        "SELECT 1 FROM external_favorite_item f WHERE f.canonical_url IS NOT NULL " +
            "AND rtrim(trim(f.canonical_url), '/') = ? " +
            "AND NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = 'external_favorite_item' " +
            "AND x.source_id = CAST(f.id AS TEXT)) LIMIT 1", key,
    ) != null

    private fun shareableState(articleId: Long): String {
        val row = store.rows(
            "SELECT a.status, a.original_markdown_content, a.ai_markdown_content, a.ai_content " +
                "FROM article a WHERE a.id = ?", articleId,
        ) { row ->
            val status = row.getString(0).orEmpty()
            val hasBody = com.dailysatori.data.repository.ArticleBodyText.usableBody(
                row.getString(1), row.getString(2), row.getString(3)) != null
            status to hasBody
        }.firstOrNull() ?: return "状态：处理中；暂无可用正文"
        val (status, hasBody) = row
        val state = when {
            status in setOf("pending", "webContentFetched", "aiProcessing", "retrying") -> "处理中"
            status == "error" -> "处理失败"
            hasBody -> "已保存"
            else -> "待处理"
        }
        return "状态：" + state + "；" + if (hasBody) "正文可读" else "暂无可用正文"
    }

    private fun isQueued(key: String): Boolean = exactSaveTaskQueued(store, key)

    private fun normalized(url: String): String = url.trim().trimEnd('/')

    /** Titles can embed the source link; this path must never forward it. */
    private fun title(value: String?): String = LINK_IN_TEXT.replace(
        value.orEmpty().replace(Regex("\\s+"), " ").trim(), "[链接]",
    ).trim().ifBlank { "无标题" }.take(MAX_TITLE_CHARS)

    private companion object {
        val LINK_IN_TEXT = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
        const val MAX_TITLE_CHARS = 120
        const val MAX_FACTS_CHARS = 2_000
    }
}

/**
 * References are re-validated against the current database instead of being replayed from a snapshot:
 * a deleted, excluded, protected or unopenable object is never reintroduced into the model context.
 */
internal fun recentTurnReferences(
    store: AssistantStore,
    privacy: AssistantPrivacyRepository,
    sessionId: String,
    turnId: Long,
    limit: Int = 8,
): List<AssistantReference> = store.rows(
    "SELECT source_type,source_id FROM assistant_reference WHERE source_type IN ('article','reminder') AND turn_id IN (" +
        "SELECT t.id FROM assistant_turn t WHERE t.session_id=? AND t.id<? AND NOT EXISTS (" +
        "SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type='chat' AND x.source_id IN " +
        "(CAST(t.id AS TEXT),CAST(t.response_message_id AS TEXT))) ORDER BY t.id DESC LIMIT 2) " +
        "ORDER BY turn_id DESC,rowid LIMIT ?",
    sessionId, turnId, limit.toLong(),
) { it.getString(0)!! to it.getString(1)!! }
    .mapNotNull { (source, id) -> currentReference(store, source, id) }
    .filterNot { privacy.isExcluded(it.source, it.id) }

private fun currentReference(store: AssistantStore, source: String, id: String): AssistantReference? = when (source) {
    "article" -> store.rows(
        "SELECT a.title FROM article a WHERE a.id = CAST(? AS INTEGER) AND " +
            AssistantModelVisibility.articleShareable("a"), id,
    ) { it.getString(0) }.firstOrNull()?.let {
        AssistantReference(source, id, LINK_IN_TEXT.replace(it.orEmpty(), "[链接]").trim().take(120))
    }
    "reminder" -> store.text("SELECT content FROM reminder WHERE id = ?", id)
        ?.let { AssistantReference(source, id, LINK_IN_TEXT.replace(it, "[链接]").trim().take(120)) }
    else -> null
}

private val LINK_IN_TEXT = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

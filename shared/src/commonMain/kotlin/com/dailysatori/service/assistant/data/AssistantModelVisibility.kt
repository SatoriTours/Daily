package com.dailysatori.service.assistant.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver

/**
 * Single host-side owner of "may this local record enter a model context?".
 *
 * It is deliberately separate from local identity (a record still exists and opens in the app),
 * from list membership (我的文章/收藏 scope) and from local readability of old replies. Every
 * model-facing path — gateway query/search/aggregate/read, link locator, references, history and
 * selected screen context — must ask this object instead of re-deriving a rule.
 */
internal object AssistantModelVisibility {
    /** Replies produced before this revision are readable in the app but never replayed to a model. */
    // Earlier replies may have used untracked search/query snippets. Keep them local only.
    const val POLICY_VERSION = 3L

    /** Authenticated/briefing/remote article origins stay local, independent of adoption or stars. */
    fun articleShareable(alias: String = "a"): String = "(" + listOf(
        alias + ".origin_cloud_denied = 0",
        alias + ".source_type NOT IN ('remote_news', 'hot_news')",
        "NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = 'article' " +
            "AND x.source_id = CAST(" + alias + ".id AS TEXT))",
        "NOT EXISTS (SELECT 1 FROM remote_article_sync_item s WHERE s.article_id = " + alias + ".id)",
        "NOT EXISTS (SELECT 1 FROM external_favorite_item f WHERE f.article_id = " + alias + ".id)",
        "NOT EXISTS (SELECT 1 FROM unified_news_source u JOIN unified_news_summary n ON n.id = u.summary_id " +
            "WHERE u.source_type IN ('hot_news','remote_article') AND u.source_url IS NOT NULL " +
            "AND CAST(rtrim(substr(u.source_url,1,instr(u.source_url || '#','#') - 1),'/') AS TEXT) = " +
            alias + ".url)",
    ).joinToString(" AND ") + ")"

    /** A numeric article source is a local row. Namespaced remote keys never alias local IDs.
     * Use distinct aliases throughout: this also runs under chatShareable's nested reference query. */
    fun ideaTopicShareable(alias: String): String = """
        NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion topic_excluded
            WHERE topic_excluded.source_type='idea_topic' AND topic_excluded.source_id=$alias.id)
        AND NOT EXISTS (
            SELECT 1 FROM idea_topic_source upstream WHERE upstream.topic_id=$alias.id AND (
                upstream.source_type NOT IN ('diary','news_opportunity','article')
                OR (upstream.source_type='article' AND upstream.source_record_id!=''
                    AND upstream.source_record_id NOT GLOB '*[^0-9]*' AND NOT EXISTS (
                        SELECT 1 FROM article topic_article
                        WHERE CAST(topic_article.id AS TEXT)=upstream.source_record_id
                        AND ${articleShareable("topic_article")}))
                OR (upstream.source_type!='article' AND EXISTS (
                    SELECT 1 FROM assistant_memory_exclusion upstream_excluded
                    WHERE upstream_excluded.source_type=upstream.source_type
                    AND upstream_excluded.source_id=upstream.source_record_id))
                OR (upstream.source_type='diary' AND NOT EXISTS (
                    SELECT 1 FROM diary topic_diary WHERE CAST(topic_diary.id AS TEXT)=upstream.source_record_id))
            )
        )
    """.trimIndent()

    /** User messages are the user's own text; a reply only counts if it is still safely replayable. */
    fun chatShareable(alias: String = "c"): String =
        "(" + alias + ".role = 'user' OR EXISTS (SELECT 1 FROM assistant_turn t " +
            "WHERE t.response_message_id = " + alias + ".id AND " + replyReplayable("t") + "))"

    /**
     * A reply may only re-enter a model context when its recorded references are still model-visible.
     * Local-only replies are stamped with revision 0, and a revoked/deleted source blocks the reply
     * instead of replaying its body. References are the only trace we keep: an unknown source type is
     * treated as unverifiable and blocks replay rather than maintaining a transitive taint graph.
     */
    private fun replyReplayable(turnAlias: String): String = "(" + turnAlias + ".response_policy_version >= " + POLICY_VERSION +
        // Both displayed references and private tool dependencies must pass the same replay gate.
        " AND NOT EXISTS (SELECT 1 FROM (SELECT turn_id, source_id, CASE WHEN source_type GLOB '@*' " +
        "THEN substr(source_type,2) ELSE source_type END AS source_type FROM assistant_reference) r " +
        "WHERE r.turn_id = " + turnAlias + ".id AND (" +
        listOf(
            "EXISTS (SELECT 1 FROM assistant_memory_exclusion revoked WHERE revoked.source_type=r.source_type " +
                "AND revoked.source_id=r.source_id)",
            "r.source_type = 'article' AND NOT EXISTS (SELECT 1 FROM article a WHERE a.id = CAST(r.source_id AS INTEGER) AND " +
                articleShareable("a") + ")",
            "r.source_type = 'chat' AND NOT EXISTS (SELECT 1 FROM chat_conversation c WHERE c.id = CAST(r.source_id AS INTEGER) " +
                "AND c.role = 'user')",
            "r.source_type = 'reminder' AND NOT EXISTS (SELECT 1 FROM reminder x WHERE x.id = r.source_id)",
            "r.source_type = 'diary' AND NOT EXISTS (SELECT 1 FROM diary x WHERE CAST(x.id AS TEXT) = r.source_id)",
            "r.source_type = 'book' AND NOT EXISTS (SELECT 1 FROM book x WHERE CAST(x.id AS TEXT) = r.source_id)",
            "r.source_type = 'book_viewpoint' AND NOT EXISTS (SELECT 1 FROM book_viewpoint x WHERE CAST(x.id AS TEXT) = r.source_id)",
            "r.source_type = 'memory_entry' AND NOT EXISTS (SELECT 1 FROM memory_entry x WHERE CAST(x.id AS TEXT) = r.source_id)",
            "r.source_type = 'idea_topic' AND NOT EXISTS (SELECT 1 FROM idea_topic topic " +
                "WHERE topic.id = r.source_id AND " + ideaTopicShareable("topic") + ")",
            "r.source_type NOT IN ('article','chat','reminder','diary','book','book_viewpoint','memory_entry','idea_topic')",
        ).joinToString(" OR ") + ")))"

    /** True when a single selected/context source may be shown to the model. */
    fun sourceVisible(driver: SqlDriver, source: String, id: String): Boolean = when (source) {
        "article" -> exists(driver,
            "SELECT 1 FROM article a WHERE a.id = CAST(? AS INTEGER) AND " + articleShareable("a"), id)
        "idea_topic" -> exists(driver,
            "SELECT 1 FROM idea_topic topic WHERE topic.id = ? AND " + ideaTopicShareable("topic"), id)
        "chat" -> exists(driver,
            "SELECT 1 FROM chat_conversation c WHERE c.id = CAST(? AS INTEGER) AND " + chatShareable("c"), id)
        // Diary/book/reminder/memory sources keep their existing local-only projection.
        else -> true
    }

    private fun exists(driver: SqlDriver, sql: String, id: String): Boolean = driver.executeQuery(null, sql, {
        QueryResult.Value(it.next().value)
    }, 1) { bindString(0, id) }.value
}

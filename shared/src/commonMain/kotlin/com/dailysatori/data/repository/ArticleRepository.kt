package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

class ArticleRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries

    fun getAll(): Flow<List<Article>> =
        q.selectLocalArticles().asFlow().mapToList(Dispatchers.IO)

    fun observeNewsSummaries(articleIds: List<Long>): Flow<Map<Long, String>> =
        q.selectNewsArticleSummaries(articleIds) { id, content -> id to content.orEmpty() }
            .asFlow().mapToList(Dispatchers.IO).map { it.toMap() }.distinctUntilChanged()

    fun observeFavoriteIdentities(): Flow<Map<Long, String?>> =
        q.selectFavoriteArticleIdentities { id, url -> id to url }.asFlow().mapToList(Dispatchers.IO)
            .map { it.toMap() }.distinctUntilChanged()

    fun markRemoteNewsOrigin(articleId: Long) = markRemoteNewsMetadata(articleId, null)

    fun markHotNewsOrigin(articleId: Long) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticleSourceType("hot_news", now, articleId)
        // A hot-board import is a remote briefing origin: keep it local even before any summary link exists.
        q.markArticleOriginCloudDenied(articleId)
    }

    fun getCards(searchQuery: String = "", tagId: Long? = null, favoritesOnly: Boolean = false,
        sourceId: Long? = null, limit: Long = Long.MAX_VALUE): Flow<List<Article>> =
        articleCardsQuery(searchQuery, tagId, favoritesOnly, sourceId, limit).asFlow().mapToList(Dispatchers.IO)

    fun getCardsSync(searchQuery: String = "", tagId: Long? = null, favoritesOnly: Boolean = false,
        sourceId: Long? = null, limit: Long = Long.MAX_VALUE): List<Article> =
        articleCardsQuery(searchQuery, tagId, favoritesOnly, sourceId, limit).executeAsList()

    private fun articleCardsQuery(searchQuery: String, tagId: Long?, favoritesOnly: Boolean, sourceId: Long?, limit: Long) =
        when {
            searchQuery.isEmpty() && tagId == null && sourceId == null && favoritesOnly ->
                q.selectFavoriteArticleCards(limit, ::articleCard)
            searchQuery.isEmpty() && tagId == null && sourceId == null ->
                q.selectManualArticleCards(limit, ::articleCard)
            searchQuery.isEmpty() && tagId == null && sourceId != null && !favoritesOnly ->
                q.selectSourceArticleCards(sourceId, limit, ::articleCard)
            else -> q.selectArticleCards(sourceId = sourceId, favoritesOnly = if (favoritesOnly) 1L else 0L,
                tagId = tagId, searchQuery = searchQuery, ftsQuery = searchQuery.toFtsPhraseQuery(),
                urlQuery = searchQuery.toArticleUrlQuery(), cardLimit = limit, mapper = ::articleCard)
        }

    private fun articleCard(id: Long, title: String?, aiTitle: String?, summary: String?, markdown: String?,
        url: String?, favorite: Long?, source: String, status: String?, cover: String?, coverUrl: String?,
        pubDate: Long?, created: Long, updated: Long) = Article(
        id = id, title = title, ai_title = aiTitle, ai_content = summary,
        ai_markdown_content = markdown, original_markdown_content = null, url = url,
        is_favorite = favorite, source_type = source, comment = null, status = status,
        cover_image = cover, cover_image_url = coverUrl, pub_date = pubDate,
        created_at = created, updated_at = updated,
        // Card projections never carry provenance; model-facing reads go through the policy owner.
        origin_cloud_denied = 0,
    )

    /** Duplicate detail: current 我的文章 scope, body availability and the other views owning the link. */
    fun findIntakeMatch(url: String): ArticleIntakeMatch? {
        val normalized = url.trim().trimEnd('/')
        if (normalized.isBlank()) return null
        return q.selectArticleIntakeDetail(normalized) { id, title, status, sourceType,
            inFavorites, inRemoteSync, inMyArticles, hasBody ->
            ArticleIntakeMatch(id, title, status, sourceType, inFavorites == 1L, inRemoteSync == 1L,
                inMyArticles == 1L, hasBody == 1L)
        }.executeAsOneOrNull()
    }

    /** A link can live only in an imported favorite, before any local article row exists. */
    fun findFavoriteLinkMatch(url: String): FavoriteLinkMatch? {
        val normalized = url.trim().trimEnd('/')
        if (normalized.isBlank()) return null
        return q.selectFavoriteItemUrlMatch(normalized) { id, title, sourceId -> FavoriteLinkMatch(id, title, sourceId) }
            .executeAsOneOrNull()
    }

    /**
     * Adopts an existing record into 我的文章 without refetching: only the intake marker and, for
     * remote briefing snapshots, the preserved original body are rewritten.
     */
    fun adoptIntakeIntoMyArticles(url: String): ArticleIntakeMatch? {
        if (findIntakeMatch(url) == null) return null
        recordManualIntake(url)
        return findIntakeMatch(url)
    }

    /**
     * Every matching article regardless of the active filter scope. The caller subtracts the ids it
     * already lists, so a search in 收藏 can still reveal a non-favorited local article by keyword or
     * by a pasted URL without widening the default list or duplicating rows.
     */
    fun searchArticleMatches(
        searchQuery: String,
        limit: Long,
        favoritesOnly: Boolean = false,
        tagId: Long? = null,
        sourceId: Long? = null,
    ): List<ArticleScopeHit> {
        if (searchQuery.isBlank() || limit <= 0) return emptyList()
        val anyFilter = if (favoritesOnly || tagId != null || sourceId != null) 1L else 0L
        return q.selectArticleSearchMatches(searchQuery, searchQuery.toFtsPhraseQuery(),
            searchQuery.toArticleUrlQuery(), if (favoritesOnly) 1L else 0L, tagId, sourceId, anyFilter, limit,
        ) { id, title, aiTitle, sourceType, inFavorites, inRemoteSync, inMyArticles ->
            ArticleScopeHit(id, title, aiTitle, sourceType, inFavorites == 1L, inRemoteSync == 1L, inMyArticles == 1L)
        }.executeAsList()
    }

    fun findIntakeArticle(url: String): com.dailysatori.shared.db.SelectArticleIntakeByUrl? {
        val normalized = url.trim().trimEnd('/')
        val exact = q.selectArticleIntakeByExactUrl(normalized).executeAsOneOrNull()
        return exact?.let { com.dailysatori.shared.db.SelectArticleIntakeByUrl(it.id, it.status) }
            ?: q.selectArticleIntakeByUrl(normalized).executeAsOneOrNull()
    }

    /**
     * Inserts or updates the share intake row for [url] in one transaction, so a share sheet
     * save cannot create a second article when the initialization lookup lost the race.
     * Only user-editable fields are written; processed fields of an existing row stay intact.
     */
    fun upsertShareIntake(url: String, title: String?, comment: String?): Pair<Long, Boolean> =
        q.transactionWithResult {
            val existing = findIntakeArticle(url)
            if (existing != null) {
                updateUserMetadata(existing.id, title, comment)
                existing.id to true
            } else {
                insert(title = title, url = url, comment = comment, status = "pending") to false
            }
        }

    /** Writes only the user-editable fields, so concurrent processing output is never overwritten. */
    fun updateUserMetadata(id: Long, title: String?, comment: String?) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticleUserMetadata(title, comment, now, id)
    }

    fun createPendingFromUrl(url: String): Long = q.transactionWithResult {
        val normalized = url.trim().trimEnd('/')
        require(normalized.isNotBlank()) { "Article URL required" }
        val existing = findIntakeArticle(normalized)
        if (existing != null) {
            if (existing.status == "error") updateStatus(existing.id, "pending")
            existing.id
        } else {
            insert(title = "正在加载...", url = normalized, status = "pending",
                pubDate = kotlinx.datetime.Clock.System.now().toEpochMilliseconds())
        }
    }

    fun recordManualIntake(url: String, now: Long = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()): Long = q.transactionWithResult {
        val id = createPendingFromUrl(url)
        val existing = getById(id)
        if (existing?.source_type == SOURCE_REMOTE_NEWS) {
            val original = articleOriginalMarkdown(existing.original_markdown_content, existing.ai_markdown_content, true)
            q.updateArticleOriginalMarkdownContent(original, now, id)
        }
        q.recordArticleManualIntake(now, id)
        id
    }

    fun getPaginated(limit: Long, offset: Long): Flow<List<Article>> =
        q.selectLocalArticlesPaginated(limit, offset).asFlow().mapToList(Dispatchers.IO)

    fun getFavoritesPaginated(limit: Long, offset: Long): Flow<List<Article>> =
        q.selectFavoriteArticlesPaginated(limit, offset).asFlow().mapToList(Dispatchers.IO)

    fun getByStatus(status: String): Flow<List<Article>> =
        q.selectArticlesByStatus(status).asFlow().mapToList(Dispatchers.IO)

    fun getRecoverableForProcessingSync(): List<Article> =
        q.selectRecoverableArticles().executeAsList()

    fun getByTag(tagId: Long): Flow<List<Article>> =
        q.selectArticlesByTag(tagId).asFlow().mapToList(Dispatchers.IO)

    fun search(query: String): Flow<List<Article>> =
        if (query.isBlank()) {
            q.searchArticles(query, query, query).asFlow().mapToList(Dispatchers.IO)
        } else {
            q.searchArticlesFts(query.toFtsPhraseQuery(), query).asFlow().mapToList(Dispatchers.IO)
        }

    fun getByDateRange(startMs: Long, endMs: Long): Flow<List<Article>> =
        q.selectArticlesByDateRange(startMs, endMs).asFlow().mapToList(Dispatchers.IO)

    fun getFavorites(): Flow<List<Article>> =
        q.selectFavoriteArticles().asFlow().mapToList(Dispatchers.IO)

    fun getExternalFavorites(): Flow<List<Article>> =
        q.selectExternalFavoriteArticles().asFlow().mapToList(Dispatchers.IO)

    fun getExternalFavoritesBySource(sourceId: Long): Flow<List<Article>> =
        q.selectExternalFavoriteArticlesBySource(sourceId).asFlow().mapToList(Dispatchers.IO)

    fun searchExternalFavoritesBySource(sourceId: Long, query: String): Flow<List<Article>> =
        if (query.isBlank()) {
            q.selectExternalFavoriteArticlesBySource(sourceId).asFlow().mapToList(Dispatchers.IO)
        } else {
            q.searchExternalFavoriteArticlesBySourceFts(sourceId, query.toFtsPhraseQuery(), query).asFlow().mapToList(Dispatchers.IO)
        }

    fun getDailyCounts(): Flow<Map<Long, Long>> =
        q.selectArticleDailyCounts().asFlow().mapToList(Dispatchers.IO)
            .map { list -> list.associate { it.article_day to it.article_count } }

    fun getById(id: Long) = q.selectArticleById(id).executeAsOneOrNull()

    fun observeById(id: Long): Flow<Article?> =
        q.selectArticleById(id).asFlow().mapToOneOrNull(Dispatchers.IO).distinctUntilChanged()

    fun getSourceNames(id: Long): List<String> =
        q.selectArticleSourceNames(id).executeAsList().filter { it.isNotBlank() }

    fun getByUrl(url: String): Article? = q.selectArticleByUrlNullable(url).executeAsOneOrNull()

    fun insert(
        title: String? = null,
        aiTitle: String? = null,
        aiContent: String? = null,
        aiMarkdownContent: String? = null,
        url: String? = null,
        isFavorite: Long = 0,
        comment: String? = null,
        status: String = "pending",
        coverImage: String? = null,
        coverImageUrl: String? = null,
        pubDate: Long? = null,
    ): Long {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.insertArticle(
            title, aiTitle, aiContent, aiMarkdownContent,
            url, isFavorite, comment, status, coverImage, coverImageUrl, pubDate, now, now,
        )
        return q.selectArticleByUrl(url ?: error("Article URL required for insert")).executeAsOne().id
    }

    fun update(
        id: Long,
        title: String?,
        aiTitle: String?,
        aiContent: String?,
        aiMarkdownContent: String?,
        url: String?,
        isFavorite: Long,
        comment: String?,
        status: String,
        coverImage: String?,
        coverImageUrl: String?,
        pubDate: Long?,
    ) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticle(
            title, aiTitle, aiContent, aiMarkdownContent,
            url, isFavorite, comment, status, coverImage, coverImageUrl, pubDate, now, id,
        )
    }

    /** The comparison and metadata update share one database transaction. */
    fun updateDetailsIfUnchanged(expected: Article, title: String?, comment: String?): Boolean =
        q.transactionWithResult {
            if (getById(expected.id) != expected) return@transactionWithResult false
            update(
                expected.id, title, expected.ai_title, expected.ai_content,
                expected.ai_markdown_content, expected.url, expected.is_favorite ?: 0L,
                comment, expected.status ?: "pending", expected.cover_image,
                expected.cover_image_url, expected.pub_date,
            )
            true
        }

    fun updateAiTitle(id: Long, aiTitle: String?) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticleAiTitle(aiTitle, now, id)
    }

    fun updateAiContent(id: Long, aiContent: String?, aiTitle: String?, coverImageUrl: String?) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticleAiContent(aiContent, aiTitle, coverImageUrl, now, id)
    }

    fun updateAiMarkdownContent(id: Long, aiMarkdownContent: String?) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticleAiMarkdownContent(aiMarkdownContent, now, id)
    }

    fun updateOriginalMarkdownContent(id: Long, original: String) {
        q.updateArticleOriginalMarkdownContent(original, kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), id)
    }

    /**
     * Compare-and-set for a body write: the expected URL and the three body columns must still match
     * the values read before the network fetch, so a concurrent write is never overwritten and a lost
     * race is reported instead of claimed as success. The check and the write share one transaction.
     */
    fun updateBodyIfUnchanged(
        id: Long,
        expectedUrl: String?,
        expectedOriginal: String?,
        expectedAiMarkdown: String?,
        expectedAiContent: String?,
        body: String,
    ): Boolean = q.transactionWithResult {
        val current = getById(id) ?: return@transactionWithResult false
        if (current.url != expectedUrl ||
            current.original_markdown_content != expectedOriginal ||
            current.ai_markdown_content != expectedAiMarkdown ||
            current.ai_content != expectedAiContent
        ) return@transactionWithResult false
        q.updateArticleOriginalMarkdownContent(
            body, kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), id,
        )
        true
    }

    fun updateOverviewIfOriginalMatches(id: Long, original: String, title: String, summary: String) {
        q.updateArticleOverviewIfOriginalMatches(title, summary, kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), id, original)
    }

    fun updateMarkdownIfOriginalMatches(id: Long, original: String, markdown: String) {
        q.updateArticleMarkdownIfOriginalMatches(markdown, kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), id, original)
    }

    fun updateAiTitleIfOriginalMatches(id: Long, original: String, title: String) {
        q.updateArticleAiTitleIfOriginalMatches(title, kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), id, original)
    }

    fun updateStatusIfOriginalMatches(id: Long, original: String, status: String) {
        q.updateArticleStatusIfOriginalMatches(status, kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), id, original)
    }

    fun updateCoverIfUrlMatches(id: Long, url: String, cover: String) {
        q.updateArticleCoverIfUrlMatches(cover, kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), id, url)
    }

    fun updateStatus(id: Long, status: String) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticleStatus(status, now, id)
    }

    fun updateProcessingCompletion(id: Long, status: String, coverImage: String?, coverImageUrl: String?) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateArticleProcessingCompletion(status, coverImage, coverImageUrl, now, id)
    }

    fun fillCoverImageUrlIfMissing(id: Long, coverImageUrl: String): Boolean {
        val existing = getById(id) ?: return false
        if (!existing.cover_image_url.isNullOrBlank() || coverImageUrl.isBlank()) return false
        update(
            id = existing.id,
            title = existing.title,
            aiTitle = existing.ai_title,
            aiContent = existing.ai_content,
            aiMarkdownContent = existing.ai_markdown_content,
            url = existing.url,
            isFavorite = existing.is_favorite ?: 0,
            comment = existing.comment,
            status = existing.status ?: "completed",
            coverImage = existing.cover_image,
            coverImageUrl = coverImageUrl,
            pubDate = existing.pub_date,
        )
        return true
    }

    fun delete(id: Long) = q.transaction {
        q.deleteSetting("article.ai.v3:$id")
        q.deleteArticle(id)
    }

    fun toggleFavorite(id: Long) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.toggleFavorite(now, id)
    }

    fun count(): Long = q.articleCount().executeAsOne()

    fun countFavorites(): Long = q.favoriteArticleCount().executeAsOne()

    fun getAllSync(): List<Article> = q.selectArticles().executeAsList()

    fun getLocalSync(): List<Article> = q.selectLocalArticles().executeAsList()

    fun getByTagSync(tagId: Long): List<Article> = q.selectArticlesByTag(tagId).executeAsList()

    fun searchSync(query: String): List<Article> =
        if (query.isBlank()) {
            q.searchArticles(query, query, query).executeAsList()
        } else {
            q.searchArticlesFts(query.toFtsPhraseQuery(), query).executeAsList()
        }

    fun searchFavoriteFirstSync(query: String): List<Article> =
        if (query.isBlank()) {
            q.searchArticlesFavoriteFirst(query, query, query).executeAsList()
        } else {
            q.searchArticlesFavoriteFirstFts(query.toFtsPhraseQuery(), query).executeAsList()
        }

    fun getFavoritesSync(): List<Article> = q.selectFavoriteArticles().executeAsList()

    fun getExternalFavoritesSync(): List<Article> = q.selectExternalFavoriteArticles().executeAsList()

    fun getExternalFavoritesBySourceSync(sourceId: Long): List<Article> =
        q.selectExternalFavoriteArticlesBySource(sourceId).executeAsList()

    fun searchExternalFavoritesBySourceSync(sourceId: Long, query: String): List<Article> =
        if (query.isBlank()) {
            q.selectExternalFavoriteArticlesBySource(sourceId).executeAsList()
        } else {
            q.searchExternalFavoriteArticlesBySourceFts(sourceId, query.toFtsPhraseQuery(), query).executeAsList()
        }

    fun getFavoritesByDateRangeSync(startMs: Long, endMs: Long): List<Article> =
        q.selectFavoriteArticlesByDateRange(startMs, endMs).executeAsList()

    fun getWeeklyFavoritesByDateRangeSync(startMs: Long, endMs: Long): List<Article> =
        q.selectWeeklyFavoriteArticlesByDateRange(startMs, endMs).executeAsList()

    fun getLatestSync(limit: Int = 5): List<Article> =
        q.selectLocalArticlesPaginated(limit.toLong(), 0).executeAsList()

    fun findLocalArticleForRemote(remoteArticle: RemoteArticle): Article? {
        val fields = remoteArticle.toLocalFavoriteArticleFields()
        val url = fields.url
        if (!url.isNullOrBlank()) return q.selectArticleByUrlNullable(url).executeAsOneOrNull()
        return q.selectArticleByNoUrlRemoteContent(
            title = fields.title,
            ai_content = fields.aiContent,
            ai_markdown_content = fields.aiMarkdownContent,
        ).executeAsOneOrNull()
    }

    fun saveRemoteArticleAsFavorite(remoteArticle: RemoteArticle): Article? {
        val fields = remoteArticle.toLocalFavoriteArticleFields()
        val originalMarkdown = remoteArticle.canonicalOriginalMarkdown()
        val url = fields.url
        val existing = findLocalArticleForRemote(remoteArticle)
        if (existing == null && url.isNullOrBlank()) return insertRemoteArticleFavoriteWithoutUrl(fields, originalMarkdown)

        return if (existing == null) {
            val id = insert(
                title = fields.title,
                aiTitle = fields.aiTitle,
                aiContent = fields.aiContent,
                aiMarkdownContent = fields.aiMarkdownContent,
                url = url,
                isFavorite = fields.isFavorite,
                comment = fields.comment,
                status = fields.status,
                coverImage = fields.coverImage,
                coverImageUrl = fields.coverImageUrl,
                pubDate = fields.pubDate,
            )
            markRemoteNewsMetadata(id, originalMarkdown)
            getById(id)
        } else if (existing.url.isNullOrBlank()) {
            val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
            q.markArticleFavoriteById(now, existing.id)
            if (existing.isRemoteNewsArticle()) markRemoteNewsMetadata(existing.id, originalMarkdown)
            getById(existing.id)
        } else {
            val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
            q.markArticleFavoriteByUrl(
                fields.title,
                fields.aiTitle,
                fields.aiContent,
                fields.aiMarkdownContent,
                fields.status,
                fields.coverImageUrl,
                fields.pubDate,
                now,
                existing.url,
            )
            if (existing.isRemoteNewsArticle()) markRemoteNewsMetadata(existing.id, originalMarkdown)
            q.selectArticleByUrlNullable(existing.url).executeAsOneOrNull()
        }
    }

    fun saveRemoteArticleForSync(
        remoteArticle: RemoteArticle,
        existingArticleId: Long? = null,
        preserveAiContent: Boolean = false,
        preserveOriginal: Boolean = false,
    ): RemoteArticleSyncSaveResult? {
        val fields = remoteArticle.toLocalFavoriteArticleFields().copy(isFavorite = 0L)
        val originalMarkdown = remoteArticle.canonicalOriginalMarkdown()
        val existing = existingArticleId?.let(::getById) ?: findLocalArticleForRemote(remoteArticle)
        if (existing == null) {
            val inserted = if (fields.url.isNullOrBlank()) {
                insertRemoteArticleSyncWithoutUrl(fields)
            } else {
                val id = insert(
                    title = fields.title,
                    aiTitle = fields.aiTitle,
                    aiContent = fields.aiContent,
                    aiMarkdownContent = fields.aiMarkdownContent,
                    url = fields.url,
                    isFavorite = 0,
                    comment = fields.comment,
                    status = fields.status,
                    coverImage = fields.coverImage,
                    coverImageUrl = fields.coverImageUrl,
                    pubDate = fields.pubDate,
                )
                getById(id)
            } ?: return null
            markRemoteNewsMetadata(inserted.id, originalMarkdown)
            return RemoteArticleSyncSaveResult(article = inserted, inserted = true, updated = false)
        }
        if (!existing.isRemoteNewsArticle()) {
            return RemoteArticleSyncSaveResult(article = existing, inserted = false, updated = false)
        }

        val nextAiTitle = if (preserveAiContent) existing.ai_title else fields.aiTitle ?: existing.ai_title
        val nextAiContent = if (preserveAiContent) existing.ai_content else fields.aiContent ?: existing.ai_content
        val nextMarkdown = if (preserveAiContent) existing.ai_markdown_content else fields.aiMarkdownContent ?: existing.ai_markdown_content
        update(
            id = existing.id,
            title = fields.title ?: existing.title,
            aiTitle = nextAiTitle,
            aiContent = nextAiContent,
            aiMarkdownContent = nextMarkdown,
            url = existing.url ?: fields.url,
            isFavorite = existing.is_favorite ?: 0,
            comment = existing.comment,
            status = if (preserveAiContent) existing.status ?: fields.status else fields.status,
            coverImage = existing.cover_image ?: fields.coverImage,
            coverImageUrl = existing.cover_image_url ?: fields.coverImageUrl,
            pubDate = existing.pub_date ?: fields.pubDate,
        )
        if (!preserveOriginal) markRemoteNewsMetadata(existing.id, originalMarkdown)
        return getById(existing.id)?.let { RemoteArticleSyncSaveResult(article = it, inserted = false, updated = true) }
    }

    /**
     * Imported favorite content is written together with its provenance in one transaction: the body
     * and origin_cloud_denied=1 succeed or fail together, and losing the mapping later cannot re-open it.
     */
    fun saveExternalFavoriteArticle(
        title: String,
        url: String,
        summary: String,
        markdown: String,
        pubDate: Long?,
        coverImageUrl: String? = null,
        status: String = "completed",
        refreshLinkedExternalFavoriteContent: Boolean = false,
    ): Article = q.transactionWithResult {
        val existing = getByUrl(url)
        if (existing == null) {
            val id = insert(
                title = title,
                aiContent = summary,
                aiMarkdownContent = markdown,
                url = url,
                isFavorite = 0,
                status = status,
                coverImageUrl = coverImageUrl,
                pubDate = pubDate,
            )
            q.markArticleOriginCloudDenied(id)
            return@transactionWithResult getById(id) ?: error("Inserted external favorite article not found: $url")
        }

        val nextMarkdown = if (refreshLinkedExternalFavoriteContent) {
            markdown
        } else {
            existing.ai_markdown_content.mergeExternalFavoriteMarkdown(markdown)
        }
        val shouldUpdateExternalFavoriteContent = refreshLinkedExternalFavoriteContent || isExternalFavoritePlaceholder(existing)
        update(
            id = existing.id,
            title = if (shouldUpdateExternalFavoriteContent) existing.title.fillBlankWith(title) else existing.title,
            aiTitle = existing.ai_title,
            aiContent = if (refreshLinkedExternalFavoriteContent) {
                summary
            } else if (shouldUpdateExternalFavoriteContent) {
                existing.ai_content.fillBlankWith(summary)
            } else {
                existing.ai_content
            },
            aiMarkdownContent = if (shouldUpdateExternalFavoriteContent) nextMarkdown else existing.ai_markdown_content,
            url = existing.url ?: url,
            isFavorite = existing.is_favorite ?: 0,
            comment = existing.comment,
            status = if (shouldUpdateExternalFavoriteContent) "completed" else existing.status ?: "completed",
            coverImage = existing.cover_image,
            coverImageUrl = existing.cover_image_url ?: coverImageUrl,
            pubDate = existing.pub_date ?: pubDate,
        )
        q.markArticleOriginCloudDenied(existing.id)
        getById(existing.id) ?: error("Updated external favorite article not found: ${existing.id}")
    }

    /** Import update for an already linked article: body and provenance in the same transaction. */
    fun updateImportedFavoriteArticle(
        id: Long,
        title: String?,
        aiTitle: String?,
        aiContent: String?,
        aiMarkdownContent: String?,
        url: String?,
        isFavorite: Long,
        comment: String?,
        status: String,
        coverImage: String?,
        coverImageUrl: String?,
        pubDate: Long?,
    ) {
        q.transaction {
            update(id, title, aiTitle, aiContent, aiMarkdownContent, url, isFavorite, comment, status,
                coverImage, coverImageUrl, pubDate)
            q.markArticleOriginCloudDenied(id)
        }
    }

    private fun insertRemoteArticleFavoriteWithoutUrl(
        fields: LocalFavoriteArticleFields,
        originalMarkdown: String?,
    ): Article? {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.insertArticle(
            fields.title,
            fields.aiTitle,
            fields.aiContent,
            fields.aiMarkdownContent,
            null,
            fields.isFavorite,
            fields.comment,
            fields.status,
            fields.coverImage,
            fields.coverImageUrl,
            fields.pubDate,
            now,
            now,
        )
        val id = q.selectLastInsertedArticleId().executeAsOne()
        markRemoteNewsMetadata(id, originalMarkdown)
        return getById(id)
    }

    private fun insertRemoteArticleSyncWithoutUrl(fields: LocalFavoriteArticleFields): Article? {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.insertArticle(
            fields.title,
            fields.aiTitle,
            fields.aiContent,
            fields.aiMarkdownContent,
            null,
            0,
            fields.comment,
            fields.status,
            fields.coverImage,
            fields.coverImageUrl,
            fields.pubDate,
            now,
            now,
        )
        val id = q.selectLastInsertedArticleId().executeAsOne()
        markRemoteNewsMetadata(id, fields.aiMarkdownContent)
        return getById(id)
    }

    private fun markRemoteNewsMetadata(articleId: Long, originalMarkdown: String?) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        if (!originalMarkdown.isNullOrBlank()) {
            q.updateArticleOriginalMarkdownContent(originalMarkdown, now, articleId)
        }
        q.updateArticleSourceType(SOURCE_REMOTE_NEWS, now, articleId)
        q.markArticleOriginCloudDenied(articleId)
    }

    private fun Article.isRemoteNewsArticle(): Boolean = source_type == SOURCE_REMOTE_NEWS

    companion object {
        const val SOURCE_REMOTE_NEWS = "remote_news"
        const val SOURCE_MANUAL = "manual"
        const val SOURCE_LOCAL = "local"
    }

    private fun String?.fillBlankWith(fallback: String?): String? =
        if (this.isNullOrBlank()) fallback else this

    private fun String?.mergeExternalFavoriteMarkdown(importedMarkdown: String): String {
        val existingMarkdown = this
        return if (existingMarkdown.isNullOrBlank()) {
            importedMarkdown
        } else if (existingMarkdown.isDeterministicExternalFavoriteMarkdown() && existingMarkdown != importedMarkdown) {
            importedMarkdown
        } else {
            existingMarkdown
        }
    }

    private fun String?.isDeterministicExternalFavoriteMarkdown(): Boolean {
        val markdown = this?.trim().orEmpty()
        return markdown.startsWith("# X 收藏") &&
            markdown.contains("\n## 原文\n") &&
            markdown.contains("\n## AI 整理\n") &&
            markdown.endsWith("待整理")
    }

    fun isExternalFavoritePlaceholder(article: Article): Boolean =
        article.ai_markdown_content.isDeterministicExternalFavoriteMarkdown()
}

/** A locally readable body means re-sharing or saving this link never needs to fetch the page again. */
internal fun Article.hasStoredBody(): Boolean =
    !original_markdown_content.isNullOrBlank() || !ai_markdown_content.isNullOrBlank() || !ai_content.isNullOrBlank()

/** A link already owned by a local record; [inMyArticles] mirrors the default article list scope. */
data class ArticleIntakeMatch(
    val id: Long,
    val title: String?,
    val status: String?,
    val sourceType: String,
    val inFavorites: Boolean,
    val inRemoteSync: Boolean,
    val inMyArticles: Boolean,
    val hasBody: Boolean,
) {
    val isProcessing: Boolean
        get() = status in setOf("pending", "webContentFetched", "aiProcessing", "retrying")

    /** Where the user can currently reach this record; used instead of a bare "already exists". */
    val originLabel: String
        get() = when {
            inMyArticles -> "我的文章"
            inFavorites -> "收藏"
            sourceType == ArticleRepository.SOURCE_REMOTE_NEWS -> "远程新闻"
            inRemoteSync -> "远程同步"
            else -> "今日要闻"
        }
}

data class FavoriteLinkMatch(val id: Long, val title: String, val sourceId: Long)

data class ArticleScopeHit(
    val id: Long,
    val title: String?,
    val aiTitle: String?,
    val sourceType: String,
    val inFavorites: Boolean,
    val inRemoteSync: Boolean,
    val inMyArticles: Boolean,
) {
    /** Same ownership wording as an intake duplicate: where the record currently lives. */
    val originLabel: String
        get() = when {
            inMyArticles -> "我的文章"
            inFavorites -> "收藏"
            sourceType == ArticleRepository.SOURCE_REMOTE_NEWS -> "远程新闻"
            inRemoteSync -> "远程同步"
            else -> "今日要闻"
        }
}

data class RemoteArticleSyncSaveResult(
    val article: Article,
    val inserted: Boolean,
    val updated: Boolean,
)

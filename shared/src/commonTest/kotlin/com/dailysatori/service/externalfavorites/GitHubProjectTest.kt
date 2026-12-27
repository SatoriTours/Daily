package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitHubProjectTest {
    @Test
    fun apiStarsImportWithoutAiAndOnlyPublicStarsFetchOnOpen() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val articles = ArticleRepository(db)
            val sourceId = sources.save(provider = "github", displayName = "fixture", accountId = "account",
                accountName = "account", authJson = """{"access_token":"private-token"}""")
            val paths = mutableListOf<String>()
            HttpClient(MockEngine { request ->
                val path = request.url.encodedPath
                paths.add(path)
                when (path) {
                    "/user/starred" -> respond("""[
                        {"id":1,"full_name":"owner/public-repo","description":"Reads local files.","private":false},
                        {"id":2,"full_name":"owner/private-repo","description":"Private description.","private":true}
                    ]""")
                    "/repos/owner/public-repo/readme" -> {
                        assertNull(request.headers[HttpHeaders.Authorization])
                        respond(readmeResponse("owner/public-repo", "## Features\n- Opens local files offline."))
                    }
                    else -> error("Unexpected GitHub request")
                }
            }).use { client ->
                val connector = GitHubStarsConnector(client)
                val source = checkNotNull(sources.getById(sourceId))
                connector.fetchPage(source, pageSize = 20).items.forEach { items.upsertDraft(sourceId, it) }
                assertEquals(2, ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId))
                val organizer = ExternalFavoriteAiOrganizer(items, articles, githubConnector = connector)
                val publicId = checkNotNull(items.getBySourceExternalId(sourceId, "1")?.article_id)
                val privateId = checkNotNull(items.getBySourceExternalId(sourceId, "2")?.article_id)
                assertTrue(organizer.loadMissingGitHubReadme(publicId))
                assertFalse(organizer.loadMissingGitHubReadme(privateId))
                assertFalse(organizer.loadMissingGitHubReadme(publicId))
                assertEquals(listOf("/user/starred", "/repos/owner/public-repo/readme"), paths)
                assertEquals(listOf("Opens local files offline."), githubProjectFeatures(articles.getById(publicId)?.original_markdown_content))
                assertEquals("Private description.", articles.getById(privateId)?.ai_content)
            }
        }
    }

    @Test
    fun refreshRepairsOldArticleAndPreservesEditsWhenPublicLookupFails() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val url = "https://github.com/owner/project"
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val articles = ArticleRepository(db)
            val source = sources.save(provider = "github", displayName = "fixture", accountId = "account",
                accountName = "account", authJson = """{"access_token":"private-token"}""")
            val feedText = "Private feed description that must stay local."
            val legacyReadme = "$feedText\n\nREADME：\n## Features\n- Manage private vaults offline."
            assertEquals(listOf("Manage private vaults offline."), githubProjectFeatures(null, legacyReadme))
            items.upsertDraft(source, GitHubStarsRssEntry(url, url, "old feed title", feedText, null).toDraft())
            ExternalFavoriteImporter(items, articles).importPendingForSource(source)
            val articleId = checkNotNull(items.getBySource(source).single().article_id)
            articles.updateAiMarkdownContent(articleId, "# GitHub Star\n\n    ## 原文\n\n$legacyReadme\n\n    ## AI 整理\n\n    待整理")
            var public = true
            var aiCalls = 0
            var readmeCalls = 0
            var translatedFeature = "按主题查找笔记"
            var editedOriginal: String? = null
            HttpClient(MockEngine { request ->
                assertNull(request.headers[HttpHeaders.Authorization])
                if (request.url.encodedPath.endsWith("/readme")) readmeCalls++
                if (!public) respond("", HttpStatusCode.NotFound)
                else respond(readmeResponse("owner/project", "# Notes\n\nA local project that organizes notes.\n\n## Features\n- Find notes by topic."))
            }).use { client ->
                val connector = GitHubStarsConnector(client)
                val offline = ExternalFavoriteAiOrganizer(items, articles, githubConnector = connector)
                assertEquals(0, offline.organizePendingForSource(source))
                assertEquals(0, readmeCalls)
                (1..2).map { async { offline.loadMissingGitHubReadme(articleId) } }.awaitAll()
                assertFalse(offline.loadMissingGitHubReadme(articleId))
                assertEquals(1, readmeCalls)
                assertEquals(feedText, articles.getById(articleId)?.ai_content)
                assertEquals(listOf("Find notes by topic."), githubProjectFeatures(articles.getById(articleId)?.original_markdown_content))
                val organizer = ExternalFavoriteAiOrganizer(items, articles, generateAnalysis = { input ->
                    aiCalls += 1
                    assertFalse(feedText in input.text)
                    assertFalse("Manage private vaults offline." in input.text)
                    assertEquals("owner/project", input.title)
                    assertEquals(listOf("Find notes by topic."), input.githubFeatures)
                    editedOriginal?.let { articles.updateOriginalMarkdownContent(articleId, it) }
                    ExternalFavoriteAiAnalysis(input.title, "这是一个整理本地笔记的工具。", "", listOf(translatedFeature))
                }, githubConnector = connector)
                assertTrue(organizer.refreshGitHubArticle(articleId))
                val article = articles.getById(articleId)!!
                assertTrue("organizes notes" in article.original_markdown_content.orEmpty())
                assertTrue("整理本地笔记" in article.ai_content.orEmpty())
                assertEquals(listOf("按主题查找笔记"), githubProjectFeatures(article.original_markdown_content))
                assertFalse("按主题查找笔记" in githubProjectReadableOriginal(article.original_markdown_content.orEmpty()))
                assertTrue(offline.refreshGitHubArticle(articleId, includeAi = false))
                assertEquals(listOf("按主题查找笔记"), githubProjectFeatures(articles.getById(articleId)?.original_markdown_content))

                val userSummary = "这是用户写下的简介，完整保留。"
                val userTranslation = "这是用户保留的完整译文。"
                articles.updateAiContent(articleId, userSummary, article.ai_title, article.cover_image_url)
                articles.updateAiMarkdownContent(articleId, userTranslation)
                items.markAiState(items.getBySource(source).single().id, ExternalItemAiStatus.pending.name)
                assertEquals(1, organizer.organizePendingForSource(source))
                assertEquals(1, aiCalls, "An existing summary does not trigger automatic AI")

                translatedFeature = "按主题检索笔记"
                assertTrue(organizer.refreshGitHubArticle(articleId))
                assertEquals(2, aiCalls)
                assertEquals(userSummary, articles.getById(articleId)?.ai_content)
                assertEquals(userTranslation, articles.getById(articleId)?.ai_markdown_content)
                assertEquals(listOf(translatedFeature), githubProjectFeatures(articles.getById(articleId)?.original_markdown_content))

                editedOriginal = "用户在 AI 请求期间编辑的原文"
                assertTrue(organizer.refreshGitHubArticle(articleId))
                assertEquals(editedOriginal, articles.getById(articleId)?.original_markdown_content)
                public = false
                assertTrue(runCatching { organizer.refreshGitHubArticle(articleId) }.isFailure)
                assertEquals(editedOriginal, articles.getById(articleId)?.original_markdown_content)
                assertEquals(userSummary, articles.getById(articleId)?.ai_content)
                assertEquals(3, aiCalls)
            }
        }
    }

    @Test
    fun readableOriginalDropsEmptyBadgeLinksAndKeepsRealLinksAndCode() {
        val emptyBadges = """
            <a href="https://example.org/store">

            </a>

            <A href='https://example.org/badges'> </A>

            <a href="https://example.org/third"></a>
        """.trimIndent()
        val body = """
            #### Highlights
            | Feature | Details |
            | --- | --- |
            | Search | [Docs](https://example.org/search) |

            <a href="https://example.org/docs">Read the docs</a>
            <a id="section"></a>

            ~~~~html
            <a href="https://example.org/code"></a>
            ~~~~~

                <a href="https://example.org/indented"></a>
        """.trimIndent()
        val cached = "Disclaimer.\n\n$emptyBadges\n\n$body"
        val expected = "Disclaimer.\n\n$body"
        assertEquals(expected, githubProjectReadableOriginal(cached))
        assertEquals(expected, githubProjectReadableOriginal("<!-- daily-github-project -->\n$cached"))
    }

    @Test
    fun extractsSpecificFeaturesAndKeepsReadmeTablesAndLinks() {
        val name = "AChep/keyguard-app"
        val readme = """
            # Keyguard

            Password manager for Bitwarden and KeePass.

            #### Highlights
            - a beautiful rich and responsive **Material You** user interface;
            - a **[powerful](https://keyguard.dev/docs/search/)** and **fast search**;
            - a support for creating & using **[passkeys](https://keyguard.dev/docs/passkeys/)** - a modern alternative to passwords.
            - a [watchtower](https://keyguard.dev/docs/watchtower/) that finds items with **Pwned passwords**, **Vulnerable accounts**, **Reused passwords**, **Inactive two factor authentication**, **Inactive passkeys**, and other;
            - **[multi-account support](https://keyguard.dev/docs/multi-account/)** with secure login;
            - add items, modify, and view your vault **[offline](https://keyguard.dev/features/offline-access/)**;
            - a [browser extension](https://keyguard.dev/docs/browser-extension/) for Chrome, Edge, Firefox and other browsers - fills logins, one-time passwords and passkeys from the desktop app;

            ## Looks
            | Platform | Image |
            | :--- | ---: |
            | Phone | ![Screenshot](screenshots/one.png) |
            | Tablet | ![Screenshot](screenshots/two.png) |

            ## Installation
            - Download the current release.
        """.trimIndent()
        val project = githubProject(name, "", readme, "README.md", "https://raw.githubusercontent.com/$name/main/README.md",
            "https://github.com/$name/blob/main/README.md")
        val features = githubProjectFeatures(project.original)
        assertEquals(5, features.size)
        listOf("using passkeys", "Pwned passwords", "Reused passwords", "vault offline", "fills logins").forEach { word ->
            assertTrue(features.any { word in it }, "$word missing from $features")
        }
        assertEquals(2, githubProjectPreviews(project.original).size)
        val original = githubProjectReadableOriginal(project.original)
        assertTrue("| :--- | ---: |" in original)
        assertTrue("| Phone | [项目截图](" in original)
        assertTrue("[passkeys](https://keyguard.dev/docs/passkeys/)" in original)
        assertTrue("- Download the current release." in original)
    }

    @Test
    fun handlesChineseListsAndRejectsDecorativeOrUncitedOutput() {
        val features = githubReadmeFeatures("""
            核心特性
            --------
            1. **[离线查看密码库][vault]**
               支持设备断网时打开已同步的条目。
               - [x] 检查重复密码
               - [检查重复密码](checks.html)
               - [ ] 自动更换已泄露的账户密码
            2) 自动填充网站登录
            - 查看安装说明
            - npm install tools

            [vault]: docs/vault.md

            ### 使用方法
            - 这条安装文字属于说明。
        """.trimIndent())
        assertEquals(listOf("离线查看密码库 支持设备断网时打开已同步的条目。", "检查重复密码", "自动填充网站登录"), features)
        val overview = parseGitHubOverview("owner/repo", """
            {"summary":"这个项目可以管理多个密码库。","features":[
              {"source":1,"text":"离线查看密码库"},
              {"source":7,"text":"导出全部账户"},
              {"source":1,"text":"无网打开密码库"}
            ]}
        """.trimIndent(), features.size)
        assertEquals(listOf("离线查看密码库"), overview.githubFeatures)
    }

    @Test
    fun fallbackUsesShortRealProseAndKeepsAChineseReadmeIntroduction() {
        val old = "A password manager that supports Bitwarden platform and KeePass (KDBX) files. " +
            "It autofills your logins, supports passkeys, works offline, and runs a Watchtower.\n\n主要语言：Kotlin\n\n主题：bitwarden"
        val excerpt = checkNotNull(githubOverviewExcerpt(old, null, "owner/project"))
        assertTrue(excerpt.startsWith("A password manager"))
        assertTrue("autofills your logins" in excerpt)
        assertTrue(excerpt.length < 150)
        assertFalse("主要语言" in excerpt)
        val readme = "# Project\n\n这是一款密码管理工具，支持自动填充网站登录信息。"
        assertEquals("这是一款密码管理工具，支持自动填充网站登录信息。", githubOverviewExcerpt(old, readme, "owner/project"))
    }

    @Test
    fun selectsRealScreenshotFromReadmeTableWithNumericAlt() {
        val project = githubProject("AChep/keyguard-app", "", """
            [![Crowdin](https://badges.crowdin.net/demo.svg)](https://crowdin.com/)
            A password manager supporting Bitwarden and KeePass, with login autofill.
            ![F-Droid](badge_fdroid.png)
            <img src="https://flathub.org/api/badge" alt="Flathub badge">

            #### Looks
            | ![1](https://github.com/AChep/keyguard-app/blob/master/screenshots/phone/Screenshot_20250825_174631.png) |
        """.trimIndent(), "README.md", "https://raw.githubusercontent.com/AChep/keyguard-app/master/README.md",
            "https://github.com/AChep/keyguard-app/blob/master/README.md")

        assertTrue(project.original.contains("![项目截图](https://raw.githubusercontent.com/AChep/keyguard-app/master/screenshots/phone/Screenshot_20250825_174631.png)"))
        assertTrue(project.original.contains("[查看 README](https://github.com/AChep/keyguard-app/blob/master/README.md)"))
        assertEquals("https://raw.githubusercontent.com/AChep/keyguard-app/master/screenshots/phone/Screenshot_20250825_174631.png",
            githubProjectPreview(project.original))
        assertTrue(githubProjectReadableOriginal(project.original).startsWith("[查看项目截图]("))
        assertTrue("autofill" in project.aiText)
        assertFalse("badge_fdroid" in project.original)
        assertFalse("flathub.org/api/badge" in project.original)
    }

    @Test
    fun resolvesHtmlScreenshotRelativeToNestedReadmeUsingActualRef() {
        val readme = "<img alt=\"screenshot\" src='../assets/app.webp'>\n\n[安装](../INSTALL.md#setup)"
        val project = githubProject("owner/project", "", readme, "docs/README.md",
            "https://raw.githubusercontent.com/owner/project/release/current/docs/README.md",
            "https://github.com/owner/project/blob/release/current/docs/README.md")
        assertTrue(project.original.contains("https://raw.githubusercontent.com/owner/project/release/current/assets/app.webp"))
        assertTrue(project.original.contains("[安装](https://github.com/owner/project/blob/release/current/INSTALL.md#setup)"))

        val noPicture = githubProject("owner/project", "A local reader.", "![avatar](images/avatar.png)", null, null, null)
        assertFalse("![" in noPicture.original)
        assertTrue("A local reader." in noPicture.original)
        assertNull(githubProjectName("https://github.com/owner/repo?token=private"))
    }

    @Test
    fun removesOldTemplateIndentWithoutUnindentingCodeInSource() {
        val old = "# GitHub Star\n\n            ## 原文\n\n            - 作者：owner\n\n            Useful project\n\n    code\n\n            ## AI 整理\n\n            待整理"
        assertEquals("- 作者：owner\n\nUseful project\n\n    code", legacyGitHubFavoriteBody(old))
        assertNull(legacyGitHubFavoriteBody(old.replace("待整理", "用户整理过的内容")))
    }
}

@OptIn(ExperimentalEncodingApi::class)
internal fun readmeResponse(name: String, markdown: String): String {
    val body = Base64.encode(markdown.encodeToByteArray())
    return """{"encoding":"base64","content":"$body","path":"README.md",
        "download_url":"https://raw.githubusercontent.com/$name/master/README.md",
        "html_url":"https://github.com/$name/blob/master/README.md"}"""
}

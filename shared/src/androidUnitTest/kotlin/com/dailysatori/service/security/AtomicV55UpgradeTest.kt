package com.dailysatori.service.security

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.articleai.articleTitleKey
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class AtomicV55UpgradeTest {
    // This release adds columns the frozen V55 catalogue cannot reproduce, so canonical V55 inputs use
    // the verified copy path. The shortcut itself stays pinned to the release that shipped it.
    @Test fun canonicalV55UpgradePreservesQueuedIdentityVersionAndKey() = fixture { root, db, key ->
        upgrade(root, db, key).upgrade()
        open(db).use { d ->
            assertEquals(listOf(articleTitleKey("Queued title"), ""), sqlStrings(d, "SELECT title_key FROM article_ai_job ORDER BY id"))
            assertEquals(listOf(com.dailysatori.config.DatabaseConfig.currentSchemaVersion.toString()),
                sqlStrings(d, "SELECT value FROM setting WHERE key='schema_version'"))
            assertEquals(listOf("untouched"), sqlStrings(d, "SELECT content FROM diary"))
        }
        assertEquals("original envelope", key.readText())
    }

    @Test fun failureAfterBackfillAndVersionChangeRollsBackDdlDataAndVersion() = fixture { root, db, key ->
        var verified = false
        assertFails { upgrade(root, db, key, verify = { d ->
            assertEquals(listOf(com.dailysatori.config.DatabaseConfig.currentSchemaVersion.toString()),
                sqlStrings(d,"SELECT value FROM setting WHERE key='schema_version'"))
            verified = true
            error("injected failure before commit")
        }).upgrade() }
        assertTrue(verified)
        open(db).use { d ->
            assertEquals(listOf("55"), sqlStrings(d, "SELECT value FROM setting WHERE key='schema_version'"))
            assertFalse("title_key" in sqlStrings(d, "SELECT name FROM pragma_table_info('article_ai_job')"))
        }
        upgrade(root, db, key).upgrade()
    }

    @Test fun processDeathBeforeCommitRecoversV55AndCanRetry() = fixture { root, db, key ->
        // A separate JVM is essential: an exception would exercise catch/rollback, not crash recovery.
        val testClass = AtomicV55UpgradeTest::class.java
        val cp = buildList {
            add(System.getProperty("java.class.path"))
            for (type in listOf(testClass, CanonicalV55Upgrade::class.java, DailySatoriDatabase::class.java))
                add(File(type.protectionDomain.codeSource.location.toURI()).path)
            testClass.classLoader.getResources("META-INF/MANIFEST.MF").asSequence()
                .filter { it.protocol == "jar" }.forEach {
                    add(File((it.openConnection() as java.net.JarURLConnection).jarFileURL.toURI()).path)
                }
        }.distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", cp,
            javaClass.name, root.path).redirectErrorStream(true).redirectOutput(File(root,"child.log")).start()
        try {
            assertTrue(child.waitFor(30, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(79, child.exitValue(), File(root,"child.log").readText().takeLast(1500))
        } finally { if (child.isAlive) child.destroyForcibly() }
        open(db).use { d ->
            assertEquals(listOf("ok"), sqlStrings(d, "PRAGMA integrity_check"))
            assertEquals(listOf("55"), sqlStrings(d, "SELECT value FROM setting WHERE key='schema_version'"))
            assertFalse("title_key" in sqlStrings(d, "SELECT name FROM pragma_table_info('article_ai_job')"))
            assertEquals(listOf("untouched"), sqlStrings(d, "SELECT content FROM diary"))
        }
        upgrade(root, db, key).upgrade()
    }

    @Test fun noncanonicalTriggerForcesCopyAndCannotDamageOriginal() = fixture { root, db, key ->
        open(db).use { it.execute(null, "CREATE TRIGGER custom_title AFTER UPDATE ON article_ai_job BEGIN DELETE FROM diary; END", 0) }
        var copied = false
        assertFails { upgrade(root, db, key, export = { d, f ->
            copied = true
            d.execute(null, "VACUUM INTO '${f.path}'", 0)
        }).upgrade() }
        assertTrue(copied)
        open(db).use { d ->
            assertEquals(listOf("untouched"), sqlStrings(d, "SELECT content FROM diary"))
            assertEquals(listOf("55"), sqlStrings(d, "SELECT value FROM setting WHERE key='schema_version'"))
        }
    }

    private fun open(db: File) = JdbcSqliteDriver("jdbc:sqlite:${db.path}?foreign_keys=on")
    private fun upgrade(root: File, db: File, key: File,
        verify: (SqlDriver) -> Unit = { d ->
            assertEquals(listOf("ok"), sqlStrings(d, "PRAGMA integrity_check"))
            assertTrue(sqlStrings(d, "PRAGMA foreign_key_check").isEmpty())
        },
        export: (SqlDriver, File) -> Unit = { d, f -> d.execute(null, "VACUUM INTO '" + f.path.replace("'", "''") + "'", 0) }
    ) = DatabaseSchemaUpgrade(File(root,"install"), db, key, ::open, export, checkDatabase = verify)

    private fun fixture(block: (File, File, File) -> Unit) {
        val root = createTempDirectory().toFile()
        try {
            val db = File(root, "db")
            open(db).use { d ->
                DailySatoriDatabase.Schema.create(d)
                // The generated schema is newer than V55: remove the objects added after it so the
                // fixture really is the canonical V55 catalog the fast path recognizes.
                d.execute(null, "DROP TABLE IF EXISTS content_source_link", 0)
                d.execute(null, "DROP TABLE IF EXISTS x_timeline_credential", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN transport_capability", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN transport", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN rss_url", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN rss_token", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN api_base_url", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN removed_at", 0)
                d.execute(null, "ALTER TABLE external_favorite_source DROP COLUMN removed_at", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN purpose", 0)
                d.execute(null, "ALTER TABLE remote_news_source DROP COLUMN config_generation", 0)
                d.execute(null, "DROP TABLE article_ai_job", 0)
                d.execute(null, V55_JOB, 0)
                d.execute(null, "CREATE INDEX idx_article_ai_job_pick ON article_ai_job(state, priority, id)", 0)
                d.execute(null, "CREATE INDEX idx_article_ai_job_hash ON article_ai_job(body_hash, version, target, id)", 0)
                d.execute(null, "PRAGMA user_version=1", 0)
                d.execute(null, "INSERT INTO setting(key,value,created_at,updated_at) VALUES('schema_version','55',1,1)", 0)
                d.execute(null, "INSERT INTO diary(content,created_at,updated_at) VALUES('untouched',1,1)", 0)
                d.execute(null, "INSERT INTO article(id,title,created_at,updated_at) VALUES(1,'Queued title',1,1)", 0)
                d.execute(null, "INSERT INTO article_ai_job(article_id,body_hash,mode,version,target,priority,state) VALUES(1,'hash','TRANSLATION',1,'zh',3,'queued'),(1,'hash','SUMMARY',1,'zh',1,'failed')", 0)
            }
            block(root, db, File(root,"key").apply { writeText("original envelope") })
        } finally { root.deleteRecursively() }
    }
    // Verbatim V55 table DDL (0a443e42^:ArticleAi.sq), not a V56 version marker.
    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val root = File(args.single())
            AtomicV55UpgradeTest().upgrade(root, File(root, "db"), File(root, "key"), verify = { d ->
                check(sqlStrings(d, "SELECT value FROM setting WHERE key='schema_version'") ==
                    listOf(com.dailysatori.config.DatabaseConfig.currentSchemaVersion.toString()))
                check(sqlStrings(d, "SELECT title_key FROM article_ai_job WHERE state='queued'").single().isNotEmpty())
                Runtime.getRuntime().halt(79)
            }).upgrade()
        }
        const val V55_JOB = """CREATE TABLE IF NOT EXISTS article_ai_job (
  id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
  article_id INTEGER NOT NULL,
  body_hash TEXT NOT NULL,
  mode TEXT NOT NULL,
  version INTEGER NOT NULL,
  target TEXT NOT NULL,
  priority INTEGER NOT NULL,
  state TEXT NOT NULL DEFAULT 'queued',
  code TEXT NOT NULL DEFAULT '',
  not_before INTEGER NOT NULL DEFAULT 0,
  requests INTEGER NOT NULL DEFAULT 0,
  cache_hits INTEGER NOT NULL DEFAULT 0
)"""
    }
}

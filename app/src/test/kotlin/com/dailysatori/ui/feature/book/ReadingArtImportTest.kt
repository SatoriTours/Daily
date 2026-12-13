package com.dailysatori.ui.feature.book

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.BookViewpointRepository
import com.dailysatori.platform.FileManager
import com.dailysatori.service.import.ImportService
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ReadingArtImportTest {
    @Test fun importedHintsAndLegacyRowsSelectPicturesWithoutRewritingTheArchive() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val files = FileManager().apply { init(app) }
        val archive = File.createTempFile("reading-art-", ".zip", app.cacheDir)
        try {
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("books.json"))
                zip.write("""[{"id":91,"title":"小王子"}]""".toByteArray())
                zip.putNextEntry(ZipEntry("book_viewpoints.json"))
                zip.write("""[
                    {"id":1,"book_id":91,"title":"灯塔","content":"窗台绿植","outline_json":"{\"readingArtTheme\":\"forest\"}"},
                    {"id":2,"book_id":91,"title":"橘猫","outline_json":"{\"outline\":\"旧提纲\"}"},
                    {"id":3,"book_id":91,"title":"红梅","outline_json":"{bad"}
                ]""".toByteArray())
            }
            AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
                val db = DailySatoriDatabase(driver)
                val stats = runBlocking { ImportService(db, driver, files).importFromZip(archive.path) }
                assertEquals(3, stats.bookViewpoints)
                val rows = BookViewpointRepository(db).getAllSync().sortedBy { it.id }
                assertEquals(listOf(ReadingArt.Notebook, ReadingArt.Cat, ReadingArt.Plum), readingArt(rows))
                assertEquals("""{"outline":"旧提纲"}""", rows[1].outline_json)
                assertEquals("{bad", rows[2].outline_json)
            }
        } finally {
            archive.delete()
        }
    }
}

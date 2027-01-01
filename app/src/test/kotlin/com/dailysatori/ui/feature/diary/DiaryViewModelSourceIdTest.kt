package com.dailysatori.ui.feature.diary

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.DiaryMonthSummaryRepository
import com.dailysatori.data.repository.DiaryAttachmentDraft
import com.dailysatori.data.repository.DiaryAttachmentKind
import com.dailysatori.data.repository.DiaryAttachmentRepository
import com.dailysatori.data.repository.DiaryRepository
import com.dailysatori.data.repository.DiaryThreadRepository
import com.dailysatori.data.repository.DiaryTagRepository
import com.dailysatori.data.ObservationTrackingDriver
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.diary.DiaryMonthSummaryService
import com.dailysatori.service.memory.MemoryExtractor
import com.dailysatori.service.security.SecretValueCipher
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import com.dailysatori.shared.db.Diary_record as Diary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DiaryViewModelSourceIdTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        kotlinx.coroutines.Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        kotlinx.coroutines.Dispatchers.resetMain()
    }

    @Test fun firstTimelineWindowDoesNotLoadOldRoots() = runBlocking {
        val fixture = diaryFixture()
        try {
            repeat(65) { fixture.diaryRepository.create("root $it") }
            val latest = fixture.diaryRepository.create("last")
            val page = withTimeout(5_000) { fixture.viewModel.state.first { s -> s.diaries.any { it.id == latest } } }
            assertEquals(50, page.diaries.size)
            withTimeout(5_000) { fixture.viewModel.state.first { it.monthCounts.values.sum() == 66L } }
            fixture.viewModel.loadMoreDiaries()
            val all = withTimeout(5_000) { fixture.viewModel.state.first { it.diaries.size == 66 } }
            assertEquals(66, all.diaries.distinctBy { it.id }.size)
            assertEquals(page.diaries, all.diaries.take(50))
            assertTrue(fixture.viewModel.editorAttachments(null).first().isEmpty())
        } finally { fixture.close() }
    }

    @Test
    fun captureCallbackReceivesOnlyTheSuccessfullyPersistedDiary() = runTest {
        val fixture = diaryFixture()
        try {
            val saved = CompletableDeferred<Diary>()
            fixture.viewModel.saveDiary(content = "manual product idea", onSaved = { saved.complete(it) })
            val diary = saved.await()
            assertEquals(1L, diary.id)
            assertEquals("manual product idea", diary.content)
            assertEquals(diary, fixture.diaryRepository.getById(diary.id))
        } finally { fixture.close() }
    }

    @Test
    fun captureCallbackIsNotDeliveredWhenPersistenceFails() = runTest {
        val fixture = diaryFixture()
        try {
            fixture.driver.execute(null, "CREATE TRIGGER fail_idea_capture BEFORE INSERT ON diary BEGIN SELECT RAISE(ABORT, 'save failed'); END", 0)
            var callbackCount = 0
            fixture.viewModel.saveDiary(content = "cannot persist", onSaved = { callbackCount++ })
            fixture.viewModel.state.first { it.error != null && !it.isSaving }
            assertEquals(0, callbackCount)
        } finally { fixture.close() }
    }

    @Test
    fun sharedCatalogCanonicalizesSelectionAndTracksUndoAndDeletion() = runBlocking {
        val fixture = diaryFixture(useTags = true)
        try {
            val model = fixture.viewModel
            val first = fixture.diaryRepository.create("work diary", tags = "work")
            val second = fixture.diaryRepository.create("other diary", tags = "hobby")
            val tags = requireNotNull(fixture.tags)
            suspend fun applyCatalog() {
                val catalog = withTimeout(5_000) { tags.observeCatalog().first() }
                model.updateTagCatalog(catalog.counts, catalog.vocabulary.aliases)
            }
            applyCatalog()
            assertEquals(listOf("hobby","work"), model.state.value.availableTags)
            model.filterByTag("work")
            tags.merge("work", "office")
            applyCatalog()
            assertEquals("office", model.state.value.selectedTag)
            withTimeout(5_000) { model.state.first { it.diaries.singleOrNull()?.id == first } }
            assertTrue(tags.undoMerge())
            applyCatalog()
            assertEquals(listOf("hobby","work"), model.state.value.availableTags)
            model.filterByTag("work")
            withTimeout(5_000) { model.state.first { it.diaries.singleOrNull()?.id == first } }
            fixture.diaryRepository.delete(second)
            applyCatalog()
            assertEquals(listOf("work"), model.state.value.availableTags)
        } finally { fixture.close() }
    }

    @Test
    fun tagFilteringAndSearchSwitchQueriesWithoutLeakingObservers() = runBlocking {
        val fixture = diaryFixture()
        try {
            val workId = fixture.diaryRepository.create("work diary", tags = "work")
            val homeId = fixture.diaryRepository.create("home diary", tags = "home")
            withTimeout(5_000) { fixture.viewModel.state.first { it.diaries.size == 2 } }

            fixture.viewModel.filterByTag("work")
            withTimeout(5_000) { fixture.viewModel.state.first { it.diaries.map { d -> d.id } == listOf(workId) } }
            fixture.viewModel.filterByTag("work")
            withTimeout(5_000) { fixture.viewModel.state.first { it.diaries.size == 2 } }

            fixture.viewModel.search("home")
            withTimeout(5_000) { fixture.viewModel.state.first { it.diaries.map { d -> d.id } == listOf(homeId) } }
            fixture.diaryRepository.update(homeId, "home updated", "home", null, null)
            withTimeout(5_000) { fixture.viewModel.state.first { it.diaries.singleOrNull()?.content == "home updated" } }
            fixture.viewModel.search("")
            withTimeout(5_000) { fixture.viewModel.state.first { it.diaries.size == 2 } }
        } finally {
            fixture.close()
        }
        assertEquals(0, fixture.driver.activeSubscriptions("diary"))
    }

    @Test
    fun newDiaryExtractsMemoryUsingItsPersistedId() = runTest {
        val fixture = diaryFixture()
        try {
            repeat(41) { fixture.diaryRepository.create(content = "existing diary $it") }

            assertEquals(42L, fixture.viewModel.saveDiaryAndGetId(content = "new diary"))

            assertEquals(listOf(RecordedExtraction("diary", 42L)), fixture.extractor.extractions)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun existingDiaryExtractsMemoryUsingItsExistingId() = runTest {
        val fixture = diaryFixture()
        try {
            val existingId = fixture.diaryRepository.create(content = "existing diary")

            val savedId = fixture.viewModel.saveDiaryAndGetId(content = "updated diary", existingId = existingId)
            assertEquals(existingId, savedId, fixture.viewModel.state.value.error)

            assertEquals(listOf(RecordedExtraction("diary", existingId)), fixture.extractor.extractions)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun failedDiarySaveDoesNotExtractMemory() = runTest {
        val fixture = diaryFixture()
        try {
            fixture.driver.execute(
                null,
                """
                    CREATE TRIGGER fail_diary_insert
                    BEFORE INSERT ON diary
                    WHEN NEW.content = 'cannot persist'
                    BEGIN
                        SELECT RAISE(ABORT, 'save failed');
                    END
                """.trimIndent(),
                0,
            )

            assertNull(fixture.viewModel.saveDiaryAndGetId(content = "cannot persist"))

            assertTrue(fixture.extractor.extractions.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun extractionFailureStillReturnsPersistedId() = runTest {
        // Each new ViewModel starts database observers while the first save runs on IO.
        repeat(64) { attempt ->
            val fixture = diaryFixture(extractorFailure = IllegalStateException("extraction failed"))
            try {
                assertEquals(1L, fixture.viewModel.saveDiaryAndGetId(content = "persisted diary"))
                assertEquals(1, fixture.diaryRepository.getAllSync().size, "Startup/save attempt $attempt")
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun cancellationFromExtractionIsRethrown() = runTest {
        val fixture = diaryFixture(extractorFailure = CancellationException("cancelled"))
        try {
            assertFailsWith<CancellationException> {
                fixture.viewModel.saveDiaryAndGetId(content = "cancelled diary")
            }
            assertEquals(1, fixture.diaryRepository.getAllSync().size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun diaryScreenDelegatesSavingToTheViewModelLifecycle() {
        val screenSource = File("src/main/kotlin/com/dailysatori/ui/feature/diary/DiaryScreen.kt").readText()
        val viewModelSource = File("src/main/kotlin/com/dailysatori/ui/feature/diary/DiaryViewModel.kt").readText()

        assertTrue(screenSource.contains("viewModel.saveDiary("))
        assertTrue(!screenSource.contains("rememberCoroutineScope"))
        assertTrue(!screenSource.contains("saveScope.launch"))
        assertTrue(viewModelSource.contains("fun saveDiary("))
        assertTrue(viewModelSource.contains("viewModelScope.launch(Dispatchers.IO)"))
        assertTrue(viewModelSource.contains("suspend fun saveDiaryAndGetId("))
    }

    @Test
    fun attachmentsStayReactiveAndFollowTheVisibleDiaryFilter() = runBlocking {
        val fixture = diaryFixture()
        try {
            val firstId = fixture.diaryRepository.create(content = "first diary")
            val secondId = fixture.diaryRepository.create(content = "second diary")
            fixture.attachmentRepository.create(
                firstId,
                DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/first.m4a"),
            )
            fixture.attachmentRepository.create(
                secondId,
                DiaryAttachmentDraft(DiaryAttachmentKind.image, "/second.jpg"),
            )

            val all = withTimeout(5_000) {
                fixture.viewModel.state.first {
                    it.attachmentsByDiary[firstId]?.singleOrNull()?.local_path == "/first.m4a" &&
                        it.attachmentsByDiary[secondId]?.singleOrNull()?.local_path == "/second.jpg"
                }
            }
            assertEquals("/first.m4a", all.attachmentsByDiary.getValue(firstId).single().local_path)
            assertEquals("/second.jpg", all.attachmentsByDiary.getValue(secondId).single().local_path)

            fixture.viewModel.search("first diary")
            val filtered = withTimeout(5_000) {
                fixture.viewModel.state.first {
                    it.diaries.map { diary -> diary.id } == listOf(firstId) &&
                        it.attachmentsByDiary.keys == setOf(firstId) &&
                        it.attachmentsByDiary[firstId]?.singleOrNull()?.local_path == "/first.m4a"
                }
            }
            assertEquals("/first.m4a", filtered.attachmentsByDiary.getValue(firstId).single().local_path)
        } finally {
            fixture.close()
        }
    }

    private fun diaryFixture(extractorFailure: Throwable? = null, useTags: Boolean = false): DiaryFixture {
        // A file-backed driver isolates connections by thread; IN_MEMORY shares one connection.
        val directory = Files.createTempDirectory("diary-source-id").toFile()
        val driver = ObservationTrackingDriver(JdbcSqliteDriver("jdbc:sqlite:${File(directory, "diary.db").absolutePath}"))
        val database = DailySatoriDatabase(driver)
        database.transaction { DailySatoriDatabase.Schema.create(driver) }
        val diaryRepository = DiaryRepository(database, driver)
        val attachmentRepository = DiaryAttachmentRepository(database, driver)
        val monthSummaryRepository = DiaryMonthSummaryRepository(database)
        val httpClient = HttpClient()
        val extractor = RecordingMemoryExtractor(extractorFailure)
        val threads = DiaryThreadRepository(database, driver)
        val tags = if (useTags) DiaryTagRepository(database, threads) else null
        val viewModel = DiaryViewModel(
            diaryRepo = diaryRepository,
            tagRepo = tags,
            memoryExtractor = extractor,
            monthSummaryRepo = monthSummaryRepository,
            monthSummaryService = DiaryMonthSummaryService(
                diaryRepo = diaryRepository,
                summaryRepo = monthSummaryRepository,
                aiConfigService = AiConfigService(
                    AIConfigRepository(database),
                ),
                aiService = AiService(httpClient),
                threads = threads,
            ),
            attachmentRepo = attachmentRepository,
        )
        return DiaryFixture(driver, diaryRepository, attachmentRepository, viewModel, extractor, httpClient, directory, tags)
    }

    private data class DiaryFixture(
        val driver: ObservationTrackingDriver,
        val diaryRepository: DiaryRepository,
        val attachmentRepository: DiaryAttachmentRepository,
        val viewModel: DiaryViewModel,
        val extractor: RecordingMemoryExtractor,
        val httpClient: HttpClient,
        val directory: File,
        val tags: DiaryTagRepository?,
    ) {
        fun close() {
            val scopeJob = viewModel.viewModelScope.coroutineContext[Job]
            ViewModelStore().run {
                put("test", viewModel)
                clear()
            }
            runBlocking { withTimeout(5_000) { scopeJob?.join() } }
            httpClient.close()
            driver.close()
            directory.deleteRecursively()
        }
    }

    private class RecordingMemoryExtractor(
        private val failure: Throwable? = null,
    ) : MemoryExtractor {
        val extractions = mutableListOf<RecordedExtraction>()

        override suspend fun extractAndSave(sourceType: String, sourceId: Long, title: String, content: String) {
            failure?.let { throw it }
            extractions += RecordedExtraction(sourceType, sourceId)
        }
    }

    private data class RecordedExtraction(
        val sourceType: String,
        val sourceId: Long,
    )

    private object PlainSecretCipher : SecretValueCipher {
        override fun encrypt(value: String): String = value

        override fun decrypt(value: String): String = value

        override fun isEncrypted(value: String): Boolean = false
    }
}

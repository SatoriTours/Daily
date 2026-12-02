package com.dailysatori.ui.feature.diary

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import android.util.AtomicFile
import com.dailysatori.platform.PlatformContext
import com.dailysatori.service.diary.DiaryPolishedTranscript
import com.dailysatori.service.diary.DiaryTagDraft
import com.dailysatori.service.security.SecretCipher
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Only edited fields shadow the saved record, so unrelated transcription/tag updates survive recovery. */
@Serializable
data class DiaryEditorDraft(
    val body: String? = null,
    val mood: String? = null,
    val images: List<String>? = null,
    val tags: DiaryTagDraft? = null,
    val polish: Map<Long, DiaryPolishedTranscript>? = null,
) {
    val dirty get() = body != null || mood != null || images != null || tags != null || polish != null
}

@Composable
internal fun DiaryDraftHost(
    key: String,
    onLoadFailed: () -> Unit,
    content: @Composable (DiaryEditorDraft?) -> Unit,
) = key(key) {
    val context = LocalContext.current.applicationContext
    var loaded by remember { mutableStateOf(false) }
    var restored by remember { mutableStateOf<DiaryEditorDraft?>(null) }
    LaunchedEffect(Unit) {
        try {
            restored = DiaryDraftFiles.load(context, key)
            loaded = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { onLoadFailed() }
    }
    if (loaded) content(restored)
}

/** Private, non-backed-up storage, outside the diary tables and the saved-instance Bundle.
 * Serialize disk operations and discard superseded snapshots before encoding long entries. */
internal object DiaryDraftFiles {
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val versions = mutableMapOf<String, Any>()

    private fun file(context: Context, key: String) = AtomicFile(File(context.noBackupFilesDir, "diary-draft-$key"))
    suspend fun load(context: Context, key: String): DiaryEditorDraft? = withContext(io) {
        val bytes = try { file(context, key).readFully() } catch (_: FileNotFoundException) { return@withContext null }
        Json.decodeFromString<DiaryEditorDraft>(SecretCipher(PlatformContext(context)).decrypt(bytes.decodeToString()))
    }

    fun update(context: Context, key: String, draft: DiaryEditorDraft?, onFailure: () -> Unit) {
        val version = Any()
        synchronized(versions) { versions[key] = version }
        scope.launch {
            if (synchronized(versions) { versions[key] !== version }) return@launch
            try {
                val file = file(context, key)
                if (draft == null) file.delete() else {
                    val encoded = SecretCipher(PlatformContext(context)).encrypt(Json.encodeToString(draft))
                    val out = file.startWrite()
                    try { out.write(encoded.encodeToByteArray()); file.finishWrite(out) }
                    catch (failure: Exception) { file.failWrite(out); throw failure }
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { onFailure() }
            } finally {
                synchronized(versions) { if (versions[key] === version) versions.remove(key) }
            }
        }
    }
}

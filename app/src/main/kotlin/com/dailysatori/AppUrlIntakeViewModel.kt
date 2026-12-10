package com.dailysatori

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.core.service.ClipboardMonitorService
import com.dailysatori.core.worker.ArticleProcessingScheduler
import com.dailysatori.data.repository.ArticleIntakeMatch
import com.dailysatori.data.repository.ArticleRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/** A shared or pasted link that a local record already owns. */
data class IntakeDuplicate(val url: String, val match: ArticleIntakeMatch)

data class AppUrlIntakeState(
    val clipboardUrl: String? = null,
    val duplicate: IntakeDuplicate? = null,
    val queuedUrl: String? = null,
    val isSavingUrl: Boolean = false,
    val saveMessage: String? = null,
    val openArticleId: Long? = null,
)

class AppUrlIntakeViewModel(
    private val articleRepo: ArticleRepository,
    private val clipboardMonitorService: ClipboardMonitorService,
    private val articleProcessingScheduler: ArticleProcessingScheduler,
) : ViewModel() {
    private val clipboardPromptState = ClipboardUrlPromptState()
    private val clipboardCheckGate = ClipboardCheckGate()
    private var clipboardCheckJob: Job? = null
    private val _state = MutableStateFlow(AppUrlIntakeState())
    val state: StateFlow<AppUrlIntakeState> = _state.asStateFlow()

    fun handleSharedText(text: String?) {
        val url = extractFirstUrl(text) ?: return
        clipboardCheckGate.suppressNextCheck()
        clipboardCheckJob?.cancel()
        viewModelScope.launch { resolveIncoming(url) }
    }

    fun checkClipboard() {
        if (!clipboardCheckGate.shouldCheck()) return
        val url = clipboardMonitorService.checkClipboard() ?: return
        if (!clipboardPromptState.shouldPrompt(url)) return
        clipboardCheckJob?.cancel()
        clipboardCheckJob = viewModelScope.launch {
            val existing = withContext(Dispatchers.IO) { articleRepo.findIntakeMatch(url) }
            when {
                existing != null && !shouldRetryExistingSharedArticle(existing.status) -> {
                    clipboardPromptState.markHandled(url)
                    clipboardMonitorService.markProcessed(url)
                    _state.update { it.copy(duplicate = IntakeDuplicate(url, existing), clipboardUrl = null) }
                }
                existing != null -> _state.update { it.copy(clipboardUrl = url, duplicate = null) }
                articleProcessingScheduler.isSavePending(url) ->
                    _state.update { it.copy(queuedUrl = url, clipboardUrl = null, duplicate = null) }
                else -> _state.update { it.copy(clipboardUrl = url, duplicate = null) }
            }
        }
    }

    fun confirmClipboardUrl() {
        val url = _state.value.clipboardUrl ?: return
        if (_state.value.isSavingUrl) return
        _state.update { it.copy(isSavingUrl = true, saveMessage = null) }
        viewModelScope.launch { saveUrl(url) }
    }

    fun dismissClipboardUrl() {
        _state.value.clipboardUrl?.let {
            clipboardPromptState.markHandled(it)
            clipboardMonitorService.markProcessed(it)
        }
        _state.update { it.copy(clipboardUrl = null) }
    }

    /** Reuses the existing record: the original source data is kept and no page is fetched again. */
    fun saveDuplicateToMyArticles() {
        val duplicate = _state.value.duplicate ?: return
        if (_state.value.isSavingUrl) return
        _state.update { it.copy(isSavingUrl = true, saveMessage = null) }
        viewModelScope.launch {
            try {
                val adopted = withContext(Dispatchers.IO) { articleRepo.adoptIntakeIntoMyArticles(duplicate.url) }
                if (adopted == null) {
                    _state.update { it.copy(duplicate = null, saveMessage = "保存未完成，请重试") }
                } else {
                    if (!adopted.hasBody && !adopted.isProcessing) {
                        withContext(Dispatchers.IO) { articleProcessingScheduler.enqueueRetrySave(duplicate.url) }
                    }
                    clipboardPromptState.markHandled(duplicate.url)
                    clipboardMonitorService.markProcessed(duplicate.url)
                    _state.update { it.copy(duplicate = null,
                        saveMessage = savedToMyArticlesMessage(adopted), openArticleId = adopted.id) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _state.update { it.copy(duplicate = null, saveMessage = "保存未完成，请重试") }
            } finally {
                _state.update { it.copy(isSavingUrl = false) }
            }
        }
    }

    fun openDuplicateArticle() {
        val id = _state.value.duplicate?.match?.id ?: return
        _state.update { it.copy(duplicate = null, openArticleId = id) }
    }

    fun dismissDuplicate() {
        _state.update { it.copy(duplicate = null, queuedUrl = null) }
    }

    fun consumeOpenArticle() {
        _state.update { it.copy(openArticleId = null) }
    }

    fun dismissSaveMessage() {
        _state.update { it.copy(saveMessage = null) }
    }

    private suspend fun resolveIncoming(url: String) {
        if (articleProcessingScheduler.isSavePending(url)) {
            // An interrupted save is resumed instead of being reported as a finished duplicate.
            val existing = withContext(Dispatchers.IO) { articleRepo.findIntakeMatch(url) }
            if (existing == null || shouldRetryExistingSharedArticle(existing.status)) {
                _state.update { it.copy(queuedUrl = url, duplicate = null, clipboardUrl = null) }
                return
            }
            _state.update { it.copy(duplicate = IntakeDuplicate(url, existing), queuedUrl = null, clipboardUrl = null) }
            return
        }
        val existing = withContext(Dispatchers.IO) { articleRepo.findIntakeMatch(url) }
        if (existing == null) {
            saveUrl(url)
        } else if (shouldRetryExistingSharedArticle(existing.status)) {
            saveUrl(url)
        } else {
            clipboardPromptState.markHandled(url)
            clipboardMonitorService.markProcessed(url)
            _state.update { it.copy(duplicate = IntakeDuplicate(url, existing), clipboardUrl = null) }
        }
    }

    private suspend fun saveUrl(url: String) {
        _state.update { it.copy(isSavingUrl = true) }
        try {
            withContext(Dispatchers.IO) { articleProcessingScheduler.enqueueSave(url) }
            clipboardPromptState.markHandled(url)
            clipboardMonitorService.markProcessed(url)
            _state.update { it.copy(clipboardUrl = null, duplicate = null, queuedUrl = null,
                saveMessage = "文章已保存，正在后台整理") }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            _state.update { it.copy(saveMessage = "保存未完成，请重试") }
        } finally {
            _state.update { it.copy(isSavingUrl = false) }
        }
    }
}

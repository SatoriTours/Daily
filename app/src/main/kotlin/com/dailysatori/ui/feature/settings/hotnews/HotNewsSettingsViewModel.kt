package com.dailysatori.ui.feature.settings.hotnews

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.service.hotnews.*
import com.dailysatori.service.i18n.I18nService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HotNewsSettingsState(
    val preferences: HotNewsSourcePreferences = HotNewsSourcePreferences(),
    val saving: Boolean = false,
    val testing: HotNewsPlatform? = null,
    val message: String? = null,
    val editor: HotNewsPlatform? = null,
    val feedUrlDraft: String = "",
    /** The name the user chose for this source; a blank one falls back to the platform name. */
    val nameDraft: String = "",
    /** RSS feed or the platform's own public ranking; only a platform that really has one offers it. */
    val modeDraft: String = HOT_NEWS_MODE_RSS,
    val editorError: String? = null,
    /** Opened from the add entry: saving must leave the platform enabled, not merely stored. */
    val enableOnSave: Boolean = false,
)

class HotNewsSettingsViewModel(
    private val service: HotNewsService,
    private val client: HotNewsClient,
    private val i18n: I18nService,
) : ViewModel() {
    private val mutableState = MutableStateFlow(HotNewsSettingsState(preferences = service.preferences.value))
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch { service.preferences.collect { prefs -> mutableState.update { it.copy(preferences = prefs) } } }
    }

    fun setEnabled(platform: HotNewsPlatform, enabled: Boolean) {
        val current = service.preferences.value.source(platform)
        save(platform, enabled, current.feedUrl, current.name, current.mode, closeEditor = false)
    }

    fun edit(platform: HotNewsPlatform) {
        mutableState.update {
            val current = it.preferences.source(platform)
            // A platform that was never set up is being configured, not merely inspected: saving its
            // first address or official entry also enables it, exactly like the add entry.
            it.copy(
                editor = platform,
                feedUrlDraft = current.feedUrl,
                nameDraft = current.name,
                modeDraft = if (current.usesOfficialRanking(platform)) HOT_NEWS_MODE_OFFICIAL else HOT_NEWS_MODE_RSS,
                editorError = null,
                enableOnSave = current.feedUrl.isBlank() && !current.usesOfficialRanking(platform),
            )
        }
    }

    /** Adding an unused platform: the same editor, but saving a working source also enables it. */
    fun add(platform: HotNewsPlatform, official: Boolean = false) {
        mutableState.update {
            it.copy(
                editor = platform,
                feedUrlDraft = it.preferences.source(platform).feedUrl,
                nameDraft = it.preferences.source(platform).name,
                modeDraft = if (official && platform.supportsOfficialRanking) HOT_NEWS_MODE_OFFICIAL else HOT_NEWS_MODE_RSS,
                editorError = null,
                enableOnSave = true,
            )
        }
    }

    fun updateFeedUrl(value: String) { mutableState.update { it.copy(feedUrlDraft = value, editorError = null) } }

    fun updateName(value: String) { mutableState.update { it.copy(nameDraft = value, editorError = null) } }

    /** Only modes the platform really supports are accepted; the choice is never rewritten silently. */
    fun updateMode(value: String) {
        val platform = state.value.editor ?: return
        if (value == HOT_NEWS_MODE_OFFICIAL && !platform.supportsOfficialRanking) return
        mutableState.update { it.copy(modeDraft = value, editorError = null) }
    }
    fun closeEditor() {
        if (!state.value.saving) mutableState.update { it.copy(editor = null, feedUrlDraft = "", editorError = null, enableOnSave = false) }
    }

    fun saveFeedUrl() {
        val platform = state.value.editor ?: return
        val official = state.value.modeDraft == HOT_NEWS_MODE_OFFICIAL && platform.supportsOfficialRanking
        // A stored address survives a mode switch: official mode simply does not read it, and switching
        // back restores it exactly as it was.
        val url = if (state.value.feedUrlDraft.isBlank()) {
            ""
        } else try {
            normalizeNewsFeedUrl(state.value.feedUrlDraft)
        } catch (_: IllegalArgumentException) {
            if (!official) {
                mutableState.update { it.copy(editorError = i18n.t("news_sources.invalid_url")) }
                return
            }
            ""
        }
        val enabled = state.value.enableOnSave || service.preferences.value.source(platform).enabled
        save(platform, enabled, url, state.value.nameDraft, if (official) HOT_NEWS_MODE_OFFICIAL else HOT_NEWS_MODE_RSS,
            closeEditor = true)
    }

    private fun save(
        platform: HotNewsPlatform,
        enabled: Boolean,
        url: String,
        name: String,
        mode: String,
        closeEditor: Boolean,
    ) {
        if (state.value.saving) return
        mutableState.update { it.copy(saving = true, message = null, editorError = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Nothing is stored before the chosen way of reading really answers with entries: an
                // empty page, an HTML answer or a network failure leaves the stored configuration alone.
                val official = mode == HOT_NEWS_MODE_OFFICIAL && platform.supportsOfficialRanking
                if (enabled && !official && url.isBlank()) {
                    val message = i18n.t("news_sources.feed_required")
                    mutableState.update { if (closeEditor) it.copy(saving = false, editorError = message) else it.copy(saving = false, message = message) }
                    return@launch
                }
                // A disabled source may still be switched: the new way of reading is proven before it is
                // stored, so a broken official switch never replaces a working feed.
                val stored = service.preferences.value.source(platform)
                val storedOfficial = stored.usesOfficialRanking(platform)
                val modeChanged = storedOfficial != official
                if (enabled || modeChanged) {
                    val readable = runCatching {
                        if (official) client.fetchOfficial(platform) else client.fetch(platform, url)
                    }.getOrNull()
                    if (readable.isNullOrEmpty()) {
                        val message = i18n.t("news_sources.test_failed")
                        mutableState.update { if (closeEditor) it.copy(saving = false, editorError = message) else it.copy(saving = false, message = message) }
                        return@launch
                    }
                }
                service.configure(platform, enabled, url, name, mode)
                if (closeEditor) mutableState.update {
                    it.copy(editor = null, feedUrlDraft = "", nameDraft = "", enableOnSave = false)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                val message = i18n.t("news_sources.save_failed")
                mutableState.update { if (closeEditor) it.copy(editorError = message) else it.copy(message = message) }
            } finally { mutableState.update { it.copy(saving = false) } }
        }
    }

    fun test(platform: HotNewsPlatform) {
        if (state.value.testing != null || state.value.saving) return
        val config = service.preferences.value.source(platform)
        val official = config.usesOfficialRanking(platform)
        if (!official && config.feedUrl.isBlank()) {
            mutableState.update { it.copy(message = i18n.t("news_sources.feed_required")) }
            return
        }
        mutableState.update { it.copy(testing = platform, message = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val count = if (official) client.fetchOfficial(platform).size else client.fetch(platform, config.feedUrl).size
                mutableState.update { it.copy(message = i18n.t("news_sources.test_success", platform.displayName, count)) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutableState.update { it.copy(message = i18n.t("news_sources.test_failed")) }
            } finally { mutableState.update { it.copy(testing = null) } }
        }
    }
}

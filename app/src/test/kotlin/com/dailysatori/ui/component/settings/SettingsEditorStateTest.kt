package com.dailysatori.ui.component.settings

import com.dailysatori.config.findProvider
import com.dailysatori.service.diary.speechSettingsProviders
import com.dailysatori.ui.feature.aiconfig.AiConfigDraft
import com.dailysatori.ui.feature.aiconfig.AiConfigEditState
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsDraft
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsEditorState
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsSettingsState
import com.dailysatori.ui.feature.settings.speech.SpeechSettingsState
import kotlin.test.*

class SettingsEditorStateTest {
    @Test fun speechOnlyPromptsForChangesAfterLoadingAndDisablesSavingUnchangedValues() {
        val config = speechSettingsProviders.first().newConfig().copy(apiKey = "saved-key")
        val saved = SpeechSettingsState(config = config, savedConfig = config, loaded = true)
        assertFalse(saved.hasChanges)
        assertFalse(saved.canSave)
        val edited = saved.copy(config = config.copy(apiKey = "new-key"))
        assertTrue(edited.hasChanges)
        assertTrue(edited.canSave)
        assertFalse(edited.copy(saving = true).canSave)
        assertFalse(edited.copy(config = config).hasChanges)
    }

    @Test fun textChangesTrackModelAddressAndCredentials() {
        val provider = requireNotNull(findProvider("openai"))
        val saved = AiConfigEditState(selectedProvider = provider, customModelName = "model",
            apiToken = "saved-key", savedDraft = AiConfigDraft(provider.id, "model", "saved-key", ""))
        assertFalse(saved.hasChanges)
        assertFalse(saved.copy(message = "tested").hasChanges)
        assertTrue(saved.copy(apiToken = "new-key").hasChanges)
        assertTrue(saved.copy(apiAddress = "https://example.org/v1").hasChanges)
        assertTrue(saved.copy(customModelName = "other-model").hasChanges)
        assertFalse(AiConfigEditState().hasChanges)
    }

    @Test fun remoteNewsChecksAllEditableFieldsAndBlocksActionsDuringWork() {
        val saved = RemoteNewsSettingsState(editor = RemoteNewsEditorState(
            isEditing = true,
            name = "Source",
            baseUrl = "https://example.com",
            legacyApiToken = "saved-key",
            savedDraft = RemoteNewsDraft("Source", "https://example.com", true),
        ))
        assertFalse(saved.editor.hasChanges)
        assertTrue(saved.copy(editor = saved.editor.copy(name = "New source")).editor.hasChanges)
        assertTrue(saved.copy(editor = saved.editor.copy(baseUrl = "https://other.example.com")).editor.hasChanges)
        // The legacy token is kept for private feeds but is no longer an editable form field.
        assertFalse(saved.copy(editor = saved.editor.copy(legacyApiToken = "new-key")).editor.hasChanges)
        assertTrue(saved.copy(editor = saved.editor.copy(enabled = false)).editor.hasChanges)
        assertFalse(saved.copy(editor = saved.editor.copy(isEditing = false, name = "New source")).editor.hasChanges)
        val scenarios = listOf(
            Triple(false, false, false) to false,
            Triple(true, false, false) to true,
            Triple(false, true, false) to true,
            Triple(false, false, true) to true,
            Triple(true, true, false) to true,
            Triple(true, false, true) to true,
            Triple(false, true, true) to true,
            Triple(true, true, true) to true,
        )
        scenarios.forEach { (flags, expectedBusy) ->
            assertEquals(expectedBusy, saved.copy(editor = saved.editor.copy(
                isSaving = flags.first,
                isTesting = flags.second,
                isDeleting = flags.third,
            )).editor.busy, "saving/testing/deleting=$flags")
        }
    }
}

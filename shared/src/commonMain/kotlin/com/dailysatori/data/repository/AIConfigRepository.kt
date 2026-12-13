package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.dailysatori.config.SettingKeys
import com.dailysatori.service.diary.legacySpeechConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.dailysatori.service.ai.AiPurpose
import com.dailysatori.service.ai.canDeleteAiConfig
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class AIConfigRepository(
    private val db: DailySatoriDatabase,
) {
    private val q get() = db.dailySatoriQueries

    fun getAll(): Flow<List<Ai_config>> =
        q.selectAllAiConfigs().asFlow().mapToList(Dispatchers.IO)

    fun getById(id: Long) = q.selectAiConfigById(id).executeAsOneOrNull()

    fun getDefault() = q.selectDefaultAiConfig().executeAsOneOrNull()

    // Persisted assignments remain available for older backups, never for runtime routing.
    @Suppress("UNUSED_PARAMETER")
    fun getForPurpose(purpose: AiPurpose): Ai_config? = getDefault()

    internal fun legacySpeech() = legacySpeechConfig(SettingRepository(db), getAllSync())

    fun saveText(provider: String, address: String, token: String, model: String) = db.transaction {
        val settings = SettingRepository(db)
        // Resolve pre-split credentials against the OLD rows only, even on the first text save.
        if (settings.get(SettingKeys.speechConfig) == null && !settings.get(SettingKeys.speechModel).isNullOrBlank()) {
            val snapshot = legacySpeech()
            if (snapshot != null) settings.upsert(SettingKeys.speechConfig, Json.encodeToString(snapshot))
            else settings.upsert(SettingKeys.speechLegacyUnresolved, "1")
        }
        insert(provider, address, token, model, isDefault = 1)
    }

    fun getPurposeAssignments(): Map<AiPurpose, Long> {
        val validIds = q.selectAllAiConfigs().executeAsList().map { it.id }.toSet()
        return AiPurpose.entries.mapNotNull { purpose ->
            assignedConfigId(purpose)?.takeIf { it in validIds }?.let { purpose to it }
        }.toMap()
    }

    fun setPurposeConfig(purpose: AiPurpose, configId: Long?) = db.transaction {
        val settings = SettingRepository(db)
        if (configId == null) settings.delete(purpose.settingKey())
        else {
            require(q.selectAiConfigById(configId).executeAsOneOrNull() != null) { "AI configuration no longer exists" }
            settings.upsert(purpose.settingKey(), configId.toString())
        }
    }

    private fun assignedConfigId(purpose: AiPurpose): Long? =
        SettingRepository(db).get(purpose.settingKey())?.toLongOrNull()

    private fun AiPurpose.settingKey() = "ai.purpose.$id.config_id"

    fun getAllSync(): List<Ai_config> = q.selectAllAiConfigs().executeAsList()

    fun insert(
        provider: String,
        apiAddress: String,
        apiToken: String,
        modelName: String,
        isDefault: Long = 0,
    ) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        if (isDefault == 1L) q.clearDefaultAiConfig()
        q.insertAiConfig(provider, apiAddress, apiToken, modelName, isDefault, now, now)
    }

    fun update(
        id: Long,
        provider: String,
        apiAddress: String,
        apiToken: String,
        modelName: String,
        isDefault: Long,
    ) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        if (isDefault == 1L) q.clearDefaultAiConfig()
        q.updateAiConfig(provider, apiAddress, apiToken, modelName, isDefault, now, id)
    }

    fun delete(id: Long) {
        val config = getById(id) ?: return
        if (!canDeleteAiConfig(config.is_default)) return
        db.transaction {
            AiPurpose.entries.filter { assignedConfigId(it) == id }.forEach { purpose ->
                SettingRepository(db).delete(purpose.settingKey())
            }
            q.deleteAiConfig(id)
        }
    }


}

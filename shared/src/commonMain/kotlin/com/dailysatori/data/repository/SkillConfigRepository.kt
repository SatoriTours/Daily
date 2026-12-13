package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.dailysatori.service.skill.BuiltInSkillTemplates
import com.dailysatori.service.skill.canDeleteSkill
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.Skill_config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

interface SkillConfigDataSource {
    fun getAll(): Flow<List<Skill_config>>
    fun getById(id: Long): Skill_config?
    fun insertSkill(
        name: String,
        description: String,
        gatewayUrl: String,
        apiToken: String,
        skillVersion: String,
        enabled: Long,
        builtin: Long,
        provider: String,
        templateId: String,
        toolSchemaJson: String,
    )

    fun updateSkill(
        id: Long,
        name: String,
        description: String,
        gatewayUrl: String,
        apiToken: String,
        skillVersion: String,
        enabled: Long,
        provider: String,
        templateId: String,
        toolSchemaJson: String,
    )

    fun deleteSkill(id: Long)
}

class SkillConfigRepository(private val db: DailySatoriDatabase) : SkillConfigDataSource {

    private val q get() = db.dailySatoriQueries

    override fun getAll(): Flow<List<Skill_config>> =
        q.selectAllSkillConfigs().asFlow().mapToList(Dispatchers.IO)
            .map { skills -> skills.filterNot { it.retired } }

    override fun getById(id: Long): Skill_config? = q.selectSkillConfigById(id).executeAsOneOrNull()?.takeUnless { it.retired }

    fun getByTemplateId(templateId: String): Skill_config? =
        q.selectSkillConfigByTemplateId(templateId).executeAsOneOrNull()?.takeUnless { it.retired }

    fun getBuiltInByTemplateId(templateId: String): Skill_config? =
        q.selectBuiltInSkillConfigByTemplateId(templateId).executeAsOneOrNull()?.takeUnless { it.retired }

    fun getEnabled(): List<Skill_config> = q.selectEnabledSkillConfigs().executeAsList().filterNot { it.retired }

    fun insert(
        name: String,
        description: String,
        gatewayUrl: String,
        apiToken: String,
        skillVersion: String,
        enabled: Long,
        builtin: Long = 0,
        provider: String = "",
        templateId: String = "",
        toolSchemaJson: String = "",
    ) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.insertSkillConfig(
            name, description, gatewayUrl, apiToken, skillVersion, enabled,
            builtin, provider, templateId, toolSchemaJson, now, now,
        )
    }

    override fun insertSkill(
        name: String,
        description: String,
        gatewayUrl: String,
        apiToken: String,
        skillVersion: String,
        enabled: Long,
        builtin: Long,
        provider: String,
        templateId: String,
        toolSchemaJson: String,
    ) = insert(
        name, description, gatewayUrl, apiToken, skillVersion,
        enabled, builtin, provider, templateId, toolSchemaJson,
    )

    fun update(
        id: Long,
        name: String,
        description: String,
        gatewayUrl: String,
        apiToken: String,
        skillVersion: String,
        enabled: Long,
        provider: String,
        templateId: String,
        toolSchemaJson: String,
    ) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateSkillConfig(
            name, description, gatewayUrl, apiToken, skillVersion,
            enabled, provider, templateId, toolSchemaJson, now, id,
        )
    }

    override fun updateSkill(
        id: Long,
        name: String,
        description: String,
        gatewayUrl: String,
        apiToken: String,
        skillVersion: String,
        enabled: Long,
        provider: String,
        templateId: String,
        toolSchemaJson: String,
    ) = update(
        id, name, description, gatewayUrl, apiToken,
        skillVersion, enabled, provider, templateId, toolSchemaJson,
    )

    fun delete(id: Long) {
        val skill = getById(id) ?: return
        if (canDeleteSkill(skill.builtin)) q.deleteSkillConfig(id)
    }

    override fun deleteSkill(id: Long) = delete(id)
}

// Keep migrated credentials in storage, never expose this row as a callable custom skill.
private val Skill_config.retired: Boolean
    get() = builtin == 1L && template_id == BuiltInSkillTemplates.weRead

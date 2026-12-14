package com.dailysatori.service.assistant.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.serialization.json.*

/** Only trusted host code reads credential values, solely to irreversibly remove them from model data. */
internal class AssistantCredentialRedactor(private val driver: SqlDriver) {
    fun snapshot(): (String) -> String = scrubber(credentials())

    fun stream(): AssistantStreamRedactor {
        val secrets = credentials()
        return AssistantStreamRedactor(scrubber(secrets), secrets.maxOfOrNull(String::length) ?: 0)
    }

    private fun credentials(): List<String> {
        val secrets = linkedSetOf<String>()
        driver.executeQuery(null, CREDENTIALS, { cursor ->
            while (cursor.next().value) {
                val value = cursor.getString(1)?.takeIf(String::isNotBlank) ?: continue
                when (cursor.getLong(0)) {
                    0L -> secrets += value
                    1L -> collectJson(value, secrets, false)
                    else -> {
                        val key = cursor.getString(2).orEmpty()
                        if (sensitive(key)) {
                            if (value.startsWith("{") || value.startsWith("[")) collectJson(value, secrets, false)
                            else secrets += value
                        } else if (key.contains("speech", true)) collectJson(value, secrets, false)
                    }
                }
            }
            QueryResult.Value(Unit)
        }, 0).value
        return secrets.filter(String::isNotEmpty).sortedByDescending(String::length)
    }

    private fun scrubber(ordered: List<String>): (String) -> String = { text ->
        val withoutKnown = ordered.fold(text) { result, secret -> result.replace(secret, "[已隐藏凭据]") }
        redactPatterns(withoutKnown)
    }

    private fun collectJson(value: String, secrets: MutableSet<String>, inherited: Boolean) {
        val parsed = runCatching { Json.parseToJsonElement(value) }.getOrNull() ?: return
        fun visit(node: JsonElement, secret: Boolean) {
            when (node) {
                is JsonObject -> node.forEach { (key, child) -> visit(child, secret || sensitive(key)) }
                is JsonArray -> node.forEach { visit(it, secret) }
                is JsonPrimitive -> if (secret && node.isString && node.content.isNotBlank()) secrets += node.content
            }
        }
        visit(parsed, inherited)
    }

    private fun sensitive(key: String): Boolean {
        val normalized = key.lowercase().filter(Char::isLetterOrDigit)
        return listOf("token", "secret", "password", "passwd", "apikey", "authorization", "cookie", "credential", "privatekey")
            .any(normalized::contains) || normalized in setOf("auth", "key", "bearer", "sessionid")
    }

    private fun redactPatterns(text: String): String {
        var result = URL.replace(text) { match ->
            // Opaque query strings/fragments are not safe projections, even for unknown parameter names.
            match.value.substringBefore('?').substringBefore('#')
                .replace(USER_INFO, "[已隐藏凭据]@")
        }
        result = TOKEN
            .replace(result, "[已隐藏凭据]")
        return result
    }

    // A single statement gives one coherent view, never reused across authorization checks.
    private companion object {
        const val CREDENTIALS = """SELECT 0,api_token,NULL FROM ai_config
            UNION ALL SELECT 0,api_key,NULL FROM mcp_server
            UNION ALL SELECT 0,api_token,NULL FROM skill_config
            UNION ALL SELECT 0,api_token,NULL FROM remote_news_source
            UNION ALL SELECT 1,auth_json,NULL FROM external_favorite_source
            UNION ALL SELECT 1,config_json,NULL FROM mcp_server
            UNION ALL SELECT 2,value,key FROM setting"""
        val URL = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
        val USER_INFO = Regex("(?<=://)[^/]*@")
        val TOKEN = Regex("(?i)\\b(?:bearer|authorization|cookie|api[_-]?key|access[_-]?token|refresh[_-]?token|password|secret)\\s*[:=]?\\s*[^\\s,;]+")
    }
}

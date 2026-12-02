package com.dailysatori.service.i18n

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import com.dailysatori.data.repository.SettingRepository

class I18nService(private val settingRepo: SettingRepository) {
    private val translations = mutableMapOf<String, Map<String, Any>>()
    private var currentLang: String = "zh"
    private var load: ((String) -> Unit)? = null
    private var retryOnLookup = false

    @Synchronized fun init(lang: String? = null) {
        currentLang = lang ?: settingRepo.get("app_language") ?: "zh"
        prepareSelectedLanguage()
    }

    @Synchronized fun installTranslationLoader(
        onFailure: (String, Exception) -> Unit,
        readAsset: (String) -> String,
    ) {
        load = { lang ->
            try {
                try {
                    loadTranslationBundle(lang, readAsset("$lang.txt"))
                } catch (_: Exception) {
                    loadTranslation(lang, readAsset("$lang.yaml"))
                }
            } catch (failure: Exception) {
                onFailure(lang, failure)
            }
        }
        prepareSelectedLanguage()
    }

    private fun prepareSelectedLanguage() {
        retryOnLookup = load != null && !ensureLoaded(currentLang)
    }

    private fun ensureLoaded(lang: String): Boolean {
        if (lang !in translations && (lang == "zh" || lang == "en")) load?.invoke(lang)
        return lang in translations
    }

    /** Loading another resource must not change the selected language. */
    /** Startup path: the bundle was flattened when the app was built, so no YAML parsing runs. */
    @Synchronized fun loadTranslationBundle(lang: String, bundle: String) {
        translations[lang] = I18nFlatBundle.decode(bundle)
    }

    @Synchronized fun loadTranslation(lang: String, yamlContent: String) {
        val parsed = I18nTranslationParser.parse(yamlContent) ?: yamlNodeToMap(Yaml.default.parseToYamlNode(yamlContent))
        require(parsed.isNotEmpty()) { "Empty translation resource" }
        translations[lang] = parsed
    }

    @Synchronized fun t(key: String, defaultValue: String? = null): String {
        // One retry after startup, not one retry per missing key or composition.
        if (retryOnLookup) {
            retryOnLookup = false
            ensureLoaded(currentLang)
        }
        return lookup(translations[currentLang].orEmpty(), key) ?: defaultValue ?: key
    }

    fun t(key: String, vararg args: Any?): String {
        val template = t(key)
        return template.format(*args)
    }

    @Synchronized fun setLanguage(lang: String): Boolean {
        if (!ensureLoaded(lang)) return false
        settingRepo.upsert("app_language", lang)
        currentLang = lang
        retryOnLookup = false
        return true
    }

    @Synchronized fun getCurrentLanguage(): String = currentLang

    private fun lookup(map: Map<String, Any>, key: String): String? {
        val parts = key.split(".")
        var current: Any? = map
        for (part in parts) {
            when (current) {
                is Map<*, *> -> current = current[part]
                else -> return null
            }
        }
        return current as? String
    }

    private fun yamlNodeToMap(node: YamlNode): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        if (node is YamlMap) {
            for ((key, value) in node.entries) {
                result[key.content] = yamlValueToAny(value)
            }
        }
        return result
    }

    private fun yamlValueToAny(node: YamlNode): Any = when (node) {
        is YamlMap -> {
            val map = mutableMapOf<String, Any>()
            for ((key, value) in node.entries) {
                map[key.content] = yamlValueToAny(value)
            }
            map
        }
        is YamlScalar -> node.content
        else -> node.toString()
    }
}

fun String.t(vararg args: Any?): String = this

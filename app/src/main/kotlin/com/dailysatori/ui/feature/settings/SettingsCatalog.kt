package com.dailysatori.ui.feature.settings

internal enum class SettingsPage {
    MAIN, AI_CONFIG, AI_PURPOSE, SPEECH, DIARY_TAGS, MCP_SERVER, PLUGIN_CENTER,
    BACKUP_SETTINGS, BACKUP_RESTORE, SKILLS, DIAGNOSTICS,
    REMINDERS, SMS_REMINDERS, PHONE_ASSISTANT, BOOKKEEPING, AUTHORIZATION,
    CONTENT_SOURCES, HOT_NEWS, REMOTE_NEWS, EXTERNAL_FAVORITES, PRIVACY, WEB_SERVICE, UPDATES,
}

internal data class SettingsDestination(val page: SettingsPage, val section: String? = null)

/**
 * The in-page stack of the settings host. A page opened from another child page belongs to that page:
 * a platform opened from content sources returns there, while a top-level shortcut (hot news from the
 * home page) keeps the fixed parent. Switching inside one tab group is not nesting.
 */
internal data class SettingsPageState(
    val page: SettingsPage = SettingsPage.MAIN,
    val section: String? = null,
    val openedFrom: SettingsPage? = null,
) {
    fun open(page: SettingsPage, section: String? = null): SettingsPageState {
        val nested = this.page != SettingsPage.MAIN &&
            this.page != page &&
            (page.groupPages().isEmpty() || this.page.groupPages() != page.groupPages())
        return SettingsPageState(
            page = page,
            section = section,
            openedFrom = if (nested) this.page else null,
        )
    }

    /** Leaving a page returns to its opener, or to its fixed parent when it never had one. */
    fun back(): SettingsPageState = SettingsPageState(page = openedFrom ?: page.parent())
}

internal enum class SettingsAction { CHECK_UPDATE, EXPORT_LOGS }

internal data class SettingsEntry(
    val group: String,
    val title: String,
    val description: String,
    val destination: SettingsDestination,
    val keywords: String = "",
    val action: SettingsAction? = null,
)

private fun entry(group: String, title: String, page: SettingsPage, keywords: String = "", section: String? = null) =
    SettingsEntry("settings_design.$group", "settings_design.$title", "settings_design.${title}_hint",
        SettingsDestination(page, section), keywords)

private fun action(group: String, title: String, page: SettingsPage, action: SettingsAction, keywords: String = "") =
    SettingsEntry("settings_design.$group", "settings_design.$title", "settings_design.${title}_hint",
        SettingsDestination(page), keywords, action)

internal val settingsHomeEntries = listOf(
    entry("daily", "reminders", SettingsPage.REMINDERS, "提醒 通知 声音 振动 勿扰 reminder notification sound vibration quiet"),
    entry("daily", "auth", SettingsPage.AUTHORIZATION, "授权管理 授权 目的 短信 通知 来源 权限 authorization permission sms notification sources"),
    entry("daily", "tags", SettingsPage.DIARY_TAGS, "日记 标签 同义词 diary tags synonyms"),
    entry("capabilities", "models", SettingsPage.AI_CONFIG, "模型 AI 默认 服务商 API Key model provider default"),
    entry("capabilities", "skills", SettingsPage.SKILLS, "提示词 技能 插件 prompt skills plugins"),
    entry("capabilities", "tools", SettingsPage.MCP_SERVER, "外部工具 工具 连接 MCP tools connection"),
    entry("data", "sources", SettingsPage.CONTENT_SOURCES, "内容 来源 新闻 收藏 RSS GitHub Hacker News X 小红书 今日头条 知乎 V2EX Linux DO RSSHub news source favorites"),
    entry("data", "storage", SettingsPage.BACKUP_SETTINGS, "数据 管理 备份 backup data storage"),
    entry("data", "privacy", SettingsPage.PRIVACY, "隐私 privacy"),
    action("application", "check_update", SettingsPage.UPDATES, SettingsAction.CHECK_UPDATE,
        "检查更新 更新 检查 最新 版本 update check latest version"),
    action("application", "export_logs", SettingsPage.DIAGNOSTICS, SettingsAction.EXPORT_LOGS,
        "导出日志 日志 导出 诊断 log export diagnostics"),
    entry("application", "updates", SettingsPage.UPDATES, "更新 关于 版本 渠道 update about version channel"),
    entry("application", "diagnostics", SettingsPage.DIAGNOSTICS, "诊断 日志 错误 diagnostics logs errors"),
)

private val settingsSearchEntries = settingsHomeEntries + listOf(
    entry("daily", "sms", SettingsPage.AUTHORIZATION, "短信权限 sms permission restricted", "sms"),
    entry("daily", "notification_access", SettingsPage.AUTHORIZATION, "通知权限 应用选择 来源 notification access apps", "notification"),
    entry("daily", "reminder_access", SettingsPage.REMINDERS, "定时权限 准时提醒 exact alarm permission", "permissions"),
    entry("capabilities", "speech", SettingsPage.SPEECH, "语音 转写 录音 speech transcription audio API Key"),
    entry("capabilities", "ai_purpose", SettingsPage.AI_PURPOSE, "功能 模型 分配 快速 经济 深度 交互 后台 总结 purpose model assignment"),
    entry("capabilities", "plugins", SettingsPage.PLUGIN_CENTER, "提示词插件 prompt plugins"),
    entry("capabilities", "web", SettingsPage.WEB_SERVICE, "Web 服务 地址 Token 令牌 token server address"),
    entry("data", "hot_news", SettingsPage.HOT_NEWS, "核心 平台 热榜 热点 GitHub Hacker News 小红书 今日头条 知乎 V2EX Linux DO RSSHub hot news"),
    entry("data", "news", SettingsPage.REMOTE_NEWS, "远程 新闻 remote news"),
    entry("data", "favorites", SettingsPage.EXTERNAL_FAVORITES, "外部 收藏 favorites external"),
    entry("data", "restore", SettingsPage.BACKUP_RESTORE, "恢复 还原 restore"),
)

internal fun searchSettings(query: String, translate: (String) -> String): List<SettingsEntry> {
    val terms = query.trim().split(Regex("\\s+")).filter(String::isNotBlank)
    if (terms.isEmpty()) return emptyList()
    return settingsSearchEntries.filter { item ->
        val text = "${translate(item.title)} ${translate(item.description)} ${item.keywords}"
        terms.all { text.contains(it, ignoreCase = true) }
    }
}

internal fun SettingsPage.parent(): SettingsPage = SettingsPage.MAIN

internal fun SettingsPage.groupPages(): List<SettingsPage> = when (this) {
    SettingsPage.AI_CONFIG, SettingsPage.AI_PURPOSE, SettingsPage.SPEECH ->
        listOf(SettingsPage.AI_CONFIG, SettingsPage.AI_PURPOSE, SettingsPage.SPEECH)
    SettingsPage.SKILLS, SettingsPage.PLUGIN_CENTER -> listOf(SettingsPage.SKILLS, SettingsPage.PLUGIN_CENTER)
    SettingsPage.MCP_SERVER, SettingsPage.WEB_SERVICE -> listOf(SettingsPage.MCP_SERVER, SettingsPage.WEB_SERVICE)
    SettingsPage.HOT_NEWS, SettingsPage.REMOTE_NEWS, SettingsPage.EXTERNAL_FAVORITES ->
        listOf(SettingsPage.HOT_NEWS, SettingsPage.REMOTE_NEWS, SettingsPage.EXTERNAL_FAVORITES)
    SettingsPage.BACKUP_SETTINGS, SettingsPage.BACKUP_RESTORE ->
        listOf(SettingsPage.BACKUP_SETTINGS, SettingsPage.BACKUP_RESTORE)
    else -> emptyList()
}

internal fun SettingsPage.tabKey(): String = "settings_design." + when (this) {
    SettingsPage.AI_CONFIG -> "ai"
    SettingsPage.AI_PURPOSE -> "ai_purpose"
    SettingsPage.SPEECH -> "speech"
    SettingsPage.SKILLS -> "skill_tab"
    SettingsPage.PLUGIN_CENTER -> "plugins"
    SettingsPage.MCP_SERVER -> "mcp"
    SettingsPage.WEB_SERVICE -> "web"
    SettingsPage.HOT_NEWS -> "hot_news"
    SettingsPage.REMOTE_NEWS -> "news"
    SettingsPage.EXTERNAL_FAVORITES -> "favorites"
    SettingsPage.BACKUP_SETTINGS -> "backup"
    SettingsPage.BACKUP_RESTORE -> "restore"
    else -> error("Page has no settings tab: $this")
}

internal fun SettingsPage.groupTitleKey(): String? = when (groupPages().firstOrNull()) {
    SettingsPage.HOT_NEWS -> "settings_design.sources"
    else -> settingsHomeEntries.firstOrNull { it.destination.page == groupPages().firstOrNull() }?.title
}

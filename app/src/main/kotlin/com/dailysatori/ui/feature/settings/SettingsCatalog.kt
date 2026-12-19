package com.dailysatori.ui.feature.settings

internal enum class SettingsPage {
    MAIN, AI_CONFIG, SPEECH, DIARY_TAGS, MCP_SERVER, PLUGIN_CENTER,
    BACKUP_SETTINGS, BACKUP_RESTORE, SKILLS, DIAGNOSTICS,
    REMINDERS, SMS_REMINDERS, PHONE_ASSISTANT, BOOKKEEPING, AUTHORIZATION,
    CONTENT_SOURCES, PRIVACY, WEB_SERVICE, UPDATES,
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

internal enum class SettingsAction { REMINDER_ACCESS, ADD_SOURCE, BACKUP, CHECK_UPDATE, EXPORT_LOGS }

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
        SettingsDestination(page, if (action == SettingsAction.CHECK_UPDATE) "check" else null), keywords, action)

internal val settingsHomeEntries = listOf(
    action("daily", "reminders", SettingsPage.REMINDERS, SettingsAction.REMINDER_ACCESS,
        "提醒 通知 声音 振动 勿扰 铃声 锁屏 工作日 睡眠 reminder notification sound vibration quiet"),
    entry("daily", "auth", SettingsPage.AUTHORIZATION, "自动记账 待办 短信 通知 手机助手 处理记录 账目 ledger todo sms notification"),
    entry("daily", "tags", SettingsPage.DIARY_TAGS, "日记 标签 自动打标 同义词 补标 diary tags synonyms"),
    action("daily", "sources", SettingsPage.CONTENT_SOURCES, SettingsAction.ADD_SOURCE,
        "内容管理 来源 新闻 收藏 热榜 热点 核心平台 远程新闻 外部收藏 平台RSS GitHub Hacker News X 小红书 今日头条 知乎 V2EX Linux DO RSSHub news source favorites hot news remote news external favorites hot list"),
    entry("capabilities", "models", SettingsPage.AI_CONFIG, "文字模型 摘要 润色 AI 找书 服务商 API Key 密钥 text model provider"),
    entry("capabilities", "speech", SettingsPage.SPEECH, "语音 转写 录音 转文字 语音识别 speech transcription audio API Key 密钥"),
    entry("capabilities", "skills", SettingsPage.SKILLS, "提示词 技能 prompt skills"),
    entry("capabilities", "tools", SettingsPage.MCP_SERVER, "外部工具 工具 连接 MCP tools connection"),
    entry("capabilities", "web", SettingsPage.WEB_SERVICE, "Web 服务 地址 Token 令牌 局域网 token server address"),
    action("data", "storage", SettingsPage.BACKUP_SETTINGS, SettingsAction.BACKUP,
        "数据管理 备份 立即备份 验证 加密 密码 目录 backup data storage"),
    entry("data", "transfer", SettingsPage.BACKUP_SETTINGS, "换机 换手机 迁移 扫码 旧手机 新手机 transfer migrate phone", "transfer"),
    entry("data", "permissions", SettingsPage.AUTHORIZATION, "授权管理 权限 permission authorization", "access"),
    entry("data", "privacy", SettingsPage.PRIVACY, "隐私 本机 数据安全 privacy"),
    action("application", "check_update", SettingsPage.UPDATES, SettingsAction.CHECK_UPDATE,
        "检查更新 更新 检查 最新 版本 升级 update check latest version"),
    action("application", "export_logs", SettingsPage.DIAGNOSTICS, SettingsAction.EXPORT_LOGS,
        "导出日志 日志 导出 诊断 清理 闪退 崩溃 log export diagnostics"),
    entry("application", "updates", SettingsPage.UPDATES, "更新 关于 版本 渠道 正式版 提交构建版 update about version channel"),
)

private val settingsSearchEntries = listOf(
    entry("daily", "sms", SettingsPage.AUTHORIZATION, "短信权限 短信待办 短信记账 sms permission restricted", "sms"),
    entry("daily", "notification_access", SettingsPage.AUTHORIZATION, "通知权限 应用选择 来源 微信 支付宝 记账来源 notification access apps", "notification"),
    entry("daily", "reminder_access", SettingsPage.REMINDERS, "定时权限 准时提醒 收不到提醒 提醒不响 exact alarm permission", "permissions"),
    entry("daily", "add_source", SettingsPage.CONTENT_SOURCES, "添加来源 添加订阅 新增来源 add source", "add"),
    entry("capabilities", "plugins", SettingsPage.PLUGIN_CENTER, "提示词插件 插件服务器 prompt plugins"),
    entry("data", "restore", SettingsPage.BACKUP_RESTORE, "恢复 还原 restore"),
) + settingsHomeEntries

internal fun SettingsEntry.homeTitle() = when (destination.page) {
    SettingsPage.AUTHORIZATION -> if (destination.section == null) "settings_home.intake" else title
    SettingsPage.CONTENT_SOURCES -> if (destination.section == null) "settings_home.sources" else title
    SettingsPage.AI_CONFIG -> "settings_home.model"
    SettingsPage.SPEECH -> "settings_home.speech"
    SettingsPage.MCP_SERVER -> "settings_home.tools"
    SettingsPage.BACKUP_SETTINGS -> if (destination.section == null) "settings_home.backup" else title
    SettingsPage.DIAGNOSTICS -> "settings_home.logs"
    SettingsPage.UPDATES -> if (action == SettingsAction.CHECK_UPDATE) "settings_home.version" else title
    else -> title
}

internal fun searchSettings(query: String, translate: (String) -> String): List<SettingsEntry> {
    val terms = query.trim().split(Regex("\\s+")).filter(String::isNotBlank)
    if (terms.isEmpty()) return emptyList()
    return settingsSearchEntries.filter { item ->
        val text = "${translate(item.homeTitle())} ${translate(item.title)} ${translate(item.description)} ${item.keywords}"
        terms.all { text.contains(it, ignoreCase = true) }
    }
}

internal fun SettingsPage.parent(): SettingsPage = SettingsPage.MAIN

internal fun SettingsPage.groupPages(): List<SettingsPage> = when (this) {
    SettingsPage.AI_CONFIG, SettingsPage.SPEECH ->
        listOf(SettingsPage.AI_CONFIG, SettingsPage.SPEECH)
    SettingsPage.MCP_SERVER, SettingsPage.WEB_SERVICE -> listOf(SettingsPage.MCP_SERVER, SettingsPage.WEB_SERVICE)
    SettingsPage.SKILLS, SettingsPage.PLUGIN_CENTER -> listOf(SettingsPage.SKILLS, SettingsPage.PLUGIN_CENTER)
    SettingsPage.BACKUP_SETTINGS, SettingsPage.BACKUP_RESTORE ->
        listOf(SettingsPage.BACKUP_SETTINGS, SettingsPage.BACKUP_RESTORE)
    else -> emptyList()
}

internal fun SettingsPage.tabKey(): String = "settings_design." + when (this) {
    SettingsPage.AI_CONFIG -> "ai"
    SettingsPage.SPEECH -> "speech"
    SettingsPage.SKILLS -> "skill_tab"
    SettingsPage.PLUGIN_CENTER -> "plugins"
    SettingsPage.MCP_SERVER -> "mcp"
    SettingsPage.WEB_SERVICE -> "web"
    SettingsPage.BACKUP_SETTINGS -> "backup"
    SettingsPage.BACKUP_RESTORE -> "restore"
    else -> error("Page has no settings tab: $this")
}

internal fun SettingsPage.groupTitleKey(): String? = when (this) {
    SettingsPage.AI_CONFIG, SettingsPage.SPEECH -> "settings_design.models"
    SettingsPage.SKILLS, SettingsPage.PLUGIN_CENTER -> "settings_design.skills"
    SettingsPage.MCP_SERVER, SettingsPage.WEB_SERVICE -> "settings_design.tools"
    SettingsPage.BACKUP_SETTINGS, SettingsPage.BACKUP_RESTORE -> "settings_design.storage"
    else -> null
}

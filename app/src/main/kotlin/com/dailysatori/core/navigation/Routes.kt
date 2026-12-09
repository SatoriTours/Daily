package com.dailysatori.core.navigation

import kotlinx.serialization.Serializable

/** Home, optionally opened on the hot-list tab of one platform so a ranking is one tap away. */
@Serializable data class HomeRoute(val hotNewsPlatform: String? = null)
@Serializable data object LifeArchiveRoute
@Serializable data object LedgerRoute
@Serializable data class LedgerEntryRoute(val entryId: String)
@Serializable data class PhoneHistoryRoute(val messageId: String? = null)
@Serializable data object ProfileRoute
@Serializable data class MyThoughtsRoute(val thoughtKey: String? = null)
@Serializable data object MyOpportunitiesRoute
@Serializable data class MyOpportunityRoute(val id: String)
@Serializable data class PersonalChatRoute(val kind: String = "", val key: String = "")
@Serializable data class AssistantRoute(val sessionId: String? = null)
@Serializable data object DataPrivacyRoute
@Serializable data object ProfileFavoritesRoute
@Serializable data class ProfileExternalFavoritesRoute(
    val focusSourceId: Long? = null,
    val addPlatform: String? = null,
)
@Serializable data class HotNewsSettingsRoute(val platform: String? = null, val adding: Boolean = false)
@Serializable data class XFavoritesRssSettingsRoute(val sourceId: Long? = null)
@Serializable data class RemoteNewsSettingsRoute(
    val focusSourceId: Long? = null,
    val addTransport: String? = null,
)
@Serializable data class TaskCenterRoute(val recentFailures: Boolean = false, val initialType: String? = null)
@Serializable data class ArticleDetailRoute(val articleId: Long)
@Serializable data class NewsBriefingRoute(val summaryId: Long)
@Serializable data object BookSearchRoute
@Serializable data object BookContentSearchRoute
@Serializable data object AiConfigRoute
@Serializable data object SpeechSettingsRoute
@Serializable data class AiConfigEditRoute(val configId: Long? = null)
@Serializable data object SettingsRoute
@Serializable data class ReminderListRoute(val todayOnly: Boolean = false)
@Serializable data object ReminderSettingsRoute
@Serializable data object SmsSettingsRoute
@Serializable data class ReminderDetailRoute(val reminderId: String)
@Serializable data class ReminderEditRoute(val reminderId: String? = null)
@Serializable data class ReminderRoute(val reminderId: String)
@Serializable data class ReminderAiBatchRoute(val batchId: String)
@Serializable data class ShareDialogRoute(val url: String)
@Serializable data object IdeaTopicListRoute
@Serializable data class IdeaTopicDetailRoute(val id: String)
@Serializable data class IdeaTopicSessionRoute(val topicId: String, val sessionId: String)

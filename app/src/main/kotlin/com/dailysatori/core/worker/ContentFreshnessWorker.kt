package com.dailysatori.core.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dailysatori.core.startup.StartupWorker
import com.dailysatori.core.task.RemoteArticleSyncTaskHandler
import com.dailysatori.core.task.remoteArticleSyncTaskPayloadJson
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_RSS
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.hotnews.HotNewsService
import com.dailysatori.service.remotenews.activeNewsConfig
import com.dailysatori.shared.db.Remote_news_source
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import org.koin.core.context.GlobalContext

internal class RemoteContentFreshness(private val settings: SettingRepository) {
    private data class Receipt(val at: Long, val attempts: Int = 0)

    fun attempted(source: Remote_news_source, now: Long) {
        val previous = receipt(attemptKey(source), source)
        val lastSuccess = receipt(successKey(source), source)?.at ?: Long.MIN_VALUE
        val attempts = if (previous == null || lastSuccess >= previous.at) 1 else (previous.attempts + 1).coerceAtMost(5)
        settings.upsert(attemptKey(source), "${source.updated_at}:$now:$attempts")
    }

    fun succeeded(source: Remote_news_source, now: Long) =
        settings.upsert(successKey(source), "${source.updated_at}:$now")

    fun eligible(source: Remote_news_source, now: Long, maxAgeMs: Long): Boolean {
        val success = receipt(successKey(source), source)
        if (success != null && now - success.at in 0 until maxAgeMs) return false
        val attempt = receipt(attemptKey(source), source) ?: return true
        if (success != null && success.at >= attempt.at) return true
        val cooldown = ATTEMPT_COOLDOWN_MS shl (attempt.attempts.coerceIn(1, 5) - 1)
        return now - attempt.at !in 0 until cooldown
    }

    fun oldestFirst(sources: List<Remote_news_source>): List<Remote_news_source> =
        sources.map { it to (receipt(attemptKey(it), it)?.at ?: Long.MIN_VALUE) }
            .sortedWith(compareBy({ it.second }, { it.first.id })).map { it.first }

    private fun receipt(key: String, source: Remote_news_source): Receipt? {
        val parts = settings.get(key)?.split(':', limit = 3) ?: return null
        if (parts.firstOrNull()?.toLongOrNull() != source.updated_at) return null
        val at = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return Receipt(at, parts.getOrNull(2)?.toIntOrNull() ?: 1)
    }

    private fun successKey(source: Remote_news_source) = "rss_success_at:${source.id}"
    private fun attemptKey(source: Remote_news_source) = "rss_refresh_attempt_at:${source.id}"
}

private const val ATTEMPT_COOLDOWN_MS = 15 * 60_000L
private const val FRESHNESS_MINUTES = "freshness_minutes"
internal const val BACKGROUND_CONTENT_WORK = "content-freshness"
internal const val FOREGROUND_CONTENT_WORK = "content-freshness-foreground"
private val freshnessOwner = Mutex()

internal fun enqueueContentFreshness(context: Context, minutes: Int) {
    val request = OneTimeWorkRequestBuilder<ContentFreshnessWorker>()
        .setInitialDelay(2, java.util.concurrent.TimeUnit.SECONDS)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true).build())
        .setInputData(workDataOf(FRESHNESS_MINUTES to minutes))
        .build()
    // Separate durable wake names keep foreground urgency even if a background WorkSpec is parked
    // on constraints or already running. The worker mutex and per-source receipts merge the work.
    val name = if (minutes <= 30) FOREGROUND_CONTENT_WORK else BACKGROUND_CONTENT_WORK
    WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
}

class ContentFreshnessWorker(context: Context, params: WorkerParameters) : StartupWorker(context, params) {
    override suspend fun doReadyWork(): Result = freshnessOwner.withLock {
        val minutes = inputData.getInt(FRESHNESS_MINUTES, 60).coerceIn(30, 60)
        val work = WorkManager.getInstance(applicationContext)
        if (minutes > 30 && work.getWorkInfosForUniqueWorkFlow(FOREGROUND_CONTENT_WORK).first().any { !it.state.isFinished }) {
            return@withLock Result.success()
        }
        checkContent(minutes)
    }

    private suspend fun checkContent(minutes: Int): Result {
        val koin = GlobalContext.get()
        val settings = koin.get<SettingRepository>()
        if (settings.get("transfer.background_hold") == "true") return Result.success()
        val now = Clock.System.now().toEpochMilliseconds()
        val age = minutes * 60_000L
        val freshness = RemoteContentFreshness(settings)
        val links = koin.get<ContentSourceLinkService>()
        val tasks = koin.get<AsyncTaskRepository>()
        val taskScheduler = koin.get<AsyncTaskScheduler>()
        freshness.oldestFirst(koin.get<RemoteNewsSourceRepository>().getEnabled()).asSequence()
            .filter { it.transport == REMOTE_NEWS_TRANSPORT_RSS && it.activeNewsConfig().baseUrl.isNotBlank() }
            .filter { !links.suppressesRemoteSync(it.id) && freshness.eligible(it, now, age) }
            .filter { tasks.activeFamily(RemoteArticleSyncTaskHandler.TYPE, "remote_article_sync:source:${it.id}:") == null }
            .take(8)
            .forEach { source ->
                val prefix = "remote_article_sync:source:${source.id}:"
                val taskId = tasks.enqueueUniqueFamily(
                    RemoteArticleSyncTaskHandler.TYPE,
                    remoteArticleSyncTaskPayloadJson(RemoteArticleSyncTaskHandler.MODE_AUTO_REFRESH, source.id),
                    prefix + "freshness", prefix,
                )
                freshness.attempted(source, now)
                taskScheduler.enqueue(taskId)
            }
        koin.get<HotNewsService>().refreshStale(age)
        return Result.success()
    }
}

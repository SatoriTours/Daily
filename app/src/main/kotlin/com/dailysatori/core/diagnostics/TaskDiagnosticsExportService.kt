package com.dailysatori.core.diagnostics

import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.core.task.RemoteArticleSyncTaskHandler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.shared.db.Async_task
import java.io.BufferedWriter
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Task-scoped diagnostics export. It assembles the task's safe metadata, its lifecycle log and its
 * explicitly captured HTTP file itself, so the caller never fabricates a global DiagnosticSnapshot and
 * never has to reach into the network core. Bodies are only present when the user armed capture for this
 * task; everything else stays as the ordinary sanitized log.
 */
class TaskDiagnosticsExportService(
    private val tasks: AsyncTaskRepository,
    private val store: AsyncTaskLogStore,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Exporting build, never mixed with the build that produced individual events. */
    private val appVersionName: String = com.dailysatori.BuildConfig.VERSION_NAME,
    private val appVersionCode: Int = com.dailysatori.BuildConfig.VERSION_CODE,
) {
    fun write(taskId: Long, output: OutputStream): Boolean {
        val task = tasks.getById(taskId) ?: return false
        val timeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS XXX", java.util.Locale.ROOT)
            .withZone(ZoneId.systemDefault())
        fun local(ms: Long): String = timeFormat.format(Instant.ofEpochMilli(ms))
        val newsSync = task.type == RemoteArticleSyncTaskHandler.TYPE
        val writer = output.bufferedWriter(Charsets.UTF_8)
        writer.appendLine("Daily Satori task diagnostics / schema=1")
        writer.appendLine("task=" + task.id + " type=" + task.type + " status=" + task.status)
        val exportedAtMs = clock()
        writer.appendLine("version=" + appVersionName + " versionCode=" + appVersionCode)
        writer.appendLine("exportedAt=" + local(exportedAtMs) + " exportedAtMs=" + exportedAtMs
            + " timeZone=" + ZoneId.systemDefault().id)
        writer.appendLine("progress=" + task.progress_current + "/" + task.progress_total + " attempt=" + task.attempt_count)
        if (!newsSync && task.progress_message.isNotBlank()) writer.appendLine("progressMessage=" + task.progress_message)
        task.run_after_ms?.let { writer.appendLine("runAfter=" + local(it)) }
        writer.appendLine("createdAt=" + local(task.created_at) + " updatedAt=" + local(task.updated_at))
        task.started_at?.let { writer.appendLine("startedAt=" + local(it)) }
        task.finished_at?.let { writer.appendLine("finishedAt=" + local(it)) }
        if (newsSync) {
            writer.appendSyncProjection(task)
            writer.flush()
            return true
        }
        if (task.last_error_code.isNotBlank() || task.last_error_message.isNotBlank()) {
            writer.appendLine("error=" + task.last_error_code + " " + task.last_error_message)
        }
        writer.appendLine("")
        writer.appendLine("Lifecycle log (sanitized):")
        val lifecycle = store.read(taskId)
        writer.append(if (lifecycle.isBlank()) "[未记录]" + System.lineSeparator() else lifecycle)
        if (!lifecycle.endsWith("\n") && lifecycle.isNotBlank()) writer.appendLine()
        writer.appendLine("")
        val http = store.readHttp(taskId)
        if (http.isBlank()) {
            writer.appendLine("Task HTTP capture: [未采集]（未对该任务开启正文采集）")
        } else {
            writer.appendLine("Task HTTP capture (sanitized, explicitly exported by the user; may contain private content):")
            writer.appendLine("http.schema=1")
            writer.append(http)
            if (!http.endsWith("\n")) writer.appendLine()
        }
        writer.flush()
        return true
    }

    private fun BufferedWriter.appendSyncProjection(task: Async_task) {
        val code = task.last_error_code
        if (code.isNotBlank() || task.last_error_message.isNotBlank()) {
            appendLine("error=" + (code.takeIf { it in syncErrorCodes } ?: "sync_failure"))
        }
        val records = listOf(task.result_json, task.checkpoint_json).mapNotNull {
            runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
        }
        for (field in listOf("inserted", "updated", "skipped", "failureCount")) {
            val value = records.firstNotNullOfOrNull { (it[field] as? JsonPrimitive)?.longOrNull }
            if (value != null && value >= 0) appendLine("$field=$value")
        }
        appendLine("Lifecycle log / Task HTTP capture: [未导出]（省略来源名称及原文）")
    }

    private companion object {
        val syncErrorCodes = setOf(
            "remote_article_sync_failed", "remote_article_sync_partial", "timeout", "superseded_window",
            "invalid_payload", "interrupted", "retry_budget_exhausted", "handler_missing", "exception",
        )
    }
}

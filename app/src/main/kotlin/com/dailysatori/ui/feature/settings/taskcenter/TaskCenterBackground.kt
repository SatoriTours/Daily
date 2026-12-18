package com.dailysatori.ui.feature.settings.taskcenter

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.dailysatori.core.worker.AsyncTaskHealthScheduler
import com.dailysatori.core.worker.BACKGROUND_CONTENT_WORK
import com.dailysatori.core.worker.FOREGROUND_CONTENT_WORK
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull

internal data class TaskCenterWorkPlan(
    val uniqueName: String,
    val running: Boolean = false,
    val enqueued: Boolean = false,
    val nextScheduleAtMs: Long? = null,
)

internal data class TaskCenterBackgroundPlanSnapshot(
    val plans: List<TaskCenterWorkPlan> = emptyList(),
)

internal sealed interface TaskCenterNextCheck {
    data object Checking : TaskCenterNextCheck
    data class Scheduled(val atMs: Long) : TaskCenterNextCheck
    data class Overdue(val atMs: Long) : TaskCenterNextCheck
    data object Unknown : TaskCenterNextCheck
}

internal enum class TaskCenterBackgroundBlocker { SystemRestricted, Offline }

internal data class TaskCenterBackgroundModel(
    val nextCheck: TaskCenterNextCheck,
    val blocker: TaskCenterBackgroundBlocker?,
)

private val backgroundCheckWorkNames = listOf(
    AsyncTaskHealthScheduler.HEALTH_CHECK_WORK + "-periodic",
    AsyncTaskHealthScheduler.HEALTH_CHECK_WORK,
    BACKGROUND_CONTENT_WORK,
    FOREGROUND_CONTENT_WORK,
)

internal fun taskCenterNextCheck(
    plans: List<TaskCenterWorkPlan>,
    nowMs: Long,
): TaskCenterNextCheck {
    if (plans.any { it.running }) return TaskCenterNextCheck.Checking
    val next = plans.asSequence()
        .filter { it.enqueued }
        .mapNotNull { plan -> plan.nextScheduleAtMs?.takeIf { it > 0L && it != Long.MAX_VALUE } }
        .minOrNull()
        ?: return TaskCenterNextCheck.Unknown
    return if (nowMs >= next) TaskCenterNextCheck.Overdue(next) else TaskCenterNextCheck.Scheduled(next)
}

internal fun taskCenterBackgroundModel(
    plans: List<TaskCenterWorkPlan>,
    nowMs: Long,
    offline: Boolean,
    restricted: Boolean,
): TaskCenterBackgroundModel = TaskCenterBackgroundModel(
    nextCheck = taskCenterNextCheck(plans, nowMs),
    blocker = when {
        restricted -> TaskCenterBackgroundBlocker.SystemRestricted
        offline -> TaskCenterBackgroundBlocker.Offline
        else -> null
    },
)

internal fun observeTaskCenterBackgroundPlan(context: Context): Flow<TaskCenterBackgroundPlanSnapshot> {
    val manager = WorkManager.getInstance(context)
    val flows = backgroundCheckWorkNames.map { manager.getWorkInfosForUniqueWorkFlow(it) }
    return combine(flows) { grouped ->
        val plans = grouped.flatMapIndexed { index, infos ->
            val name = backgroundCheckWorkNames[index]
            infos.filter { !it.state.isFinished }.map { info ->
                TaskCenterWorkPlan(
                    uniqueName = name,
                    running = info.state == WorkInfo.State.RUNNING,
                    enqueued = info.state == WorkInfo.State.ENQUEUED,
                    nextScheduleAtMs = info.nextScheduleTimeMillis,
                )
            }
        }
        TaskCenterBackgroundPlanSnapshot(plans = plans)
    }.flowOn(Dispatchers.IO)
}

internal suspend fun loadTaskCenterBackgroundPlan(context: Context): TaskCenterBackgroundPlanSnapshot =
    withTimeoutOrNull(3_000L) {
        observeTaskCenterBackgroundPlan(context).first()
    } ?: TaskCenterBackgroundPlanSnapshot()

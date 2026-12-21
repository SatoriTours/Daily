package com.dailysatori.ui.feature.settings

import androidx.work.WorkInfo

/** Common state transition for the two settings pages' observable sync tasks. */
internal interface SettingsSyncWorkUi {
    val taskId: Long?
    val createdAt: Long?
    val state: WorkInfo.State
    val active: Boolean
}

internal fun <T : SettingsSyncWorkUi> nextSettingsSyncWorkMap(
    current: Map<Long, T>,
    sourceId: Long,
    incoming: T?,
    finishedStates: Set<WorkInfo.State>,
): Map<Long, T> {
    val previous = current[sourceId]
    val staleFinished = incoming?.let { task ->
        val previousCreated = previous?.createdAt
        val incomingCreated = task.createdAt
        task.state in finishedStates && previous?.active == true && when {
            previous.taskId == null -> true
            previous.taskId != task.taskId -> true
            previousCreated != null && incomingCreated != null -> incomingCreated < previousCreated
            else -> false
        }
    } == true
    return when {
        incoming == null && previous?.active == true -> current
        incoming == null -> current - sourceId
        staleFinished -> current
        incoming.state in finishedStates -> current - sourceId
        else -> current + (sourceId to incoming)
    }
}

internal fun <T : SettingsSyncWorkUi> nextSettingsSyncingSourceId(
    current: Long?,
    sourceId: Long,
    workBySourceId: Map<Long, T>,
): Long? = when {
    workBySourceId[sourceId]?.active == true -> sourceId
    current == sourceId -> null
    else -> current
}

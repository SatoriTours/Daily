package com.dailysatori.core.worker

import android.app.Activity
import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.channels.Channel

/** One cold-start check, plus a conflated signal for each process return to the foreground. */
internal class UnifiedNewsForegroundRequests : Application.ActivityLifecycleCallbacks {
    private val requests = Channel<Unit>(Channel.CONFLATED).apply { trySend(Unit) }
    @Volatile private var startedActivities = 0
    val isInForeground: Boolean get() = startedActivities > 0

    override fun onActivityStarted(activity: Activity) {
        if (startedActivities++ == 0) requests.trySend(Unit)
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities--
    }

    suspend fun collect(check: suspend (Boolean) -> Unit) {
        for (request in requests) check(isInForeground)
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

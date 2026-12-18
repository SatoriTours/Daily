package com.dailysatori.ui.feature.settings.taskcenter

import android.app.Application
import androidx.work.testing.WorkManagerTestInitHelper
import com.dailysatori.core.worker.AsyncTaskHealthScheduler
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class TaskCenterBackgroundPlanTest {
    @Test fun missingPlanIsUnknownAndRegisteredHealthPlanProvidesNextCheck(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val missing = loadTaskCenterBackgroundPlan(app)
        assertTrue(missing.plans.isEmpty())
        assertEquals(TaskCenterNextCheck.Unknown, taskCenterNextCheck(missing.plans, System.currentTimeMillis()))

        AsyncTaskHealthScheduler(app).ensurePeriodic().result.get(5, TimeUnit.SECONDS)
        val plan = loadTaskCenterBackgroundPlan(app)
        assertTrue(plan.plans.any { it.enqueued || it.running })
        val next = taskCenterNextCheck(plan.plans, System.currentTimeMillis())
        assertIs<TaskCenterNextCheck.Scheduled>(next)
        Unit
    }
}

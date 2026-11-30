package com.dailysatori.core.worker

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import androidx.work.ForegroundInfo
import androidx.work.impl.foreground.SystemForegroundDispatcher
import androidx.work.impl.model.WorkGenerationalId
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class DataSyncTimeoutTest {
    @Test
    fun dataSyncTimeoutStopsTheTimedOutStartAndItsNotification() {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val component = Class.forName("androidx.work.impl.foreground.SystemForegroundService").asSubclass(Service::class.java)
        val controller = Robolectric.buildService(component).create()
        try {
            val service = controller.get()
            val notification = Notification.Builder(app, "sync").setSmallIcon(android.R.drawable.stat_notify_sync).build()
            val start = SystemForegroundDispatcher.createStartForegroundIntent(
                app, WorkGenerationalId(UUID.randomUUID().toString(), 0),
                ForegroundInfo(7, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC),
            )
            service.onStartCommand(start, 0, 17)
            assertEquals(FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
            service.onTimeout(17, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            assertTrue(shadowOf(service).isForegroundStopped)
            assertEquals(17, shadowOf(service).stopSelfId)
        } finally {
            controller.destroy()
        }
    }
}

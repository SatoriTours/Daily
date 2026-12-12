package com.dailysatori.core.di

import android.app.Application
import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.service.AppUpgradeService
import com.dailysatori.di.sharedModule
import com.dailysatori.service.diary.DiaryThoughtService
import com.dailysatori.service.opportunity.NewsOpportunityService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.myspace.MySpaceViewModel
import com.dailysatori.ui.feature.myspace.PersonalChatViewModel
import com.dailysatori.ui.feature.unifiednews.UnifiedNewsViewModel
import io.ktor.client.HttpClient
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class HomeStartupDependencyTest {
    @Test fun localHeadlinesAndPendingInstallCheckDoNotInitializeNetworking() {
        val context = RuntimeEnvironment.getApplication()
        AndroidSqliteDriver(DailySatoriDatabase.Schema, context, null).use { driver ->
            val app = koinApplication {
                modules(platformModule, sharedModule, appModule, viewModelModule, module {
                    single<Context> { context }
                    single<SqlDriver> { driver }
                    single<HttpClient> { error("Local home content must not construct an HTTP client") }
                })
            }
            try {
                assertNull(app.koin.get<AppUpgradeService>().createPendingInstallIntent(context))
                app.koin.get<PersonalChatViewModel>()
                app.koin.get<UnifiedNewsViewModel>()
                val opportunities = app.koin.get<MySpaceViewModel>()
                try {
                    assertSame(app.koin.get<NewsOpportunityService>().state, opportunities.state)
                    assertSame(app.koin.get<DiaryThoughtService>().state, opportunities.thoughtState)
                    runBlocking { opportunities.refresh().join() }
                    assertFalse(opportunities.operationFailed.value)
                } finally {
                    opportunities.viewModelScope.cancel()
                }
            } finally {
                app.close()
            }
        }
    }
}

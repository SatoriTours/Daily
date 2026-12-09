package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.contentsource.pullSignature
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Removing and re-adding the same account must look like a new pull, not the one that was running. */
class SourcePullGenerationTest {

    @Test
    fun revivingARemovedAccountAdvancesItsGeneration() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val sources = ExternalFavoriteSourceRepository(DailySatoriDatabase(driver))
            fun save() = sources.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "Stars",
                accountId = "42",
                accountName = "acme",
                authJson = """{"access_token":"t"}""",
                enabled = true,
                configJson = "{}",
            )

            val id = save()
            val before = sources.getById(id)!!.pullSignature()
            assertEquals(0L, sourcePullGeneration(sources.getById(id)!!.config_json))

            sources.remove(id)
            save()

            val revived = sources.getById(id)!!
            assertTrue(revived.removed_at == 0L, "an explicit add brings the account back")
            assertTrue(sourcePullGeneration(revived.config_json) > 0L)
            assertNotEquals(before, revived.pullSignature(),
                "a run from before the removal can never match the re-added source")
        } finally {
            driver.close()
        }
    }
}

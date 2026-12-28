package com.dailysatori.core.task

import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.externalfavorites.FavoriteProviderException
import com.dailysatori.service.externalfavorites.FavoriteRateLimitException
import com.dailysatori.service.externalfavorites.XFavoriteAuthException
import com.dailysatori.service.externalfavorites.XFavoriteRateLimitException
import com.dailysatori.service.externalfavorites.XFavoritesRssAccessException
import com.dailysatori.ui.feature.settings.contentsources.xFavoritesSyncFailureText
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExternalFavoriteSyncFailureClassificationTest {

    @Test
    fun aValidPrivateRssAuthFailureIsPermanentAndNotRetried() {
        val result = externalFavoriteSyncFailureResult(XFavoritesRssAccessException(entryDocument = true))

        val permanent = assertNotNull(result as? AsyncTaskExecutionResult.PermanentFailure)
        assertEquals("rss_auth_failed", permanent.code)
        assertTrue(xFavoritesSyncFailureText(permanent.code, isRss = true).contains("检查地址"))
    }

    @Test
    fun deniedRssPageIsReportedAsAPageFailureAndLegacyRssDoesNotAskForOAuth() {
        val result = externalFavoriteSyncFailureResult(XFavoritesRssAccessException(entryDocument = false))
        val permanent = assertNotNull(result as? AsyncTaskExecutionResult.PermanentFailure)
        assertEquals("rss_page_access_denied", permanent.code)
        assertTrue(permanent.message.contains("后续页面"))
        assertTrue(xFavoritesSyncFailureText(permanent.code, isRss = true).contains("后续页面拒绝访问"))
        assertEquals("content_sources.x_rss_page_access_denied", xFavoritesSyncFailureText(permanent.code, isRss = true) { it })
        assertEquals("同步失败，请稍后重试", xFavoritesSyncFailureText("auth_failed", isRss = true))
    }

    @Test
    fun theNativeApiAuthFailureIsNotDegraded() {
        val result = externalFavoriteSyncFailureResult(XFavoriteAuthException(401))

        assertEquals("auth_failed", (result as AsyncTaskExecutionResult.PermanentFailure).code)
    }

    @Test
    fun aPrivateRssRateLimitIsRetryableWithItsResetTime() {
        val result = externalFavoriteSyncFailureResult(
            FavoriteRateLimitException(429, 1_900_000_000_000L, "RSS 限流"),
        )

        val retryable = assertNotNull(result as? AsyncTaskExecutionResult.RetryableFailure)
        assertEquals("rate_limited", retryable.code)
        assertEquals(1_900_000_060_000L, retryable.retryAfterMs)
    }

    @Test
    fun aPrivateRssRateLimitWithoutAResetTimeIsStillRetryable() {
        val result = externalFavoriteSyncFailureResult(FavoriteRateLimitException(429, null, "RSS 限流"))

        assertEquals("rate_limited", (result as AsyncTaskExecutionResult.RetryableFailure).code)
        assertNull(result.retryAfterMs)
    }

    @Test
    fun theNativeApiRateLimitKeepsItsResetTime() {
        val result = externalFavoriteSyncFailureResult(XFavoriteRateLimitException(429, 42L))

        assertEquals("rate_limited", (result as AsyncTaskExecutionResult.RetryableFailure).code)
        assertEquals(60_042L, (result as AsyncTaskExecutionResult.RetryableFailure).retryAfterMs)
    }

    @Test
    fun aPlainNetworkOrProviderFailureIsNotTreatedAsCredentials() {
        assertNull(externalFavoriteSyncFailureResult(IOException("timeout")))
        assertNull(externalFavoriteSyncFailureResult(FavoriteProviderException(503, "busy")))
    }
}

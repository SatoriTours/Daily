package com.dailysatori.core.task

import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.externalfavorites.FavoriteAuthException
import com.dailysatori.service.externalfavorites.FavoriteProviderException
import com.dailysatori.service.externalfavorites.FavoriteRateLimitException
import com.dailysatori.service.externalfavorites.XFavoriteAuthException
import com.dailysatori.service.externalfavorites.XFavoriteRateLimitException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour of the handler's failure classification for content sources: the private RSS transport and
 * the native API share the provider-neutral base types, so both are classified the same way.
 */
class ExternalFavoriteSyncFailureClassificationTest {

    @Test
    fun aValidPrivateRssAuthFailureIsPermanentAndNotRetried() {
        val result = externalFavoriteSyncFailureResult(FavoriteAuthException(401, "RSS 授权失败"))

        val permanent = assertNotNull(result as? AsyncTaskExecutionResult.PermanentFailure)
        assertEquals("auth_failed", permanent.code)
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

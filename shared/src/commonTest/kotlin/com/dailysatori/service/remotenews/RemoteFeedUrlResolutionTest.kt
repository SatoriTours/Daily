package com.dailysatori.service.remotenews

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * RFC 3986 resolution of the links a feed declares. The subscription address may carry a credential in
 * its query, so a declared page must replace the query instead of inheriting or appending to it.
 */
class RemoteFeedUrlResolutionTest {

    @Test
    fun aQueryOnlyReferenceKeepsThePathAndReplacesTheWholeQuery() {
        assertEquals(
            "https://private.example/feeds/x.xml?page=2",
            resolveRemoteFeedUrl(CREDENTIAL_BASE, "?page=2"),
        )
        assertEquals(
            "https://private.example/feeds/x.xml?page=2&cursor=a%2Fb",
            resolveRemoteFeedUrl(CREDENTIAL_BASE, "?page=2&cursor=a%2Fb"),
            "the declared query keeps its own encoding and values",
        )
    }

    @Test
    fun aRelativePathReferenceReplacesTheQueryInsteadOfAppendingIt() {
        assertEquals(
            "https://private.example/feeds/page2?after=100",
            resolveRemoteFeedUrl(CREDENTIAL_BASE, "page2?after=100"),
        )
        assertEquals(
            "https://private.example/archive/2026-09.xml",
            resolveRemoteFeedUrl(CREDENTIAL_BASE, "/archive/2026-09.xml"),
            "a reference without a query carries no inherited credential",
        )
    }

    @Test
    fun anAbsoluteReferenceIsUsedAsDeclared() {
        assertEquals(
            "https://cdn.example/archive.xml?a=1",
            resolveRemoteFeedUrl(CREDENTIAL_BASE, "https://cdn.example/archive.xml?a=1"),
        )
        assertNull(resolveRemoteFeedUrl(CREDENTIAL_BASE, "#fragment"))
    }

    @Test
    fun aProtocolRelativeReferenceBecomesItsOwnHost() {
        assertEquals("https://other.example/feed?x=1", resolveRemoteFeedUrl(CREDENTIAL_BASE, "//other.example/feed?x=1"))
    }

    private companion object {
        const val CREDENTIAL_BASE = "https://private.example/feeds/x.xml?token=secret-token"
    }
}

package com.gathin.tvhome.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class UrlSafetyTest {
    @Test
    fun acceptsValidHttpAndHttpsUrls() {
        assertTrue(UrlSafety.isSupportedRemoteUrl("https://www.bing.com/HPImageArchive.aspx?format=js"))
        assertTrue(UrlSafety.isSupportedRemoteUrl("http://192.168.31.10:8080/wallpapers/feed.json"))
    }

    @Test
    fun rejectsUnsupportedSchemesAndMalformedUrls() {
        assertFalse(UrlSafety.isSupportedRemoteUrl(null))
        assertFalse(UrlSafety.isSupportedRemoteUrl(""))
        assertFalse(UrlSafety.isSupportedRemoteUrl("file:///etc/passwd"))
        assertFalse(UrlSafety.isSupportedRemoteUrl("javascript:alert(1)"))
        assertFalse(UrlSafety.isSupportedRemoteUrl("https://"))
        assertFalse(UrlSafety.isSupportedRemoteUrl("not a url"))
    }

    @Test
    fun allowsSafeRedirectsAndBlocksProtocolDowngrades() {
        val httpsA = URL("https://example.com/a.mp4")
        val httpsB = URL("https://cdn.example.com/b.mp4")
        val httpA = URL("http://example.com/a.mp4")
        val httpB = URL("http://cdn.example.com/b.mp4")
        val fileUrl = URL("file:///sdcard/test.mp4")

        assertTrue(UrlSafety.isSafeRedirect(httpsA, httpsB))
        assertTrue(UrlSafety.isSafeRedirect(httpA, httpsB)) // HTTP -> HTTPS upgrade OK
        assertTrue(UrlSafety.isSafeRedirect(httpA, httpB))
        assertFalse(UrlSafety.isSafeRedirect(httpsA, httpB)) // HTTPS -> HTTP downgrade blocked
        assertFalse(UrlSafety.isSafeRedirect(httpsA, fileUrl))
        assertFalse(UrlSafety.isSafeRedirect(httpA, fileUrl))
    }
}

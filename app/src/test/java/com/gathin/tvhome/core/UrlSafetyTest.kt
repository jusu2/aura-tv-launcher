package com.gathin.tvhome.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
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

    @Test
    fun blocksLoopbackLinkLocalUnspecifiedAndMulticastAlways() {
        val alwaysBlocked = listOf(
            InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
            InetAddress.getByName("::1"),
            InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)),
            InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 1))
        )
        for (addr in alwaysBlocked) {
            assertTrue("Should block $addr even when LAN allowed", UrlSafety.isBlockedAddress(addr, true))
            assertTrue("Should block $addr when LAN disallowed", UrlSafety.isBlockedAddress(addr, false))
        }
    }

    @Test
    fun enforcesPrivateLanBoundaryOnlyWhenCrossOriginDisallowed() {
        val privateAddrs = listOf(
            InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 31, 10)),
            InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5)),
            InetAddress.getByAddress(byteArrayOf(172.toByte(), 16, 0, 1)),
            InetAddress.getByName("fc00::1"),
            InetAddress.getByName("fd12:3456:789a::1")
        )
        for (addr in privateAddrs) {
            assertFalse("Explicit user LAN $addr should be allowed", UrlSafety.isBlockedAddress(addr, true))
            assertTrue("Public->LAN redirect to $addr must be blocked", UrlSafety.isBlockedAddress(addr, false))
        }

        val publicV4 = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val publicV6 = InetAddress.getByName("2606:4700:4700::1111")
        assertFalse(UrlSafety.isBlockedAddress(publicV4, false))
        assertFalse(UrlSafety.isBlockedAddress(publicV6, false))
    }
}

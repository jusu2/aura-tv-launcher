package com.gathin.tvhome.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrMatrixTest {
    @Test fun encodesLanTransferUrlWithValidFindersDarkModuleAndIsoFormatBits() {
        // ISO/IEC 18004 Table 12 verified constant for EC Level M (00) + Mask 0 = 0x5412
        assertEquals(0x5412, QrMatrix.formatInfoBits(0))

        val url = "http://192.168.31.246:18492/?t=A7F3C9"
        val m = QrMatrix.encode(url)
        assertEquals(29, m.size) // 37 bytes -> Version 3-M (cap 42 bytes, 29x29)
        assertEquals(29 * 29, m.modules.size)

        // Verify all 3 finder pattern centers & outer rings are dark, inner white ring is light
        for ((cx, cy) in listOf(3 to 3, (m.size - 4) to 3, 3 to (m.size - 4))) {
            assertTrue("Center ($cx,$cy) must be dark", m.get(cx, cy))
            assertFalse("Ring 2 around ($cx,$cy) must be light", m.get(cx + 2, cy))
            assertTrue("Outer border around ($cx,$cy) must be dark", m.get(cx + 3, cy + 3))
        }
        // Verify ISO/IEC 18004 fixed dark module at (8, size - 8)
        assertTrue(m.get(8, m.size - 8))
        // Deterministic output
        assertTrue(m.modules.contentEquals(QrMatrix.encode(url).modules))
    }

    @Test fun selectsVersionAcrossPayloadLengthsAndRejectsOversized() {
        assertEquals(21, QrMatrix.encode("http://a.b").size)           // V1
        assertEquals(25, QrMatrix.encode("http://192.168.1.2:80").size) // V2
        assertEquals(33, QrMatrix.encode("x".repeat(55)).size)          // V4 (2 RS blocks)
        assertEquals(41, QrMatrix.encode("x".repeat(100)).size)         // V6 (4 RS blocks)

        var threw = false
        try { QrMatrix.encode("x".repeat(120)) } catch (_: IllegalArgumentException) { threw = true }
        assertTrue(threw)
    }

    @Test fun reedSolomonGeneratorProducesExpectedPolynomial() {
        val g2 = QrMatrix.rsGenerator(2)
        assertEquals(3, g2.size)
        assertEquals(1, g2[0])
        assertEquals(3, g2[1]) // alpha^0 xor alpha^1 = 1 xor 2 = 3
        assertEquals(2, g2[2]) // alpha^0 * alpha^1 = 2
    }
}

class LanTransferServerTest {
    @Test fun sanitizesUploadedFilenamesAndBlocksTraversalOrUnsafeExtensions() {
        assertEquals("sunset_4k.jpg", LanTransferServer.sanitizeFilename("../../sunset 4k.JPG"))
        assertEquals("aerial.mov", LanTransferServer.sanitizeFilename("C:\\Videos\\aerial.MOV"))
        assertEquals("clip_01.mp4", LanTransferServer.sanitizeFilename("clip_01.mp4"))
        assertNull(LanTransferServer.sanitizeFilename("shell.sh"))
        assertNull(LanTransferServer.sanitizeFilename("payload.apk"))
        assertNull(LanTransferServer.sanitizeFilename("partial.mp4.tmp"))
        assertNull(LanTransferServer.sanitizeFilename(".hidden.jpg"))
        assertNull(LanTransferServer.sanitizeFilename(""))
    }

    @Test fun extractsUrlEncodedQueryParameters() {
        val q = "t=A1B2C3&name=sunset%20beach.jpg"
        assertEquals("A1B2C3", LanTransferServer.extractQueryParam(q, "t"))
        assertEquals("sunset beach.jpg", LanTransferServer.extractQueryParam(q, "name"))
        assertNull(LanTransferServer.extractQueryParam(q, "missing"))
    }

    @Test fun validatesConfigJsonRootObjectStrictness() {
        assertNull(LanTransferServer.validateConfigJson("""{"columns":5,"wallpaper_dim":20}"""))
        assertNotNull(LanTransferServer.validateConfigJson("[1,2,3]"))
        assertNotNull(LanTransferServer.validateConfigJson("{broken"))
    }

    @Test fun generatesSixHexCharSessionTokens() {
        val t = LanTransferServer.generateToken()
        assertEquals(6, t.length)
        assertTrue(t.matches(Regex("[0-9A-F]{6}")))
    }
}

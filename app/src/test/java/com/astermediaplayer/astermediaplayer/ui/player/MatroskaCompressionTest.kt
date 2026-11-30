package com.astermediaplayer.astermediaplayer.ui.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.Deflater

class MatroskaCompressionTest {
    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater().apply { setInput(data); finish() }
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        while (!d.finished()) out.write(chunk, 0, d.deflate(chunk))
        d.end()
        return out.toByteArray()
    }

    @Test fun aZlibSampleInflatesFromWhereItStarts() {
        // A PGS segment's worth of bytes, larger than one inflate chunk.
        val sample = ByteArray(40_000) { (it * 31 % 251).toByte() }
        val packed = byteArrayOf(9, 9, 9) + deflate(sample) + byteArrayOf(7)
        assertArrayEquals(sample, InflatingTrackOutput.inflate(packed, 3, packed.size - 4))
        assertNull(InflatingTrackOutput.inflate(byteArrayOf(1, 2, 3, 4), 0, 4))
    }

    @Test fun onlyPictureSubtitlesAreInflated() {
        assertEquals(MatroskaCompression.Handling.Inflate, MatroskaCompression.handling("S_HDMV/PGS"))
        assertEquals(MatroskaCompression.Handling.Inflate, MatroskaCompression.handling("S_VOBSUB"))
        assertEquals(MatroskaCompression.Handling.LeaveOut, MatroskaCompression.handling("S_TEXT/UTF8"))
        assertEquals(MatroskaCompression.Handling.LeaveOut, MatroskaCompression.handling("S_TEXT/ASS"))
        assertEquals(MatroskaCompression.Handling.Refuse, MatroskaCompression.handling("V_MPEGH/ISO/HEVC"))
        assertEquals(MatroskaCompression.Handling.Refuse, MatroskaCompression.handling(null))
        assertTrue(MatroskaCompression.isZlib(0x4254, 0))
        assertFalse(MatroskaCompression.isZlib(0x4254, 3))
    }
}

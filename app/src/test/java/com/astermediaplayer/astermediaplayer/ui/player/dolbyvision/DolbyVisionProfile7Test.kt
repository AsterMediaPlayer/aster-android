package com.astermediaplayer.astermediaplayer.ui.player.dolbyvision

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class DolbyVisionProfile7Test {
    /** A Profile 7 RPU as a UHD Blu-ray has: polynomial curves, the NLQ, display metadata with CM v2.9 and v4.0 blocks. */
    private fun profile7Rpu(fel: Boolean, compressedDm: Boolean = false): ByteArray {
        val w = BitWriter(256)
        w.bits(25, 8)
        // Header: rpu_type 2, format 18, vdr_rpu_profile 1, level 0, sequence info.
        w.bits(2, 6); w.bits(18, 11); w.bits(1, 4); w.bits(0, 4); w.bit(true)
        w.bit(false); w.bits(0, 2); w.ue(23); w.bits(1, 2); w.bit(false)
        w.ue(2); w.ue(2); w.ue(4); w.bit(false); w.bits(if (compressedDm) 1 else 0, 3); w.bit(true); w.bit(false)
        w.bit(true); w.bit(false)
        // Mapping: three components of one piece, then the NLQ pivots.
        w.ue(0); w.ue(0); w.ue(0)
        repeat(3) { w.ue(0); w.bits(0, 10); w.bits(1023, 10) }
        w.bits(0, 3); w.bits(0, 10); w.bits(1023, 10)
        w.ue(0); w.ue(0)
        repeat(3) { w.ue(0); w.ue(1); repeat(3) { w.se(1); w.bits(123_456, 23) } }
        repeat(3) {
            if (fel) { w.bits(512, 10); w.ue(0); w.bits(7_000_000, 23); w.ue(0); w.bits(1_000, 23); w.ue(0); w.bits(2_000, 23) }
            else { w.bits(0, 10); w.ue(1); w.bits(0, 23); w.ue(0); w.bits(0, 23); w.ue(0); w.bits(0, 23) }
        }
        // Display metadata.
        w.ue(0); w.ue(0); w.ue(1)
        if (!compressedDm) {
            repeat(9) { w.bits(1000L + it, 16) }; repeat(3) { w.bits(5000L + it, 32) }; repeat(9) { w.bits(2000L + it, 16) }
            w.bits(65535, 16); w.bits(0, 16); w.bits(0, 16); w.bits(0, 32); w.bits(12, 5); w.bits(1, 2); w.bits(0, 2); w.bits(0, 2)
            w.bits(62, 12); w.bits(3079, 12); w.bits(42, 10)
        }
        w.ue(1); w.align(); w.ue(5); w.bits(1, 8); w.bits(0x0102030405L, 40)
        w.ue(1); w.align(); w.ue(5); w.bits(3, 8); w.bits(0x0A0B0C0D0EL, 40)
        w.align()
        val body = w.toByteArray()
        val crc = DoviRpu.crc32(body, 1, body.size)
        val rpu = body + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte(), 0x80.toByte())
        return byteArrayOf(0x7C, 0x01) + DoviRpu.escape(rpu)
    }

    @Test fun aProfile7RpuBecomesProfile81() {
        for (fel in listOf(false, true)) for (compressed in listOf(false, true)) {
            val rpu = profile7Rpu(fel, compressed)
            assertEquals(7, DoviRpu.profileOf(rpu))
            assertEquals(fel, DoviRpu.isFullEnhancementLayer(rpu))
            val converted = DoviRpu.toProfile81(rpu); assertNotNull(converted); converted!!
            // Read back with its new checksum: Profile 8, with nothing more to convert.
            assertEquals(8, DoviRpu.profileOf(converted))
            assertNull(DoviRpu.toProfile81(converted))
        }
    }

    @Test fun somethingElseIsLeftAlone() {
        assertNull(DoviRpu.toProfile81(byteArrayOf(0x7C, 0x01, 25, 8, 9)))
        val broken = profile7Rpu(fel = false).also { it[20] = (it[20] + 1).toByte() }
        assertNull(DoviRpu.profileOf(broken))
        assertNull(DoviRpu.toProfile81(broken))
    }

    @Test fun aFrameLosesItsEnhancementLayer() {
        fun nal(type: Int, vararg body: Int) = byteArrayOf(0, 0, 0, 1, (type shl 1).toByte(), 1) + body.map { it.toByte() }.toByteArray()
        val slice = nal(1, 0xAF, 0x10)
        val el = nal(63, 0x02, 0x01, 0x55)
        val rpu = byteArrayOf(0, 0, 0, 1) + profile7Rpu(fel = true)
        val frame = slice + el + rpu + el
        val stats = DolbyVisionProfile7.Stats()
        val converted = DolbyVisionProfile7.transform(frame, 0, frame.size, DolbyVisionProfile7.Mode.ToProfile81, stats)
        assertEquals(1, stats.converted); assertEquals(true, stats.fel)
        assertTrue(converted.copyOfRange(0, slice.size).contentEquals(slice))
        assertEquals(8, DoviRpu.profileOf(converted.copyOfRange(slice.size + 4, converted.size)))
        val hdr10 = DolbyVisionProfile7.transform(frame, 0, frame.size, DolbyVisionProfile7.Mode.Hdr10, DolbyVisionProfile7.Stats())
        assertTrue(hdr10.contentEquals(slice))
    }

    @Test fun onlyProfile7IsTouched() {
        val p7 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvhe.07.06").build()
        assertEquals(DolbyVisionProfile7.Mode.ToProfile81, DolbyVisionProfile7.modeFor(p7, convert = true, hasProfile8Decoder = true))
        assertEquals(DolbyVisionProfile7.Mode.Hdr10, DolbyVisionProfile7.modeFor(p7, convert = true, hasProfile8Decoder = false))
        assertEquals(DolbyVisionProfile7.Mode.Hdr10, DolbyVisionProfile7.modeFor(p7, convert = false, hasProfile8Decoder = true))
        assertEquals("dvhe.08.06", DolbyVisionProfile7.rewrite(p7, DolbyVisionProfile7.Mode.ToProfile81).codecs)
        assertEquals(MimeTypes.VIDEO_H265, DolbyVisionProfile7.rewrite(p7, DolbyVisionProfile7.Mode.Hdr10).sampleMimeType)
        val p8 = p7.buildUpon().setCodecs("dvhe.08.06").build()
        assertNull(DolbyVisionProfile7.modeFor(p8, convert = true, hasProfile8Decoder = true))
        assertFalse(DolbyVisionProfile7.modeFor(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build(), true, true) != null)
    }

    /** A real Profile 7 stream (Annex B), when one is given: DOVI_SAMPLE in, DOVI_OUT for checking with ffmpeg. Not run otherwise. */
    @Test fun aRealStreamConverts() {
        val path = System.getenv("DOVI_SAMPLE")
        assumeTrue(path != null && File(path).exists())
        val data = File(path!!).readBytes()
        val stats = DolbyVisionProfile7.Stats()
        val out = DolbyVisionProfile7.transform(data, 0, data.size, DolbyVisionProfile7.Mode.ToProfile81, stats)
        System.getenv("DOVI_OUT")?.let { File(it).writeBytes(out) }
        println("converted ${stats.converted}, failed ${stats.failed}, FEL ${stats.fel}")
        assertTrue(stats.converted > 0)
        assertEquals(0, stats.failed)
    }
}

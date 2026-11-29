package com.astermediaplayer.astermediaplayer.ui.player.dolbyvision

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import com.astermediaplayer.astermediaplayer.data.diagnostics.DebugLog
import java.io.EOFException

/**
 * Dolby Vision Profile 7 (UHD Blu-ray's two layers in one track) as something a TV can play. Hardly any Android decoder plays
 * Profile 7 from a file (a MediaTek TV's hung on it), so as each frame is read:
 * - [Mode.ToProfile81]: the enhancement layer (NAL type 63) is dropped and each frame's RPU rewritten as Profile 8.1
 *   ([DoviRpu]), for the device's Profile 8 decoder: real Dolby Vision from the HDR10 base layer, as Kodi, Infuse and
 *   dovi_tool's mode 2 do. Kept where there's a Profile 8 decoder, and turned on in Settings.
 * - [Mode.Hdr10]: the enhancement layer and the RPUs are dropped and the track is plain HEVC: the HDR10 base layer.
 * Anything else passes through untouched.
 */
@UnstableApi
internal object DolbyVisionProfile7 {
    enum class Mode { ToProfile81, Hdr10 }

    /** What to do with a track: null for anything that isn't Dolby Vision Profile 7. */
    fun modeFor(format: Format, convert: Boolean, hasProfile8Decoder: Boolean): Mode? {
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return null
        val codecs = format.codecs ?: return null
        if (!codecs.startsWith("dvhe.07") && !codecs.startsWith("dvh1.07")) return null
        return if (convert && hasProfile8Decoder) Mode.ToProfile81 else Mode.Hdr10
    }

    /** The track as the decoder is told it is: Profile 8 (the level kept), or plain HEVC. */
    fun rewrite(format: Format, mode: Mode): Format = when (mode) {
        Mode.ToProfile81 -> format.buildUpon().setCodecs(format.codecs!!.replaceRange(5, 7, "08")).build()
        Mode.Hdr10 -> format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build()
    }

    /** Counts what happened to the RPUs, for the log. */
    class Stats { var converted = 0; var failed = 0; var fel: Boolean? = null }

    /**
     * One access unit, start code delimited (as Media3's Matroska and MP4 readers give HEVC), with the enhancement layer gone and
     * the RPU converted or dropped. Each NAL unit comes out after a four-byte start code.
     */
    fun transform(sample: ByteArray, from: Int, to: Int, mode: Mode, stats: Stats): ByteArray {
        val out = java.io.ByteArrayOutputStream(to - from)
        var start = nextStartCode(sample, from, to)
        while (start != null) {
            val payload = start.second
            val next = nextStartCode(sample, payload, to)
            var end = next?.first ?: to
            // Zero bytes before the next start code are trailing_zero_8bits (or part of a four-byte start code).
            while (end > payload && sample[end - 1] == 0.toByte()) end--
            if (end > payload) {
                when ((sample[payload].toInt() ushr 1) and 0x3F) {
                    NAL_EL -> Unit
                    NAL_RPU -> if (mode == Mode.ToProfile81) {
                        val rpu = sample.copyOfRange(payload, end)
                        if (stats.fel == null) stats.fel = DoviRpu.isFullEnhancementLayer(rpu)
                        val converted = DoviRpu.toProfile81(rpu)
                        if (converted != null) { stats.converted++; out.write(START_CODE); out.write(converted) } else stats.failed++
                    }
                    else -> { out.write(START_CODE); out.write(sample, payload, end - payload) }
                }
            }
            start = next
        }
        return out.toByteArray()
    }

    /** The next start code at or after [from]: where it starts and where its NAL unit does. */
    private fun nextStartCode(data: ByteArray, from: Int, to: Int): Pair<Int, Int>? {
        var i = from
        while (i + 2 < to) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) return i to i + 3
            i++
        }
        return null
    }

    private const val NAL_RPU = 62
    private const val NAL_EL = 63
    private val START_CODE = byteArrayOf(0, 0, 0, 1)
}

/**
 * The extractors [inner] makes, each watching its video tracks for Dolby Vision Profile 7 ([DolbyVisionProfile7]).
 * [convert]: whether Settings has it become Profile 8.1; [hasProfile8Decoder]: whether this device can play that.
 */
@UnstableApi
internal class DolbyVisionExtractorsFactory(
    private val inner: ExtractorsFactory,
    private val convert: () -> Boolean,
    private val hasProfile8Decoder: () -> Boolean,
) : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = inner.createExtractors().map(::wrap).toTypedArray()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        inner.createExtractors(uri, responseHeaders).map(::wrap).toTypedArray()

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory =
        apply { inner.setSubtitleParserFactory(subtitleParserFactory) }
    @Deprecated("Deprecated in Media3")
    @Suppress("DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory =
        apply { inner.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled) }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory =
        apply { inner.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies) }
    override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory = apply { inner.setParseHagcMetadata(parseHagcMetadata) }

    private fun wrap(extractor: Extractor): Extractor = DolbyVisionExtractor(extractor, convert, hasProfile8Decoder)
}

@UnstableApi
private class DolbyVisionExtractor(
    private val inner: Extractor,
    private val convert: () -> Boolean,
    private val hasProfile8Decoder: () -> Boolean,
) : Extractor {
    private val tracks = mutableListOf<DolbyVisionTrackOutput>()

    override fun sniff(input: ExtractorInput) = inner.sniff(input)
    override fun getSniffFailureDetails() = inner.getSniffFailureDetails()
    override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
    override fun read(input: ExtractorInput, seekPosition: PositionHolder) = inner.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) { tracks.forEach { it.reset() }; inner.seek(position, timeUs) }
    override fun release() { tracks.forEach { it.logStats() }; inner.release() }

    override fun init(output: ExtractorOutput) {
        inner.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val track = output.track(id, type)
                if (type != C.TRACK_TYPE_VIDEO) return track
                return DolbyVisionTrackOutput(track, convert, hasProfile8Decoder).also { tracks += it }
            }
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        })
    }
}

/** A video track's samples, held until each is whole and then rewritten, when the track is Dolby Vision Profile 7; otherwise straight through. */
@UnstableApi
private class DolbyVisionTrackOutput(
    private val out: TrackOutput,
    private val convert: () -> Boolean,
    private val hasProfile8Decoder: () -> Boolean,
) : TrackOutput {
    private var mode: DolbyVisionProfile7.Mode? = null
    private var buffer = ByteArray(0)
    private var size = 0
    private val stats = DolbyVisionProfile7.Stats()
    private var logged = false

    override fun format(format: Format) {
        mode = DolbyVisionProfile7.modeFor(format, convert(), hasProfile8Decoder())
        val m = mode
        if (m != null && !logged) {
            logged = true
            DebugLog.note("Playback", "Dolby Vision Profile 7 (${format.codecs}): ${if (m == DolbyVisionProfile7.Mode.ToProfile81) "converting to Profile 8.1" else "playing its HDR10 base layer"}")
        }
        out.format(if (m != null) DolbyVisionProfile7.rewrite(format, m) else format)
    }

    override fun durationUs(durationUs: Long) = out.durationUs(durationUs)

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (mode == null) return out.sampleData(input, length, allowEndOfInput, sampleDataPart)
        ensure(length)
        val read = input.read(buffer, size, length)
        if (read == C.RESULT_END_OF_INPUT) { if (allowEndOfInput) return C.RESULT_END_OF_INPUT; throw EOFException() }
        size += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (mode == null) { out.sampleData(data, length, sampleDataPart); return }
        ensure(length)
        data.readBytes(buffer, size, length)
        size += length
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val m = mode ?: return out.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        val end = this.size - offset
        val start = end - size
        if (start < 0) { reset(); return }
        val sample = when {
            // Encrypted, the NAL units can't be read: as it came.
            cryptoData != null -> buffer.copyOfRange(start, end)
            // [size of the frame][frame][supplemental data] (an HDR10+ block addition, say): the frame rewritten, its size with it.
            flags and C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA != 0 -> {
                val frameSize = ((buffer[start].toInt() and 0xFF) shl 24) or ((buffer[start + 1].toInt() and 0xFF) shl 16) or
                    ((buffer[start + 2].toInt() and 0xFF) shl 8) or (buffer[start + 3].toInt() and 0xFF)
                val frame = DolbyVisionProfile7.transform(buffer, start + 4, start + 4 + frameSize, m, stats)
                val n = frame.size
                byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + frame +
                    buffer.copyOfRange(start + 4 + frameSize, end)
            }
            else -> DolbyVisionProfile7.transform(buffer, start, end, m, stats)
        }
        out.sampleData(ParsableByteArray(sample), sample.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        out.sampleMetadata(timeUs, flags, sample.size, 0, cryptoData)
        // What came after this sample belongs to the next.
        System.arraycopy(buffer, end, buffer, 0, offset)
        this.size = offset
    }

    fun reset() { size = 0 }

    fun logStats() {
        if (mode == DolbyVisionProfile7.Mode.ToProfile81 && (stats.converted > 0 || stats.failed > 0)) {
            DebugLog.note("Playback", "Dolby Vision Profile 7 (${when (stats.fel) { true -> "FEL"; false -> "MEL"; null -> "layer unknown" }}): ${stats.converted} RPUs converted, ${stats.failed} couldn't be")
        }
    }

    private fun ensure(more: Int) { if (size + more > buffer.size) buffer = buffer.copyOf(maxOf(size + more, buffer.size * 2, 256 * 1024)) }
}

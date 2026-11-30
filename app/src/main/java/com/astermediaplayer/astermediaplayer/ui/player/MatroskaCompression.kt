package com.astermediaplayer.astermediaplayer.ui.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import com.astermediaplayer.astermediaplayer.data.diagnostics.DebugLog
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor
import java.io.EOFException
import java.util.zip.Inflater

/**
 * MKV tracks stored zlib-compressed, which Media3 refuses (it reads only header stripping), failing the whole file: mkvmerge
 * compresses PGS and VobSub subtitles this way by default, so many a Blu-ray remux has them, and each fell back to the
 * server's 8 Mbps transcode. A picture subtitle track's samples are inflated as they're read; a text track is left out (the
 * server sends text subtitles as files of their own). Anything else compressed stays the error it was: video and audio
 * samples are reshaped as they're read, before they could be inflated.
 */
@UnstableApi
internal object MatroskaCompression {
    const val ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254
    const val ID_TRACK_ENTRY = 0xAE
    private const val ZLIB = 0L

    /** What [codecId]'s zlib-compressed track becomes: inflated, left out, or refused. */
    enum class Handling { Inflate, LeaveOut, Refuse }

    fun handling(codecId: String?): Handling = when {
        codecId == null -> Handling.Refuse
        codecId.startsWith("S_TEXT/") -> Handling.LeaveOut
        codecId == "S_HDMV/PGS" || codecId == "S_VOBSUB" || codecId == "S_DVBSUB" -> Handling.Inflate
        else -> Handling.Refuse
    }

    fun isZlib(id: Int, value: Long) = id == ID_CONTENT_COMPRESSION_ALGORITHM && value == ZLIB

    /** A codec id Media3 doesn't read, so the track is passed over. */
    const val LEFT_OUT_CODEC = "S_ASTER/ZLIB_TEXT"

    fun refused(): ParserException = ParserException.createForMalformedContainer("ContentCompAlgo 0 not supported", null)

    /** [inner]'s extractors with its Matroska one (libass's included) replaced by [matroska]'s. */
    fun factory(inner: ExtractorsFactory, matroska: () -> Extractor): ExtractorsFactory = object : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> = replace(inner.createExtractors())
        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            replace(inner.createExtractors(uri, responseHeaders))
        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory =
            apply { inner.setSubtitleParserFactory(subtitleParserFactory) }
        private fun replace(extractors: Array<Extractor>) = extractors.map { if (it is MatroskaExtractor) matroska() else it }.toTypedArray()
    }

    fun note(codecId: String?, handling: Handling) =
        DebugLog.note("Playback", "MKV track $codecId is zlib-compressed: ${when (handling) { Handling.Inflate -> "inflating it"; Handling.LeaveOut -> "left out"; Handling.Refuse -> "can't be read" }}")
}

/** Media3's Matroska extractor, reading zlib-compressed subtitle tracks ([MatroskaCompression]). */
@UnstableApi
internal class ZlibMatroskaExtractor(subtitleParserFactory: SubtitleParser.Factory) : MatroskaExtractor(subtitleParserFactory) {
    private val compressed = HashSet<Track>()

    override fun integerElement(id: Int, value: Long) {
        if (MatroskaCompression.isZlib(id, value)) { compressed += getCurrentTrack(id); return }
        super.integerElement(id, value)
    }

    override fun endMasterElement(id: Int) {
        val track = if (id == MatroskaCompression.ID_TRACK_ENTRY) getCurrentTrack(id).takeIf { it in compressed } else null
        val codecId: String? = track?.codecId
        val handling: MatroskaCompression.Handling? = track?.let { MatroskaCompression.handling(codecId).also { h -> MatroskaCompression.note(codecId, h) } }
        when (handling) {
            MatroskaCompression.Handling.Refuse -> throw MatroskaCompression.refused()
            MatroskaCompression.Handling.LeaveOut -> track!!.codecId = MatroskaCompression.LEFT_OUT_CODEC
            else -> Unit
        }
        super.endMasterElement(id)
        if (track != null) {
            compressed -= track
            val output: TrackOutput? = track.output
            if (handling == MatroskaCompression.Handling.Inflate && output != null) track.output = InflatingTrackOutput(output)
        }
    }
}

/** libass's Matroska extractor (fonts, styled ASS), reading zlib-compressed subtitle tracks too ([MatroskaCompression]). */
@UnstableApi
internal class ZlibAssMatroskaExtractor(subtitleParserFactory: SubtitleParser.Factory, assHandler: AssHandler) :
    AssMatroskaExtractor(subtitleParserFactory, assHandler) {
    private val compressed = HashSet<Track>()

    override fun integerElement(id: Int, value: Long) {
        if (MatroskaCompression.isZlib(id, value)) { compressed += getCurrentTrack(id); return }
        super.integerElement(id, value)
    }

    override fun endMasterElement(id: Int) {
        val track = if (id == MatroskaCompression.ID_TRACK_ENTRY) getCurrentTrack(id).takeIf { it in compressed } else null
        val codecId: String? = track?.codecId
        val handling: MatroskaCompression.Handling? = track?.let { MatroskaCompression.handling(codecId).also { h -> MatroskaCompression.note(codecId, h) } }
        when (handling) {
            MatroskaCompression.Handling.Refuse -> throw MatroskaCompression.refused()
            MatroskaCompression.Handling.LeaveOut -> track!!.codecId = MatroskaCompression.LEFT_OUT_CODEC
            else -> Unit
        }
        super.endMasterElement(id)
        if (track != null) {
            compressed -= track
            val output: TrackOutput? = track.output
            if (handling == MatroskaCompression.Handling.Inflate && output != null) track.output = InflatingTrackOutput(output)
        }
    }
}

/** A track's samples, each held until whole and then inflated. One that won't inflate is dropped. */
@UnstableApi
internal class InflatingTrackOutput(private val out: TrackOutput) : TrackOutput {
    private var buffer = ByteArray(64 * 1024)
    private var size = 0
    private var failed = 0

    override fun format(format: Format) = out.format(format)
    override fun durationUs(durationUs: Long) = out.durationUs(durationUs)

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        ensure(length)
        val read = input.read(buffer, size, length)
        if (read == C.RESULT_END_OF_INPUT) { if (allowEndOfInput) return C.RESULT_END_OF_INPUT; throw EOFException() }
        size += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        ensure(length)
        data.readBytes(buffer, size, length)
        size += length
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val end = this.size - offset
        val start = end - size
        if (start >= 0) {
            val sample = inflate(buffer, start, size)
            if (sample != null) {
                out.sampleData(ParsableByteArray(sample), sample.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
                out.sampleMetadata(timeUs, flags, sample.size, 0, cryptoData)
            } else if (failed++ == 0) DebugLog.note("Playback", "A zlib subtitle sample wouldn't inflate; skipped")
        }
        System.arraycopy(buffer, end, buffer, 0, offset)
        this.size = offset
    }

    private fun ensure(more: Int) { if (size + more > buffer.size) buffer = buffer.copyOf(maxOf(size + more, buffer.size * 2)) }

    companion object {
        /** [length] bytes of zlib data from [from], inflated; null when they aren't zlib. */
        fun inflate(data: ByteArray, from: Int, length: Int): ByteArray? {
            val inflater = Inflater()
            return try {
                inflater.setInput(data, from, length)
                val out = java.io.ByteArrayOutputStream(length * 4)
                val chunk = ByteArray(16 * 1024)
                while (!inflater.finished()) {
                    val n = inflater.inflate(chunk)
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                    out.write(chunk, 0, n)
                }
                if (inflater.finished()) out.toByteArray() else null
            } catch (e: java.util.zip.DataFormatException) {
                null
            } finally {
                inflater.end()
            }
        }
    }
}

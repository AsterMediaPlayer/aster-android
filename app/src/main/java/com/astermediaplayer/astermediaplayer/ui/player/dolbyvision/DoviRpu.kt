package com.astermediaplayer.astermediaplayer.ui.player.dolbyvision

/**
 * A Dolby Vision Profile 7 RPU (the per-frame metadata NAL, type 62) rewritten as Profile 8.1, so a Profile 8 decoder shows the
 * picture as real Dolby Vision from its HDR10 base layer once the enhancement layer is dropped. A port of the part of
 * quietvoid's dovi_tool (`dolby_vision` crate, MIT licence) that its mode 2 uses: `convert_to_p81`, and for a full enhancement
 * layer `remove_mapping` too, since without the layer its mapping curves have nothing to add to. The scene-by-scene trims (the
 * extension blocks) are kept as they are.
 */
internal object DoviRpu {
    /** The RPU NAL ([nal] from its 0x7C01 header, start code emulation bytes in place) as Profile 8.1; null when it isn't Profile 7 or can't be read. */
    fun toProfile81(nal: ByteArray): ByteArray? = runCatching { convert(nal) }.getOrNull()

    /** The Dolby Vision profile the RPU says it is; null when it can't be read (its checksum included). */
    fun profileOf(nal: ByteArray): Int? = runCatching { parse(nal)?.header?.profile }.getOrNull()

    /** Whether the RPU is Profile 7 with a full enhancement layer (FEL), rather than a minimal one (MEL); null when it can't be read. */
    fun isFullEnhancementLayer(nal: ByteArray): Boolean? = runCatching { parse(nal)?.fel }.getOrNull()

    private class Parsed(
        val data: ByteArray, val trailingZeroes: Int,
        val header: Header, val mapping: Mapping?, val dm: DmData?, val remaining: IntRange?,
    ) {
        val fel: Boolean get() = mapping?.fel == true
    }

    private class Header(
        val rpuType: Int, val rpuFormat: Int, val vdrRpuProfile: Int, val vdrRpuLevel: Int, val seqInfo: Boolean,
        val chromaExplicit: Boolean = false, val coefficientDataType: Int = 0, val log2Denom: Long = 0, val normalizedIdc: Int = 0,
        val blFullRange: Boolean = false, val blBitDepthMinus8: Long = 0, val elBitDepthRaw: Long = 0, val vdrBitDepthMinus8: Long = 0,
        val spatialResampling: Boolean = false, val reserved3: Int = 0, val elSpatialResampling: Boolean = false, val disableResidual: Boolean = false,
        val dmPresent: Boolean = false, val usePrev: Boolean = false, val prevId: Long = 0,
    ) {
        val denomLength: Int get() = if (coefficientDataType == 0) log2Denom.toInt() else 32
        val blBitDepth: Int get() = (blBitDepthMinus8 + 8).toInt()
        val elBitDepth: Int get() = ((elBitDepthRaw and 0xFF) + 8).toInt()
        val hasNlqHeader: Boolean get() = rpuFormat and 0x700 == 0 && !disableResidual

        /** `get_dovi_profile`. */
        val profile: Int get() = when {
            vdrRpuProfile == 0 && blFullRange -> 5
            vdrRpuProfile == 1 -> if (elSpatialResampling && !disableResidual) (if (vdrBitDepthMinus8 == 4L) 7 else 4) else 8
            else -> 0
        }
    }

    /** The mapping, kept as the bits it came in: the ids and pivots, then the curves; whether its NLQ makes the layer a full one. */
    private class Mapping(val vdrRpuId: Long, val colorSpace: Long, val chromaIdc: Long, val pivots: IntRange, val curves: IntRange, val fel: Boolean)

    private class DmData(
        val compressed: Boolean, val ids: LongArray, val tail: IntArray?,
        /** The CM v2.9 and (if there) CM v4.0 extension blocks, each block's bits as they came. */
        val blockSets: List<List<IntRange>>,
    )

    private fun convert(nal: ByteArray): ByteArray? {
        val rpu = parse(nal) ?: return null
        if (rpu.header.profile != 7) return null
        val h = rpu.header
        val src = BitReader(rpu.data, rpu.data.size * 8)
        val w = BitWriter(rpu.data.size + 64)
        w.bits(25, 8)
        // The header, as Profile 8.1: no enhancement layer resampling, no residual.
        w.bits(h.rpuType.toLong(), 6); w.bits(h.rpuFormat.toLong(), 11); w.bits(h.vdrRpuProfile.toLong(), 4); w.bits(h.vdrRpuLevel.toLong(), 4); w.bit(h.seqInfo)
        if (h.seqInfo) {
            w.bit(h.chromaExplicit); w.bits(h.coefficientDataType.toLong(), 2)
            if (h.coefficientDataType == 0) w.ue(h.log2Denom)
            w.bits(h.normalizedIdc.toLong(), 2); w.bit(h.blFullRange)
            if (h.rpuFormat and 0x700 == 0) {
                w.ue(h.blBitDepthMinus8); w.ue(h.elBitDepthRaw); w.ue(h.vdrBitDepthMinus8)
                w.bit(h.spatialResampling); w.bits(h.reserved3.toLong(), 3)
                w.bit(false); w.bit(true)
            }
        }
        w.bit(h.dmPresent); w.bit(h.usePrev)
        if (h.usePrev) w.ue(h.prevId)

        rpu.mapping?.let { m ->
            if (m.fel) {
                // remove_mapping: each component a single no-op piece, 0 to 1023.
                w.ue(m.vdrRpuId); w.ue(m.colorSpace); w.ue(m.chromaIdc)
                repeat(3) { w.ue(0); w.bits(0, h.blBitDepth); w.bits(1023, h.blBitDepth) }
                w.ue(0); w.ue(0)
                repeat(3) {
                    w.ue(0); w.ue(0); w.bit(false)
                    for (coefficient in longArrayOf(0, 1)) {
                        if (h.coefficientDataType == 0) w.se(coefficient)
                        w.bits(0, h.denomLength)
                    }
                }
            } else {
                // convert_to_p81: the curves stay; the NLQ goes, and the partitions are one.
                w.copy(src, m.pivots)
                w.ue(0); w.ue(0)
                w.copy(src, m.curves)
            }
        }

        rpu.dm?.let { dm ->
            dm.ids.forEach { w.ue(it) }
            if (!dm.compressed) {
                val t = dm.tail!!
                P81_YCC_TO_RGB.forEach { w.bits(it.toLong(), 16) }
                P81_YCC_OFFSETS.forEach { w.bits(it, 32) }
                P81_RGB_TO_LMS.forEach { w.bits(it.toLong(), 16) }
                // signal_eotf, its three parameters, bit depth; then the colour space (8.1's is 0), chroma format, range and the mastering levels.
                w.bits(t[0].toLong(), 16); w.bits(t[1].toLong(), 16); w.bits(t[2].toLong(), 16); w.bits(t[3].toLong() and 0xFFFFFFFFL, 32); w.bits(t[4].toLong(), 5)
                w.bits(0, 2); w.bits(t[6].toLong(), 2); w.bits(t[7].toLong(), 2); w.bits(t[8].toLong(), 12); w.bits(t[9].toLong(), 12); w.bits(t[10].toLong(), 10)
            }
            for (blocks in dm.blockSets) {
                w.ue(blocks.size.toLong())
                w.align()
                blocks.forEach { w.copy(src, it) }
            }
        }
        w.align()
        rpu.remaining?.let { w.copy(src, it) }

        val body = w.toByteArray()
        val crc = crc32(body, 1, body.size)
        val out = java.io.ByteArrayOutputStream(body.size + 8 + rpu.trailingZeroes)
        out.write(body)
        out.write((crc ushr 24) and 0xFF); out.write((crc ushr 16) and 0xFF); out.write((crc ushr 8) and 0xFF); out.write(crc and 0xFF)
        out.write(0x80)
        repeat(rpu.trailingZeroes) { out.write(0) }
        return byteArrayOf(0x7C, 0x01) + escape(out.toByteArray())
    }

    private fun parse(nal: ByteArray): Parsed? {
        if (nal.size < 27 || nal[0] != 0x7C.toByte() || nal[1] != 0x01.toByte()) return null
        val data = unescape(nal, 2)
        var end = data.size
        while (end > 0 && data[end - 1] == 0.toByte()) end--
        val trailingZeroes = data.size - end
        if (end < 7 || data[end - 1] != 0x80.toByte()) return null
        val crcStart = end - 5
        val received = ((data[crcStart].toInt() and 0xFF) shl 24) or ((data[crcStart + 1].toInt() and 0xFF) shl 16) or
            ((data[crcStart + 2].toInt() and 0xFF) shl 8) or (data[crcStart + 3].toInt() and 0xFF)
        if (received != crc32(data, 1, crcStart)) return null

        val r = BitReader(data, end * 8)
        if (r.bits(8) != 25L) return null
        val header = readHeader(r) ?: return null
        val mapping = if (!header.usePrev) readMapping(r, header) ?: return null else null
        val dm = if (header.dmPresent) readDmData(r, header) ?: return null else null
        while (!r.aligned) if (r.bit()) return null
        val remaining = if (r.available > 40) (r.pos until r.limit - 40).also { r.skip(it.last - it.first + 1) } else null
        if (r.available != 40) return null
        return Parsed(data, trailingZeroes, header, mapping, dm, remaining)
    }

    private fun readHeader(r: BitReader): Header? {
        val rpuType = r.bits(6).toInt()
        if (rpuType != 2) return null
        val rpuFormat = r.bits(11).toInt()
        val profile = r.bits(4).toInt()
        val level = r.bits(4).toInt()
        val seqInfo = r.bit()
        var h = Header(rpuType, rpuFormat, profile, level, seqInfo)
        if (seqInfo) {
            val chroma = r.bit()
            val dataType = r.bits(2).toInt()
            val denom = if (dataType == 0) r.ue() else 0L
            if (dataType > 1) return null
            val normalized = r.bits(2).toInt()
            val full = r.bit()
            h = if (rpuFormat and 0x700 == 0) {
                Header(
                    rpuType, rpuFormat, profile, level, seqInfo, chroma, dataType, denom, normalized, full,
                    blBitDepthMinus8 = r.ue(), elBitDepthRaw = r.ue(), vdrBitDepthMinus8 = r.ue(),
                    spatialResampling = r.bit(), reserved3 = r.bits(3).toInt(), elSpatialResampling = r.bit(), disableResidual = r.bit(),
                )
            } else Header(rpuType, rpuFormat, profile, level, seqInfo, chroma, dataType, denom, normalized, full)
        }
        val dmPresent = r.bit()
        val usePrev = r.bit()
        val prevId = if (usePrev) r.ue() else 0L
        return Header(
            h.rpuType, h.rpuFormat, h.vdrRpuProfile, h.vdrRpuLevel, h.seqInfo, h.chromaExplicit, h.coefficientDataType, h.log2Denom,
            h.normalizedIdc, h.blFullRange, h.blBitDepthMinus8, h.elBitDepthRaw, h.vdrBitDepthMinus8, h.spatialResampling, h.reserved3,
            h.elSpatialResampling, h.disableResidual, dmPresent, usePrev, prevId,
        ).takeIf { it.blBitDepthMinus8 == 2L || !seqInfo }
    }

    private fun readMapping(r: BitReader, h: Header): Mapping? {
        val pivotsStart = r.pos
        val id = r.ue(); val colorSpace = r.ue(); val chroma = r.ue()
        val pieces = IntArray(3)
        for (cmp in 0 until 3) {
            val numPivotsMinus2 = r.ue()
            if (numPivotsMinus2 >= 8) return null
            repeat((numPivotsMinus2 + 2).toInt()) { r.skip(h.blBitDepth) }
            pieces[cmp] = (numPivotsMinus2 + 1).toInt()
        }
        val pivots = pivotsStart until r.pos
        if (h.hasNlqHeader) {
            if (r.bits(3) != 0L) return null
            r.skip(h.blBitDepth * 2)
        }
        r.ue(); r.ue()
        val curvesStart = r.pos
        val dataType0 = h.coefficientDataType == 0
        for (cmp in 0 until 3) repeat(pieces[cmp]) {
            when (r.ue()) {
                0L -> {
                    val order = r.ue()
                    if (order > 1) return null
                    if (order == 0L && r.bit()) return null // linear interpolation: dovi_tool doesn't read it either
                    repeat((order + 2).toInt()) { if (dataType0) r.se(); r.skip(h.denomLength) }
                }
                1L -> {
                    val order = r.bits(2).toInt()
                    if (order > 2) return null
                    if (dataType0) r.se()
                    r.skip(h.denomLength)
                    repeat((order + 1) * 7) { if (dataType0) r.se(); r.skip(h.denomLength) }
                }
                else -> return null
            }
        }
        val curves = curvesStart until r.pos
        var fel = false
        if (h.hasNlqHeader) {
            for (cmp in 0 until 3) {
                val offset = r.bits(h.elBitDepth)
                val inMaxInt = if (dataType0) r.ue() else 1L
                val inMax = r.bits(h.denomLength)
                val slopeInt = if (dataType0) r.ue() else 0L
                val slope = r.bits(h.denomLength)
                val thresholdInt = if (dataType0) r.ue() else 0L
                val threshold = r.bits(h.denomLength)
                // is_mel: everything zero, but vdr_in_max_int one.
                if (offset != 0L || inMaxInt != 1L || inMax != 0L || slopeInt != 0L || slope != 0L || thresholdInt != 0L || threshold != 0L) fel = true
            }
        }
        return Mapping(id, colorSpace, chroma, pivots, curves, fel)
    }

    private fun readDmData(r: BitReader, h: Header): DmData? {
        val compressed = h.reserved3 == 1
        val ids = longArrayOf(r.ue(), r.ue(), r.ue())
        val tail = if (compressed) null else {
            r.skip(9 * 16 + 3 * 32 + 9 * 16)
            intArrayOf(
                r.bits(16).toInt(), r.bits(16).toInt(), r.bits(16).toInt(), r.bits(32).toInt(), r.bits(5).toInt(),
                r.bits(2).toInt(), r.bits(2).toInt(), r.bits(2).toInt(), r.bits(12).toInt(), r.bits(12).toInt(), r.bits(10).toInt(),
            )
        }
        val sets = mutableListOf(readBlocks(r, 13) ?: return null)
        // CM v4.0's blocks follow when there's room for them before the CRC (dovi_tool's 56 bits).
        if (r.available >= 56) sets += readBlocks(r, 14) ?: return null
        return DmData(compressed, ids, tail, sets)
    }

    private fun readBlocks(r: BitReader, max: Int): List<IntRange>? {
        val count = r.ue()
        if (count > max) return null
        while (!r.aligned) if (r.bit()) return null
        return List(count.toInt()) {
            val start = r.pos
            val length = r.ue()
            r.skip(8)
            if (length * 8 > r.available) return null
            r.skip((length * 8).toInt())
            start until r.pos
        }
    }

    private val P81_YCC_TO_RGB = intArrayOf(9574, 0, 13802, 9574, -1540, -5348, 9574, 17610, 0)
    private val P81_YCC_OFFSETS = longArrayOf(16777216, 134217728, 134217728)
    private val P81_RGB_TO_LMS = intArrayOf(7222, 8771, 390, 2654, 12430, 1300, 0, 422, 15962)

    /** dovi_tool's `clear_start_code_emulation_prevention_3_byte`, from [from]. */
    internal fun unescape(data: ByteArray, from: Int): ByteArray {
        val len = data.size - from
        if (len <= 2) return data.copyOfRange(from, data.size)
        val out = java.io.ByteArrayOutputStream(len)
        out.write(data[from].toInt()); out.write(data[from + 1].toInt())
        for (i in from + 2 until data.size) {
            if (!(data[i - 2] == 0.toByte() && data[i - 1] == 0.toByte() && data[i] == 3.toByte())) out.write(data[i].toInt())
        }
        return out.toByteArray()
    }

    /** dovi_tool's `add_start_code_emulation_prevention_3_byte`. */
    internal fun escape(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>(data.size + 16)
        data.forEach { out.add(it) }
        var i = 0
        while (i < out.size) {
            if (i > 2 && out[i - 2] == 0.toByte() && out[i - 1] == 0.toByte() && (out[i].toInt() and 0xFF) <= 3) out.add(i, 3)
            i++
        }
        return out.toByteArray()
    }

    private val CRC_TABLE = IntArray(256) { n ->
        var c = n shl 24
        repeat(8) { c = if (c and 0x80000000.toInt() != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
        c
    }

    /** CRC-32/MPEG-2, as the RPU's checksum is. */
    internal fun crc32(data: ByteArray, from: Int, to: Int): Int {
        var crc = -1
        for (i in from until to) crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
        return crc
    }
}

internal class BitReader(private val data: ByteArray, val limit: Int) {
    var pos = 0
        private set
    val available: Int get() = limit - pos
    val aligned: Boolean get() = pos % 8 == 0

    fun bit(): Boolean {
        require(pos < limit)
        val b = (data[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1
        pos++
        return b == 1
    }

    fun bits(n: Int): Long {
        require(n in 0..64 && pos + n <= limit)
        var v = 0L
        repeat(n) { v = (v shl 1) or (if (bit()) 1L else 0L) }
        return v
    }

    fun skip(n: Int) { require(n >= 0 && pos + n <= limit); pos += n }

    fun ue(): Long {
        var zeros = 0
        while (!bit()) { zeros++; require(zeros < 32) }
        return (1L shl zeros) - 1 + bits(zeros)
    }

    fun se(): Long { val k = ue(); return if (k and 1L == 1L) (k + 1) / 2 else -(k / 2) }

    fun seek(to: Int) { require(to in 0..limit); pos = to }
}

internal class BitWriter(capacity: Int) {
    private var buf = ByteArray(capacity)
    private var pos = 0

    fun bit(on: Boolean) {
        if (pos ushr 3 >= buf.size) buf = buf.copyOf(buf.size * 2)
        if (on) buf[pos ushr 3] = (buf[pos ushr 3].toInt() or (1 shl (7 - (pos and 7)))).toByte()
        pos++
    }

    fun bits(value: Long, n: Int) { for (i in n - 1 downTo 0) bit((value ushr i) and 1L == 1L) }

    fun ue(value: Long) {
        val v = value + 1
        val length = 63 - java.lang.Long.numberOfLeadingZeros(v)
        repeat(length) { bit(false) }
        bits(v, length + 1)
    }

    fun se(value: Long) = ue(if (value > 0) 2 * value - 1 else -2 * value)

    fun align() { while (pos % 8 != 0) bit(false) }

    /** The bits [range] of what [reader] reads, as they are. */
    fun copy(reader: BitReader, range: IntRange) {
        reader.seek(range.first)
        repeat(range.last - range.first + 1) { bit(reader.bit()) }
    }

    fun toByteArray(): ByteArray { check(pos % 8 == 0); return buf.copyOf(pos / 8) }
}

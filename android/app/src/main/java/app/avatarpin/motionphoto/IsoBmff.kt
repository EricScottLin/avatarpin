package app.avatarpin.motionphoto

/**
 * ISO BMFF（MP4/MOV）顶层结构读取。
 *
 * 用途：探测内嵌视频是否可播放（`ftyp` + `moov` + `mdat`）、读出 `mvhd` 时长、
 * 判断音频轨是否还在（“原始声音保留”必须可机器验证，不能只靠听）。
 *
 * 与 Rust `core-rust/crates/isobmff` 同构；两边对同一批 fixtures 的结论必须一致
 * （见 `CrossCheckRustFixturesTest` 与 fixtures/manifest.json 的 expected）。
 */
object IsoBmff {

    data class Box(
        val type: String,
        val start: Long,
        val headerSize: Int,
        val size: Long,
    ) {
        val end: Long get() = start + size
        val dataStart: Long get() = start + headerSize
    }

    data class MovieHeader(val timescale: Long, val duration: Long) {
        /** 时长（毫秒）；时间基非法时为 null。 */
        fun durationMs(): Long? = if (timescale <= 0) null else duration * 1000 / timescale
    }

    /** 读取 [limit] 范围内的 box 头；非法则返回 null。 */
    fun readBox(reader: ByteReader, offset: Long, limit: Long): Box? {
        if (offset + 8 > limit || limit > reader.size) return null
        val size32 = reader.readU32BE(offset)
        val type = String(reader.read(offset + 4, 4), Charsets.ISO_8859_1)
        if (type.length != 4) return null
        val (size, headerSize) = when (size32) {
            0L -> (limit - offset) to 8 // 延伸到父容器末尾
            1L -> {
                if (offset + 16 > limit) return null
                reader.readI64BE(offset + 8) to 16
            }
            else -> size32 to 8
        }
        if (size < headerSize || offset + size > limit) return null
        return Box(type, offset, headerSize, size)
    }

    fun iterate(reader: ByteReader, start: Long, end: Long): List<Box> {
        val out = ArrayList<Box>()
        val limit = minOf(end, reader.size)
        var offset = start
        while (offset + 8 <= limit) {
            val box = readBox(reader, offset, limit) ?: break
            out += box
            offset = box.end
        }
        return out
    }

    fun topLevel(reader: ByteReader): List<Box> = iterate(reader, 0, reader.size)

    /** 是否像可播放的 MP4/MOV（有 moov，且有 ftyp 或 mdat）。 */
    fun looksLikeBmff(reader: ByteReader): Boolean {
        val boxes = topLevel(reader)
        if (boxes.isEmpty()) return false
        val hasMoov = boxes.any { it.type == "moov" }
        val hasFtyp = boxes.any { it.type == "ftyp" }
        val hasMdat = boxes.any { it.type == "mdat" }
        return hasMoov && (hasFtyp || hasMdat)
    }

    fun majorBrand(reader: ByteReader): String? {
        val ftyp = topLevel(reader).firstOrNull { it.type == "ftyp" } ?: return null
        val bytes = reader.read(ftyp.dataStart, 4)
        return if (bytes.size == 4) String(bytes, Charsets.ISO_8859_1) else null
    }

    fun moov(reader: ByteReader): Box? = topLevel(reader).firstOrNull { it.type == "moov" }

    fun movieHeader(reader: ByteReader): MovieHeader? {
        val moov = moov(reader) ?: return null
        val mvhd = iterate(reader, moov.dataStart, moov.end).firstOrNull { it.type == "mvhd" } ?: return null
        val payload = mvhd.end - mvhd.dataStart
        return when (reader.readU8(mvhd.dataStart)) {
            0 -> {
                if (payload < 20) return null
                MovieHeader(
                    timescale = reader.readU32BE(mvhd.dataStart + 12),
                    duration = reader.readU32BE(mvhd.dataStart + 16),
                )
            }
            1 -> {
                if (payload < 32) return null
                MovieHeader(
                    timescale = reader.readU32BE(mvhd.dataStart + 20),
                    duration = reader.readI64BE(mvhd.dataStart + 24),
                )
            }
            else -> null
        }
    }

    /** 各轨道的处理器类型（vide / soun / meta …）。 */
    fun trackHandlers(reader: ByteReader): List<String> {
        val moov = moov(reader) ?: return emptyList()
        val out = ArrayList<String>()
        for (trak in iterate(reader, moov.dataStart, moov.end).filter { it.type == "trak" }) {
            val mdia = iterate(reader, trak.dataStart, trak.end).firstOrNull { it.type == "mdia" } ?: continue
            val hdlr = iterate(reader, mdia.dataStart, mdia.end).firstOrNull { it.type == "hdlr" } ?: continue
            if (hdlr.end - hdlr.dataStart < 12) continue
            out += String(reader.read(hdlr.dataStart + 8, 4), Charsets.ISO_8859_1)
        }
        return out
    }

    /** “原始声音是否保留”的机器检查。 */
    fun hasAudioTrack(reader: ByteReader): Boolean = trackHandlers(reader).contains("soun")

    /** HEIC/AVIF 动态照片的 `mpvd` box。 */
    fun hasMpvdBox(reader: ByteReader): Boolean = topLevel(reader).any { it.type == "mpvd" }
}

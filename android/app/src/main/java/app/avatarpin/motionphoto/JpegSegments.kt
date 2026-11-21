package app.avatarpin.motionphoto

/**
 * JPEG 段解析（只读）。
 *
 * 需要它的原因：动态照片是"标准 JPEG + 尾部 MP4"，要拿到 XMP 必须定位 APP1 段；
 * 要安全改写或重封装必须知道 SOI/EOI 的精确偏移（主图长度），否则导出文件会被
 * 图库当成"损坏的普通照片"。
 *
 * 与 Rust 侧 `core-rust/crates/jpeg` 保持同一套边界定义，两边用同一批 fixtures 交叉验证。
 */
object JpegSegments {

    const val MARKER_SOI = 0xD8
    const val MARKER_EOI = 0xD9
    const val MARKER_SOS = 0xDA
    const val MARKER_APP0 = 0xE0
    const val MARKER_APP1 = 0xE1
    const val MARKER_APP2 = 0xE2
    const val MARKER_COM = 0xFE

    val XMP_APP1_ID: ByteArray = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)

    data class Segment(
        val marker: Int,
        /** 段数据起点（不含 marker 与长度字段）。 */
        val dataOffset: Long,
        val dataLength: Long,
        /** 段起点（marker 所在位置）。 */
        val start: Long,
        /** 段终点（不含）。 */
        val end: Long,
    )

    data class Layout(
        val segments: List<Segment>,
        /** EOI（0xFFD9）起点；未找到为 null（截断/损坏）。 */
        val eoiOffset: Long?,
        val hasSos: Boolean,
    ) {
        /** 主图字节数（SOI…EOI 含两端）。 */
        val primaryLength: Long? get() = eoiOffset?.plus(2)
    }

    fun looksLikeJpeg(reader: ByteReader): Boolean {
        if (reader.size < 4) return false
        val head = reader.read(0, 2)
        return head.size == 2 && (head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xFF) == MARKER_SOI
    }

    class NotJpegException(message: String) : Exception(message)

    /**
     * 解析主图结构。
     *
     * 扫描数据（SOS 之后）按字节搜索 EOI，正确跳过 `0xFF00` 填充与 `RSTn` 标记；
     * 这是唯一可靠的做法，不能简单地对整个文件 `lastIndexOf(FFD9)`（尾部视频里可能碰巧出现）。
     */
    fun parse(reader: ByteReader): Layout {
        if (!looksLikeJpeg(reader)) throw NotJpegException("not a JPEG (missing SOI)")
        val size = reader.size
        val segments = ArrayList<Segment>()
        var hasSos = false
        var i = 2L
        while (i + 1 < size) {
            if (reader.readU8(i) != 0xFF) {
                i += 1
                continue
            }
            // 跳过 0xFF 填充
            var j = i
            while (j < size && reader.readU8(j) == 0xFF) j += 1
            if (j >= size) break
            val marker = reader.readU8(j)
            val segmentStart = j - 1
            when {
                marker == MARKER_SOI -> {
                    i = j + 1
                }
                marker == MARKER_EOI -> return Layout(segments, segmentStart, hasSos)
                // 无长度字段的独立标记
                marker == 0x01 || marker in 0xD0..0xD7 -> i = j + 1
                j + 2 >= size -> break
                else -> {
                    val length = reader.readU16BE(j + 1)
                    if (length < 2) throw IllegalStateException("invalid segment length at $segmentStart")
                    val segmentEnd = j + 1 + length
                    if (segmentEnd > size) throw IllegalStateException("truncated segment at $segmentStart")
                    segments += Segment(
                        marker = marker,
                        dataOffset = j + 3,
                        dataLength = (length - 2).toLong(),
                        start = segmentStart,
                        end = segmentEnd,
                    )
                    if (marker == MARKER_SOS) {
                        hasSos = true
                        val eoi = scanEntropyCoded(reader, segmentEnd)
                        if (eoi != null) return Layout(segments, eoi, hasSos)
                        return Layout(segments, null, hasSos)
                    }
                    i = segmentEnd
                }
            }
        }
        return Layout(segments, null, hasSos)
    }

    /** 在熵编码数据里找真正的 EOI。 */
    private fun scanEntropyCoded(reader: ByteReader, from: Long): Long? {
        val size = reader.size
        var k = from
        val chunk = 1 shl 16
        while (k + 1 < size) {
            val window = reader.read(k, minOf(chunk.toLong(), size - k).toInt())
            var idx = 0
            while (idx + 1 < window.size) {
                if ((window[idx].toInt() and 0xFF) == 0xFF) {
                    val next = window[idx + 1].toInt() and 0xFF
                    when {
                        next == MARKER_EOI -> return k + idx
                        next == 0x00 || next in 0xD0..0xD7 -> idx += 2
                        // 遇到新段（少数编码器在扫描后还有 APPn 等）
                        next in 0xC0..0xFE -> return null
                        else -> idx += 1
                    }
                } else {
                    idx += 1
                }
            }
            // 窗口边界可能把 0xFF 和下一字节切开：回退 1 字节
            k += (window.size - 1).toLong().coerceAtLeast(1)
        }
        return null
    }

    /** 所有 APP1 段中、以 XMP 标识开头的载荷（不含标识头）。 */
    fun extractXmpPayloads(reader: ByteReader): List<ByteArray> = extractXmpPayloads(reader, parse(reader))

    fun extractXmpPayloads(reader: ByteReader, layout: Layout): List<ByteArray> {
        val limit = layout.eoiOffset ?: reader.size
        return layout.segments
            .filter { it.marker == MARKER_APP1 && it.dataOffset + it.dataLength <= limit }
            .mapNotNull { seg ->
                if (seg.dataLength < XMP_APP1_ID.size) return@mapNotNull null
                val head = reader.read(seg.dataOffset, XMP_APP1_ID.size)
                if (!head.contentEquals(XMP_APP1_ID)) return@mapNotNull null
                val payloadStart = seg.dataOffset + XMP_APP1_ID.size
                val payloadLength = seg.dataLength - XMP_APP1_ID.size
                if (payloadLength > Int.MAX_VALUE) null else readFully(reader, payloadStart, payloadLength.toInt())
            }
    }

    /** 主图范围内第一个 XMP 载荷（动态照片元数据一般只有一份）。 */
    fun firstXmpPayload(reader: ByteReader): ByteArray? =
        extractXmpPayloads(reader, parse(reader)).firstOrNull()

    fun firstXmpPayload(reader: ByteReader, layout: Layout): ByteArray? =
        extractXmpPayloads(reader, layout).firstOrNull()

    private fun readFully(reader: ByteReader, position: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val part = reader.read(position + done, minOf(1 shl 16, length - done))
            if (part.isEmpty()) break
            System.arraycopy(part, 0, out, done, part.size)
            done += part.size
        }
        return if (done == length) out else out.copyOf(done)
    }
}

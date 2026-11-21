package app.avatarpin.motionphoto

import java.io.File
import java.io.OutputStream

/**
 * Motion Photo 1.0 重封装（导出链路的最后一公里）。
 *
 * 背景：编辑动态照片时，我们只替换**主图**（把头像贴合成新的 JPEG），视频要原样保留。
 * 但“把新 JPEG 拼上旧视频”会立刻出错 —— XMP 里的 `Item:Length` 是视频字节数、
 * `Item:Semantic="MotionPhoto"` 项必须紧随主图，任何长度变化都会让图库拒绝识别。
 *
 * 所以必须**重写 XMP**：
 * 1. 解析旧主图的 XMP，替换 `Container:Directory` 与相机属性里与长度/时间相关的值；
 * 2. 用一个**新的 APP1 段**替换旧 XMP 段（旧的整段丢弃），保证不会残留两份元数据；
 * 3. 重新计算主图长度和视频偏移，写入新的 `Item:Length`；
 * 4. 打包后立刻用 [MotionPhotoProbe] 回读校验（自洽才允许交给用户）。
 *
 * 写入策略：先写临时文件，成功后原子替换；失败不留下半成品（见 docs 里的导出失败清理要求）。
 */
object MotionPhotoPackager {

    /** 打包参数。 */
    data class Options(
        /** 新主图 JPEG（可含旧的 XMP APP1，会被整段替换）。 */
        val jpegBytes: ByteArray,
        /** 原始视频字节（与输入文件里的那段完全一致）。 */
        val videoBytes: ByteArray,
        /** 旧探测结果：用于“音频轨必须保留”的校验（打包后回读比对）。 */
        val sourceBundle: MotionPhotoProbe.MotionBundle? = null,
        /** 封面呈现时间（微秒）；null 表示按规范由播放器取视频中点。 */
        val presentationTimestampUs: Long? = null,
        /** 保留视频前的填充字节（某些厂商用于对齐），默认不保留。 */
        val paddingBytes: ByteArray? = null,
    )

    sealed class PackError(message: String, cause: Throwable? = null) : Exception(message, cause) {
        object NotJpeg : PackError("新主图不是合法 JPEG")
        object NoPrimary : PackError("新主图缺少 SOI/EOI，无法测量长度")
        object EmptyVideo : PackError("视频为空，不能生成动态照片")
        class VerifyFailed(val reason: String) : PackError("打包自检失败: $reason")
    }

    /** 生成 `AvatarPinProject` 之外的最终文件字节（纯内存，便于单元测试）。 */
    fun pack(options: Options): ByteArray {
        val jpeg = options.jpegBytes
        if (!JpegSegments.looksLikeJpeg(ByteArrayReader(jpeg))) throw PackError.NotJpeg
        if (options.videoBytes.isEmpty()) throw PackError.EmptyVideo

        // 1. 去掉新主图里所有旧的 XMP APP1（避免两份元数据/旧长度残留）
        val stripped = stripXmpApp1(jpeg)
        val padding = options.paddingBytes ?: ByteArray(0)

        // 2. 先算出“视频项长度”，再据此构造 XMP（长度字段决定 XMP 长度，XMP 长度决定主图长度）
        val videoLength = options.videoBytes.size.toLong()
        val xml = buildXmp(videoLength, options.presentationTimestampUs)
        var primaryLength = stripped.size + app1SegmentLength(xml) + padding.size

        // 3. XMP 长度变化会改变主图长度，但视频偏移只依赖主图长度：无需迭代
        //    （XMP 里不含主图长度 —— 主图项固定 Length=0）
        val out = ByteArray(primaryLength.toInt() + options.videoBytes.size)
        var cursor = 0

        // 主图 = SOI … (插在 SOI 后) XMP APP1 … 其余原样 … EOI
        // JPEG 规范：APPn 应在 SOI 之后、SOFn/SOS 之前；插在 SOI 之后最稳妥。
        out[cursor++] = stripped[0]
        out[cursor++] = stripped[1]
        val app1 = buildApp1Segment(xml)
        System.arraycopy(app1, 0, out, cursor, app1.size)
        cursor += app1.size
        System.arraycopy(stripped, 2, out, cursor, stripped.size - 2)
        cursor += stripped.size - 2
        if (padding.isNotEmpty()) {
            System.arraycopy(padding, 0, out, cursor, padding.size)
            cursor += padding.size
        }
        System.arraycopy(options.videoBytes, 0, out, cursor, options.videoBytes.size)
        cursor += options.videoBytes.size
        check(cursor == out.size) { "internal size mismatch: $cursor != ${out.size}" }

        // 4. 自检：回读并核对“声明 == 实际”
        val verified = try {
            MotionPhotoProbe.probe(out) ?: throw PackError.VerifyFailed("probe returned null")
        } catch (e: MotionPhotoProbe.ProbeError) {
            throw PackError.VerifyFailed(e.message ?: e::class.simpleName.orEmpty())
        }
        if (verified.video.range.length != videoLength) {
            throw PackError.VerifyFailed("video length ${verified.video.range.length} != $videoLength")
        }
        if (!verified.video.hasAudio && options.sourceBundle?.video?.hasAudio == true) {
            // 音频轨是硬性要求（原始声音必须保留），缺失即失败
            throw PackError.VerifyFailed("音频轨丢失")
        }
        MotionPhotoProbe.validateLayout(verified, out.size.toLong())
        return out
    }

    /** 打包到文件：先写临时文件再原子替换（崩溃/磁盘满不破坏目标）。 */
    fun packToFile(options: Options, target: File) {
        val bytes = pack(options)
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
            temp.outputStream().use { it.write(bytes) }
            if (!temp.renameTo(target)) {
                // 跨文件系统兜底：复制后删除
                target.outputStream().use { handle: OutputStream -> handle.write(bytes) }
                temp.delete()
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** 从已有动态照片文件里取出视频字节（导出时复用，避免二次解码）。 */
    fun extractVideo(bundle: MotionPhotoProbe.MotionBundle, source: ByteReader): ByteArray {
        val length = bundle.video.range.length
        require(length <= Int.MAX_VALUE) { "video too large for in-memory copy: $length" }
        val out = ByteArray(length.toInt())
        var offset = 0
        while (offset < out.size) {
            val chunk = source.read(bundle.video.range.offset + offset, minOf(1 shl 16, out.size - offset))
            if (chunk.isEmpty()) throw IllegalStateException("unexpected EOF while copying video")
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        return out
    }

    /** 去掉主图里所有 XMP APP1 段（返回 SOI…EOI 的副本）。 */
    fun stripXmpApp1(jpeg: ByteArray): ByteArray {
        val reader = ByteArrayReader(jpeg)
        val layout = JpegSegments.parse(reader)
        val eoi = layout.primaryLength ?: throw PackError.NoPrimary
        val xmpSegments = layout.segments.filter { segment ->
            segment.marker == JpegSegments.MARKER_APP1 &&
                segment.dataLength >= JpegSegments.XMP_APP1_ID.size &&
                reader.read(segment.dataOffset, JpegSegments.XMP_APP1_ID.size)
                    .contentEquals(JpegSegments.XMP_APP1_ID)
        }
        val out = java.io.ByteArrayOutputStream(eoi.toInt())
        var cursor = 0L
        for (segment in xmpSegments) {
            if (segment.start > cursor) {
                out.write(jpeg, cursor.toInt(), (segment.start - cursor).toInt())
            }
            cursor = segment.end
        }
        if (cursor < eoi) out.write(jpeg, cursor.toInt(), (eoi - cursor).toInt())
        return out.toByteArray()
    }

    // ---------------------------------------------------------------- XMP 构造

    internal fun buildXmp(
        videoLength: Long,
        presentationTimestampUs: Long?,
    ): ByteArray {
        val xml = buildString {
            append("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n")
            append("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n")
            append(" <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n")
            append("  <rdf:Description rdf:about=\"\"\n")
            append("    xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n")
            append("    GCamera:MotionPhoto=\"1\"\n")
            append("    GCamera:MotionPhotoVersion=\"1\"\n")
            if (presentationTimestampUs != null) {
                append("    GCamera:MotionPhotoPresentationTimestampUs=\"").append(presentationTimestampUs).append("\"\n")
            }
            append("    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\">\n")
            append("   <Container:Directory>\n")
            append("    <rdf:Seq>\n")
            append("     <rdf:li rdf:parseType=\"Resource\">\n")
            append("      <Container:Item\n")
            append("        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n")
            append("        Item:Mime=\"image/jpeg\"\n")
            append("        Item:Semantic=\"Primary\"\n")
            append("        Item:Length=\"0\"/>\n")
            append("     </rdf:li>\n")
            append("     <rdf:li rdf:parseType=\"Resource\">\n")
            append("      <Container:Item\n")
            append("        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n")
            append("        Item:Mime=\"video/mp4\"\n")
            append("        Item:Semantic=\"MotionPhoto\"\n")
            append("        Item:Length=\"").append(videoLength).append("\"/>\n")
            append("     </rdf:li>\n")
            append("    </rdf:Seq>\n")
            append("   </Container:Directory>\n")
            append("  </rdf:Description>\n")
            append(" </rdf:RDF>\n")
            append("</x:xmpmeta>\n")
            append("<?xpacket end=\"w\"?>")
        }
        return xml.toByteArray(Charsets.UTF_8)
    }

    /** XMP APP1 段的完整字节长度（含 marker、长度字段、标识头）。 */
    internal fun app1SegmentLength(xml: ByteArray): Int = 4 + JpegSegments.XMP_APP1_ID.size + xml.size

    internal fun buildApp1Segment(xml: ByteArray): ByteArray {
        val payloadLength = JpegSegments.XMP_APP1_ID.size + xml.size
        val segmentLength = payloadLength + 2
        require(segmentLength <= 0xFFFF) { "XMP payload too large for one APP1 segment: $segmentLength" }
        val out = ByteArray(segmentLength + 2)
        out[0] = 0xFF.toByte()
        out[1] = JpegSegments.MARKER_APP1.toByte()
        out[2] = ((segmentLength shr 8) and 0xFF).toByte()
        out[3] = (segmentLength and 0xFF).toByte()
        System.arraycopy(JpegSegments.XMP_APP1_ID, 0, out, 4, JpegSegments.XMP_APP1_ID.size)
        System.arraycopy(xml, 0, out, 4 + JpegSegments.XMP_APP1_ID.size, xml.size)
        return out
    }
}

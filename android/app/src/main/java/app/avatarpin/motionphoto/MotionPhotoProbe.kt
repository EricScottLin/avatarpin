package app.avatarpin.motionphoto

import java.io.File

/**
 * 动态照片统一探测（Android 侧实现）。
 *
 * 与 Rust `core-rust/crates/probe` 是**同一套判定规则的两份实现**，用途不同：
 * - Android：导入时决定“这是什么格式、能否安全编辑/导出”；
 * - Rust：后续作为跨平台单一真相源（静态库），并给 iOS 复用。
 *
 * 判定原则（详见 docs/FORMAT_RESEARCH.md）：
 * 1. 不信任 XMP 声明的长度：Container Directory 的 `Length` 必须与真实文件布局完全自洽；
 * 2. 声明是动态照片但结构不合法 → 返回错误，**绝不**静默当成普通照片导出（会丢视频）；
 * 3. 普通 JPEG → `null`（不是动态照片）；
 * 4. HEIC/AVIF 的 `mpvd` 动态照片明确报“不支持”，避免用户以为能导出。
 */
object MotionPhotoProbe {

    enum class FormatFamily(val wireName: String) {
        /** Apple Live Photo（JPEG/HEIC + MOV 配对）。只有配对信息时才会出现。 */
        APPLE_LIVE_PHOTO("appleLivePhoto"),

        /** Google Motion Photo 1.0（标准 XMP Container Directory）。 */
        STANDARD_MOTION_PHOTO("standardMotionPhoto"),

        /** 传统 MicroVideo（小米早期等）。 */
        LEGACY_MOTION_PHOTO("legacyMotionPhoto"),

        /** 厂商双文件（JPG + MP4）。 */
        PAIRED_FILES("pairedFiles"),

        /** 有厂商线索但结构未验证。 */
        VENDOR_UNKNOWN("vendorUnknown"),

        /** 普通静止图片。 */
        STILL_IMAGE("stillImage"),
        ;

        companion object {
            fun fromWire(name: String): FormatFamily? = entries.firstOrNull { it.wireName == name }
        }
    }

    enum class ImageContainer(val wireName: String) {
        JPEG("jpeg"),
        HEIC("heic"),
        AVIF("avif"),
        PNG("png"),
        UNKNOWN("unknown"),
    }

    enum class VideoContainer(val wireName: String) {
        MP4("mp4"),
        QUICKTIME("quicktime"),
        UNKNOWN("unknown"),
        ;

        companion object {
            fun fromBrand(brand: String?): VideoContainer = when {
                brand == null -> UNKNOWN
                brand.startsWith("qt") -> QUICKTIME
                else -> MP4
            }
        }
    }

    data class ByteRange(val offset: Long, val length: Long) {
        val end: Long get() = offset + length
    }

    data class VideoData(
        val range: ByteRange,
        val container: VideoContainer,
        /** 视频时长（毫秒）；读不到 mvhd 时为 null（上层必须标记“未验证”）。 */
        val durationMs: Long?,
        val hasAudio: Boolean,
        val trackHandlers: List<String> = emptyList(),
    )

    data class CoverTiming(
        /** XMP 显式给出的呈现时间戳（微秒）。 */
        val presentationUs: Long?,
        /** 封面定格时刻（毫秒）：有显式时间戳用它，否则按规范取视频中点。 */
        val coverMs: Long,
    )

    data class MotionBundle(
        val family: FormatFamily,
        val imageContainer: ImageContainer,
        val primary: ByteRange,
        /** 主图之后、视频之前的填充字节。 */
        val padding: ByteRange,
        val video: VideoData,
        val cover: CoverTiming,
        /** 尾部未被声明的字节数（>0 说明封装不干净）。 */
        val trailingUnclaimed: Long,
        val vendorHints: List<String> = emptyList(),
        /** 文件总字节数（用于自检）。 */
        val totalBytes: Long,
    ) {
        /** 主图与视频之外的额外字节（填充 + 未声明）。 */
        val overheadBytes: Long get() = padding.length + trailingUnclaimed
    }

    /** 探测失败的原因。全部都可以直接翻译成用户可读提示。 */
    sealed class ProbeError(message: String) : Exception(message) {
        object Empty : ProbeError("文件为空")
        class UnsupportedContainer(val what: String) : ProbeError("不支持的容器: $what")
        object BadContainerDirectory : ProbeError("动态照片容器目录损坏（Container Directory 非法）")
        class LengthMismatch(val declared: Long, val actual: Long) :
            ProbeError("声明的长度 $declared 与实际文件 $actual 不一致")
        class BadVideo(val reason: String) : ProbeError("内嵌视频不可播放: $reason")
        object NoVideoData : ProbeError("声明是动态照片，但找不到视频数据")
        object BadPrimaryImage : ProbeError("主图（JPEG）结构损坏")
    }

    /** 从字节数组探测（测试与小图用）。 */
    fun probe(bytes: ByteArray): MotionBundle? = probe(ByteArrayReader(bytes))

    /** 从文件探测（只读；不会加载整个文件）。 */
    fun probe(file: File): MotionBundle? = JpegSegmentsProbeUtil.withFile(file) { probe(it) }

    /** 核心探测逻辑；[reader] 不会被关闭。 */
    fun probe(reader: ByteReader): MotionBundle? {
        if (reader.size < 4) throw ProbeError.Empty
        return when (detectContainer(reader)) {
            ImageContainer.UNKNOWN -> throw ProbeError.UnsupportedContainer("未知文件头")
            ImageContainer.HEIC, ImageContainer.AVIF, ImageContainer.PNG -> {
                if (IsoBmff.hasMpvdBox(reader)) {
                    throw ProbeError.UnsupportedContainer("HEIC/AVIF 动态照片（mpvd）")
                }
                null
            }
            ImageContainer.JPEG -> probeJpeg(reader)
        }
    }

    fun detectContainer(reader: ByteReader): ImageContainer {
        if (reader.size < 12) {
            return if (JpegSegments.looksLikeJpeg(reader)) ImageContainer.JPEG else ImageContainer.UNKNOWN
        }
        if (JpegSegments.looksLikeJpeg(reader)) return ImageContainer.JPEG
        val head = reader.read(0, 12)
        if (head.size == 12 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp") {
            return when (String(head, 8, 4, Charsets.ISO_8859_1)) {
                "heic", "heix", "hevc", "hevx", "mif1", "msf1" -> ImageContainer.HEIC
                "avif", "avis" -> ImageContainer.AVIF
                else -> ImageContainer.HEIC
            }
        }
        if (head.size >= 4 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() &&
            head[2] == 'N'.code.toByte() && head[3] == 'G'.code.toByte()
        ) {
            return ImageContainer.PNG
        }
        return ImageContainer.UNKNOWN
    }

    private fun probeJpeg(reader: ByteReader): MotionBundle? {
        val layout = try {
            JpegSegments.parse(reader)
        } catch (e: JpegSegments.NotJpegException) {
            throw ProbeError.BadPrimaryImage
        } catch (e: IllegalStateException) {
            throw ProbeError.BadPrimaryImage
        }
        val primaryLength = layout.primaryLength ?: throw ProbeError.BadPrimaryImage
        if (primaryLength < 4) throw ProbeError.BadPrimaryImage
        val total = reader.size
        val trailingLength = total - primaryLength

        val xmp = JpegSegments.firstXmpPayload(reader, layout)?.let { Xmp.parse(it) } ?: Xmp.Info()
        val vendorHints = xmp.vendorHints().toMutableList()

        val claimsStandard = xmp.isStandardMotionPhoto
        val claimsLegacy = xmp.isLegacyMicroVideo
        val hasDirectory = xmp.containerItems.isNotEmpty()
        if (!claimsStandard && !claimsLegacy && !hasDirectory) {
            return null // 普通照片
        }
        if (trailingLength <= 0) throw ProbeError.NoVideoData

        if (hasDirectory) {
            return probeStandard(reader, primaryLength, total, xmp, vendorHints)
        }
        if (claimsStandard) throw ProbeError.BadContainerDirectory
        return probeLegacy(reader, primaryLength, total, xmp, vendorHints)
    }

    private fun probeStandard(
        reader: ByteReader,
        primaryLength: Long,
        total: Long,
        xmp: Xmp.Info,
        vendorHints: MutableList<String>,
    ): MotionBundle {
        val items = xmp.containerItems
        val primaryItem = items.first()
        if (!primaryItem.isPrimary || !primaryItem.isLengthZero) throw ProbeError.BadContainerDirectory
        val videoIndex = items.indexOfFirst { it.isVideo }
        if (videoIndex < 0) throw ProbeError.NoVideoData
        val videoItem = items[videoIndex]
        val videoLength = videoItem.length ?: throw ProbeError.BadContainerDirectory
        if (videoLength <= 0) throw ProbeError.NoVideoData

        val paddingLength = (1 until videoIndex).sumOf { items[it].length ?: 0L }
        val videoOffset = primaryLength + paddingLength
        if (videoOffset + videoLength > total) {
            throw ProbeError.LengthMismatch(videoOffset + videoLength, total)
        }
        val declaredAfter = items.drop(videoIndex + 1).sumOf { it.length ?: 0L }
        val actualAfter = total - (videoOffset + videoLength)
        if (declaredAfter != actualAfter) {
            throw ProbeError.LengthMismatch(videoOffset + videoLength + declaredAfter, total)
        }

        val video = readVideo(reader, videoOffset, videoLength)
        for (item in items.drop(videoIndex + 1)) {
            when (item.semantic) {
                "GainMap" -> vendorHints.add("hdr-gain-map")
                "Padding" -> Unit
                else -> vendorHints.add("extra-item:" + item.semantic)
            }
        }
        return MotionBundle(
            family = FormatFamily.STANDARD_MOTION_PHOTO,
            imageContainer = ImageContainer.JPEG,
            primary = ByteRange(0, primaryLength),
            padding = ByteRange(primaryLength, paddingLength),
            video = video,
            cover = CoverTiming(
                presentationUs = xmp.presentationTimestampUs,
                coverMs = coverMs(video.durationMs, xmp.presentationTimestampUs),
            ),
            trailingUnclaimed = actualAfter - declaredAfter,
            vendorHints = vendorHints,
            totalBytes = total,
        )
    }

    private fun probeLegacy(
        reader: ByteReader,
        primaryLength: Long,
        total: Long,
        xmp: Xmp.Info,
        vendorHints: MutableList<String>,
    ): MotionBundle {
        val videoLength = xmp.microVideoVideoLength ?: throw ProbeError.NoVideoData
        val trailingLength = total - primaryLength
        if (videoLength <= 0 || videoLength > trailingLength) {
            throw ProbeError.LengthMismatch(videoLength, trailingLength)
        }
        val videoOffset = total - videoLength
        val paddingLength = trailingLength - videoLength
        vendorHints.add("legacy MicroVideo")
        val video = readVideo(reader, videoOffset, videoLength)
        return MotionBundle(
            family = FormatFamily.LEGACY_MOTION_PHOTO,
            imageContainer = ImageContainer.JPEG,
            primary = ByteRange(0, primaryLength),
            padding = ByteRange(primaryLength, paddingLength),
            video = video,
            cover = CoverTiming(
                presentationUs = xmp.presentationTimestampUs,
                coverMs = coverMs(video.durationMs, xmp.presentationTimestampUs),
            ),
            trailingUnclaimed = 0,
            vendorHints = vendorHints,
            totalBytes = total,
        )
    }

    private fun readVideo(reader: ByteReader, offset: Long, length: Long): VideoData {
        val region = SliceReader(reader, offset, length)
        if (!IsoBmff.looksLikeBmff(region)) throw ProbeError.BadVideo("not ISO BMFF (缺少 moov)")
        val handlers = IsoBmff.trackHandlers(region)
        return VideoData(
            range = ByteRange(offset, length),
            container = VideoContainer.fromBrand(IsoBmff.majorBrand(region)),
            durationMs = IsoBmff.movieHeader(region)?.durationMs(),
            hasAudio = handlers.contains("soun"),
            trackHandlers = handlers,
        )
    }

    /** 封面时刻：显式时间戳优先，否则取视频中点（规范回退）。 */
    fun coverMs(durationMs: Long?, presentationUs: Long?): Long = when {
        presentationUs != null -> presentationUs / 1000
        durationMs != null -> durationMs / 2
        else -> 0
    }

    /** 自检：探测结果与文件实际布局是否自洽（导出后立刻调用）。 */
    fun validateLayout(bundle: MotionBundle, actualTotalBytes: Long) {
        val end = maxOf(bundle.primary.end, bundle.video.range.end)
        val declared = end + bundle.trailingUnclaimed
        if (declared != actualTotalBytes) throw ProbeError.LengthMismatch(declared, actualTotalBytes)
        if (bundle.video.range.offset < bundle.primary.end) throw ProbeError.BadContainerDirectory
        if (bundle.padding.offset != bundle.primary.end) throw ProbeError.BadContainerDirectory
    }
}

/** 把 [parent] 的 `[offset, offset+length)` 视作一个独立文件，用于内嵌视频解析。 */
class SliceReader(private val parent: ByteReader, private val offset: Long, length: Long) : ByteReader {
    override val size: Long = length

    override fun read(position: Long, length: Int): ByteArray {
        if (position < 0 || position >= size) return ByteArray(0)
        val want = minOf(length.toLong(), size - position)
        return parent.read(offset + position, want.toInt())
    }

    override fun close() = Unit
}

internal object JpegSegmentsProbeUtil {
    fun <T> withFile(file: File, block: (ByteReader) -> T): T = FileReader(file).use(block)
}

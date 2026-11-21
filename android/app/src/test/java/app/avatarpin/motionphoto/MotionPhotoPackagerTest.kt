package app.avatarpin.motionphoto

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * [MotionPhotoPackager] 与导出流水线的结构层测试。
 *
 * 这里验证的是"不依赖设备的硬结论"：
 * - 打包后的字节能被自己的探测实现重新解析（长度字段、XMP 内容自洽）；
 * - 原始视频字节被**逐字保留**（不发生重新编码）；
 * - 音频轨在打包后仍存在；旧 XMP 被替换而不是叠加；
 * - 失败路径给出明确错误，而不是写出坏文件。
 *
 * 真机行为（图库能否播放、声音是否同步）属于 D 类验收，见 `docs/reports/ANDROID_DEVICE_REPORT.md`。
 */
class MotionPhotoPackagerTest {

    private val tempDirs = ArrayList<File>()

    private val VIDEO_FIRST_BOX = byteArrayOf(
        0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
    )

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun tempDir(): File {
        val dir = Files.createTempDirectory("packager-test").toFile()
        tempDirs += dir
        return dir
    }

    @Test
    fun `packed standard motion photo is parseable and keeps the video verbatim`() {
        val fixture = MotionPhotoFixtures.standard()
        val probe = MotionPhotoProbe.probe(fixture)!!
        val video = fixture.copyOfRange(probe.video.range.offset.toInt(), (probe.video.range.offset + probe.video.range.length).toInt())
        val oldJpeg = fixture.copyOfRange(0, indexOf(fixture, VIDEO_FIRST_BOX).let { if (it > 0) it else 0 })
        val newJpeg = MotionPhotoFixtures.jpeg(width = 64, height = 64, grey = 0x33)

        val packed = MotionPhotoPackager.pack(
            MotionPhotoPackager.Options(
                jpegBytes = newJpeg,
                videoBytes = video,
                sourceBundle = probe,
                // 显式沿用源封面时间：默认值是 null（由播放器取中点），只有导出流水线
                // 才会把 probe 的时间戳传进来
                presentationTimestampUs = probe.cover.presentationUs,
            ),
        )
        val reparsed = MotionPhotoProbe.probe(packed)
        assertNotNull("打包结果必须能被自己识别", reparsed)
        reparsed!!
        assertEquals(MotionPhotoProbe.FormatFamily.STANDARD_MOTION_PHOTO, reparsed.family)
        assertEquals(probe.cover.presentationUs, reparsed.cover.presentationUs)
        assertEquals(probe.video.hasAudio, reparsed.video.hasAudio)
        assertEquals(video.size.toLong(), reparsed.video.range.length)
        assertArrayEquals(
            "视频字节必须原样搬运（不得重新编码）",
            video,
            packed.copyOfRange(reparsed.video.range.offset.toInt(), (reparsed.video.range.offset + reparsed.video.range.length).toInt()),
        )
        // 新主图必须真的是新主图：主图区段里能找到传入的 JPEG 的像素数据段，
        // 且不含原始夹具的主图特征（不同灰阶 → 熵编码数据不同）
        val primaryBytes = packed.copyOfRange(reparsed.primary.offset.toInt(), (reparsed.primary.offset + reparsed.primary.length).toInt())
        assertTrue("主图区段应包含新 JPEG 的扫描数据", indexOf(primaryBytes, scanData(newJpeg)) >= 0)
        assertTrue("主图区段不应保留旧 JPEG 的扫描数据", indexOf(primaryBytes, scanData(oldJpeg)) < 0)
        // 旧 XMP 不能残留两份
        assertEquals(1, countXmpApp1(packed))
    }

    @Test
    fun `audio track survives a rewrite of a short video`() {
        val fixture = MotionPhotoFixtures.standard(audio = true)
        val probe = MotionPhotoProbe.probe(fixture)!!
        assertTrue("夹具应带音轨", probe.video.hasAudio)
        val video = fixture.copyOfRange(probe.video.range.offset.toInt(), (probe.video.range.offset + probe.video.range.length).toInt())
        val packed = MotionPhotoPackager.pack(
            MotionPhotoPackager.Options(
                jpegBytes = MotionPhotoFixtures.jpeg(width = 32, height = 40, grey = 0x44),
                videoBytes = video,
                sourceBundle = probe,
                presentationTimestampUs = probe.cover.presentationUs,
            ),
        )
        val reparsed = MotionPhotoProbe.probe(packed)!!
        assertTrue("重写后音频轨必须仍在（否则用户会丢声音）", reparsed.video.hasAudio)
    }

    @Test
    fun `legacy micro-video source is rewritten as standard motion photo`() {
        val fixture = MotionPhotoFixtures.microVideo()
        val probe = MotionPhotoProbe.probe(fixture)!!
        assertEquals(MotionPhotoProbe.FormatFamily.LEGACY_MOTION_PHOTO, probe.family)
        val packed = MotionPhotoPackager.pack(
            MotionPhotoPackager.Options(
                jpegBytes = MotionPhotoFixtures.jpeg(width = 48, height = 48, grey = 0x55),
                videoBytes = fixture.copyOfRange(probe.video.range.offset.toInt(), (probe.video.range.offset + probe.video.range.length).toInt()),
                sourceBundle = probe,
                presentationTimestampUs = probe.cover.presentationUs,
            ),
        )
        val reparsed = MotionPhotoProbe.probe(packed)!!
        assertEquals(
            "旧 MicroVideo 必须升级成标准 Motion Photo 1.0（否则新图库不认识）",
            MotionPhotoProbe.FormatFamily.STANDARD_MOTION_PHOTO,
            reparsed.family,
        )
        assertEquals(probe.cover.presentationUs, reparsed.cover.presentationUs)
    }

    @Test
    fun `packing rejects non-jpeg and empty input`() {
        val probe = MotionPhotoProbe.probe(MotionPhotoFixtures.standard())!!
        val video = byteArrayOf(1, 2, 3, 4)
        try {
            MotionPhotoPackager.pack(
                MotionPhotoPackager.Options(jpegBytes = "not a jpeg".toByteArray(), videoBytes = video, sourceBundle = probe),
            )
            fail("non-JPEG must be rejected")
        } catch (expected: MotionPhotoPackager.PackError.NotJpeg) {
            assertTrue(expected.message!!.isNotEmpty())
        }
        try {
            MotionPhotoPackager.pack(
                MotionPhotoPackager.Options(
                    jpegBytes = MotionPhotoFixtures.jpeg(width = 8, height = 8, grey = 0x11),
                    videoBytes = ByteArray(0),
                    sourceBundle = probe,
                ),
            )
            fail("empty video must be rejected")
        } catch (expected: MotionPhotoPackager.PackError.EmptyVideo) {
            assertTrue(expected.message!!.isNotEmpty())
        }
    }

    @Test
    fun `packToFile writes atomically and leaves no temp files`() {
        val dir = tempDir()
        val fixture = MotionPhotoFixtures.standard()
        val probe = MotionPhotoProbe.probe(fixture)!!
        val video = fixture.copyOfRange(probe.video.range.offset.toInt(), (probe.video.range.offset + probe.video.range.length).toInt())
        val target = File(dir, "out.jpg")
        MotionPhotoPackager.packToFile(
            MotionPhotoPackager.Options(
                jpegBytes = MotionPhotoFixtures.jpeg(width = 16, height = 16, grey = 0x22),
                videoBytes = video,
                sourceBundle = probe,
            ),
            target,
        )
        assertTrue(target.exists() && target.length() > 0)
        assertNotNull("写出的文件必须仍可解析", MotionPhotoProbe.probe(target))
        assertEquals("不得残留 .part 临时文件", 1, dir.listFiles()!!.size)
    }

    @Test
    fun `presentation timestamp override is honoured`() {
        val fixture = MotionPhotoFixtures.standard()
        val probe = MotionPhotoProbe.probe(fixture)!!
        val video = fixture.copyOfRange(probe.video.range.offset.toInt(), (probe.video.range.offset + probe.video.range.length).toInt())
        val packed = MotionPhotoPackager.pack(
            MotionPhotoPackager.Options(
                jpegBytes = MotionPhotoFixtures.jpeg(width = 16, height = 16, grey = 0x22),
                videoBytes = video,
                sourceBundle = probe,
                presentationTimestampUs = 1_234_000L,
            ),
        )
        val reparsed = MotionPhotoProbe.probe(packed)!!
        assertEquals(1_234_000L, reparsed.cover.presentationUs)
        assertEquals(1_234L, reparsed.cover.coverMs)
    }

    @Test
    fun `preflight reports non motion photos and duration problems`() {
        val dir = tempDir()
        val plain = File(dir, "plain.jpg").apply { writeBytes(MotionPhotoFixtures.plain()) }
        assertEquals("这不是动态照片，只能导出为普通照片", MotionPhotoExporter.preflight(plain))
        val motion = File(dir, "motion.jpg").apply { writeBytes(MotionPhotoFixtures.standard()) }
        assertNull("可导出的样本不应有警告", MotionPhotoExporter.preflight(motion))
    }

    @Test
    fun `copyRange extracts exactly the video bytes and fails on truncated input`() {
        val dir = tempDir()
        val fixture = MotionPhotoFixtures.standard()
        val source = File(dir, "source.jpg").apply { writeBytes(fixture) }
        val probe = MotionPhotoProbe.probe(fixture)!!
        val video = File(dir, "video.mp4")
        MotionPhotoExporter.copyRange(source, video, probe.video.range.offset, probe.video.range.length)
        assertEquals(probe.video.range.length, video.length())
        assertArrayEquals(
            fixture.copyOfRange(probe.video.range.offset.toInt(), (probe.video.range.offset + probe.video.range.length).toInt()),
            video.readBytes(),
        )

        val truncated = File(dir, "truncated.jpg").apply { writeBytes(fixture.copyOfRange(0, (probe.video.range.offset + 8).toInt())) }
        try {
            MotionPhotoExporter.copyRange(truncated, File(dir, "x.mp4"), probe.video.range.offset, probe.video.range.length)
            fail("truncated source must fail loudly")
        } catch (expected: MotionPhotoExporter.ExportError.Io) {
            assertTrue(expected.message!!.contains("截断"))
        }
    }

    // ---------------------------------------------------------------- helpers

    /** JPEG 的 SOS 扫描数据（EOI 之前的最后一大段），用于区分"换了像素"与否。 */
    private fun scanData(jpeg: ByteArray): ByteArray {
        val sos = indexOf(jpeg, byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
        require(sos > 0) { "fixture has no SOS" }
        return jpeg.copyOfRange(sos, jpeg.size)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun countXmpApp1(bytes: ByteArray): Int {
        var count = 0
        var position = 2
        while (position + 4 <= bytes.size) {
            if ((bytes[position].toInt() and 0xFF) != 0xFF) break
            val marker = bytes[position + 1].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) break
            val length = ((bytes[position + 2].toInt() and 0xFF) shl 8) or (bytes[position + 3].toInt() and 0xFF)
            val payloadStart = position + 4
            if (marker == 0xE1 && payloadStart + JpegSegments.XMP_APP1_ID.size <= bytes.size) {
                val matches = JpegSegments.XMP_APP1_ID.indices.all { bytes[payloadStart + it] == JpegSegments.XMP_APP1_ID[it] }
                if (matches) count++
            }
            position = payloadStart + (length - 2)
        }
        return count
    }
}

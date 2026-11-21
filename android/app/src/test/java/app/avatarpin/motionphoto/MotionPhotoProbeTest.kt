package app.avatarpin.motionphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Android 侧动态照片探测的单元测试。
 *
 * 断言口径与 `fixtures/manifest.json` 里每个样本的 `expected` 一致；
 * `CrossCheckFixturesTest` 再拿仓库里的真实样本文件复核一遍，两边都不允许各自漂移。
 */
class MotionPhotoProbeTest {

    @Test
    fun `standard motion photo with audio`() {
        val bytes = MotionPhotoFixtures.standard(durationMs = 3000, audio = true, presentationUs = 500_000L)
        val bundle = MotionPhotoProbe.probe(bytes)!!
        assertNotNull("standard sample must be recognised as a motion photo", bundle)
        assertEquals(MotionPhotoProbe.FormatFamily.STANDARD_MOTION_PHOTO, bundle.family)
        assertEquals(MotionPhotoProbe.ImageContainer.JPEG, bundle.imageContainer)
        assertEquals(3000L, bundle.video.durationMs)
        assertTrue("audio track must be detected", bundle.video.hasAudio)
        assertEquals(500_000L, bundle.cover.presentationUs)
        assertEquals(500L, bundle.cover.coverMs)
        assertEquals(0L, bundle.trailingUnclaimed)
        // 主图 + 视频必须恰好覆盖整个文件，不允许有"看不见的尾巴"
        assertEquals(bytes.size.toLong(), bundle.primary.length + bundle.padding.length + bundle.video.range.length)
    }

    @Test
    fun `standard motion photo without audio track`() {
        val bundle = MotionPhotoProbe.probe(MotionPhotoFixtures.standard(durationMs = 3000, audio = false))!!
        assertEquals(MotionPhotoProbe.FormatFamily.STANDARD_MOTION_PHOTO, bundle.family)
        assertEquals(false, bundle.video.hasAudio)
    }

    @Test
    fun `missing presentation timestamp falls back to video midpoint`() {
        val bundle = MotionPhotoProbe.probe(MotionPhotoFixtures.standard(durationMs = 2000, presentationUs = null))!!
        assertNull(bundle.cover.presentationUs)
        assertEquals(1000L, bundle.cover.coverMs)
    }

    @Test
    fun `declared length mismatch is an error not a silent success`() {
        // 声明比实际少 100 字节：必须报错，绝不能当成"普通照片"或"成功的动态照片"
        val bytes = MotionPhotoFixtures.standard(declareVideoLengthAdjustment = -100)
        try {
            MotionPhotoProbe.probe(bytes)
            fail("length mismatch must be rejected")
        } catch (expected: MotionPhotoProbe.ProbeError.LengthMismatch) {
            assertEquals(100L, expected.actual - expected.declared)
        }
    }

    @Test
    fun `declared length too large is rejected`() {
        val bytes = MotionPhotoFixtures.standard(declareVideoLengthAdjustment = 64)
        try {
            MotionPhotoProbe.probe(bytes)
            fail("oversized declaration must be rejected")
        } catch (expected: MotionPhotoProbe.ProbeError) {
            assertTrue("unexpected error: $expected", expected is MotionPhotoProbe.ProbeError.LengthMismatch)
        }
    }

    @Test
    fun `legacy microvideo is recognised`() {
        val bundle = MotionPhotoProbe.probe(MotionPhotoFixtures.microVideo())!!
        assertEquals(MotionPhotoProbe.FormatFamily.LEGACY_MOTION_PHOTO, bundle.family)
        assertEquals(1500L, bundle.video.durationMs)
        assertEquals(900L, bundle.cover.coverMs)
        assertTrue(bundle.vendorHints.any { it.contains("MicroVideo") })
    }

    @Test
    fun `plain jpeg is not a motion photo`() {
        assertNull(MotionPhotoProbe.probe(MotionPhotoFixtures.plain()))
    }

    @Test
    fun `heic motion photo container is reported as unsupported`() {
        try {
            MotionPhotoProbe.probe(MotionPhotoFixtures.heicMotionPhoto())
            fail("HEIC mpvd must be reported as unsupported")
        } catch (expected: MotionPhotoProbe.ProbeError.UnsupportedContainer) {
            assertTrue(expected.message!!.isNotBlank())
        }
    }

    @Test
    fun `empty file is rejected`() {
        try {
            MotionPhotoProbe.probe(ByteArray(0))
            fail("empty input must be rejected")
        } catch (expected: MotionPhotoProbe.ProbeError.Empty) {
            // ok
        }
    }

    @Test
    fun `truncated jpeg is rejected`() {
        val full = MotionPhotoFixtures.standard()
        val truncated = full.copyOf(full.size / 3)
        try {
            MotionPhotoProbe.probe(truncated)
            fail("truncated file must be rejected")
        } catch (expected: MotionPhotoProbe.ProbeError) {
            // 任何具体错误都行，但不许静默返回 null（那会被当成普通照片导出，丢视频）
        }
    }

    @Test
    fun `motion photo flag without container directory is rejected`() {
        // 只有 GCamera:MotionPhoto="1" 却没有 Container:Directory —— 结构不完整
        val xml = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
              <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1"/>
            </rdf:RDF></x:xmpmeta>
        """.trimIndent().toByteArray()
        val bytes = MotionPhotoFixtures.jpeg(xmp = xml) + MotionPhotoFixtures.mp4()
        try {
            MotionPhotoProbe.probe(bytes)
            fail("incomplete motion photo metadata must be rejected")
        } catch (expected: MotionPhotoProbe.ProbeError.BadContainerDirectory) {
            // ok
        }
    }

    @Test
    fun `fuzz - single byte flips never crash`() {
        val base = MotionPhotoFixtures.standard()
        val step = (base.size / 400).coerceAtLeast(1)
        var index = 0
        while (index < base.size) {
            val mutated = base.copyOf()
            mutated[index] = (mutated[index].toInt() xor 0xFF).toByte()
            try {
                MotionPhotoProbe.probe(mutated)
            } catch (expected: MotionPhotoProbe.ProbeError) {
                // 预期：报错而不是异常类型泄漏/死循环
            } catch (unexpected: Throwable) {
                fail("flip at $index leaked ${unexpected::class.qualifiedName}: ${unexpected.message}")
            }
            index += step
        }
    }

    @Test
    fun `fuzz - random truncations never crash`() {
        val base = MotionPhotoFixtures.standard()
        for (length in listOf(1, 2, 3, 4, 8, 16, 64, 128, 256, base.size - 1)) {
            try {
                MotionPhotoProbe.probe(base.copyOf(length))
            } catch (expected: MotionPhotoProbe.ProbeError) {
                // ok
            } catch (unexpected: Throwable) {
                fail("truncation at $length leaked ${unexpected::class.qualifiedName}: ${unexpected.message}")
            }
        }
    }
}

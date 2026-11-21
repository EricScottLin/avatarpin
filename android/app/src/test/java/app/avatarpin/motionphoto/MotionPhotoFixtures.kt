package app.avatarpin.motionphoto

/**
 * 测试用的动态照片字节构造器（与 `fixtures/tools/motioneer.py` 同构）。
 *
 * 单元测试不读 Python 产物，而是用同一套结构规则现场拼装，这样：
 * 1. JVM 单测可以离线、无外部依赖地跑；
 * 2. 与 Python 生成器互为对照（`CrossCheckFixturesTest` 再拿仓库里的合成样本来校验）。
 */
internal object MotionPhotoFixtures {

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 2
        val out = ByteArray(payload.size + 4)
        out[0] = 0xFF.toByte()
        out[1] = marker.toByte()
        out[2] = ((length shr 8) and 0xFF).toByte()
        out[3] = (length and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    /** 最小合法 JPEG；[xmp] 非空时插入 XMP APP1 段。 */
    fun jpeg(xmp: ByteArray? = null, width: Int = 64, height: Int = 48, grey: Int = 0x80): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(segment(0xE0, "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray(Charsets.ISO_8859_1)))
        if (xmp != null) {
            out.write(segment(0xE1, JpegSegments.XMP_APP1_ID + xmp))
        }
        out.write(
            segment(
                0xC0,
                byteArrayOf(
                    8,
                    ((height shr 8) and 0xFF).toByte(), (height and 0xFF).toByte(),
                    ((width shr 8) and 0xFF).toByte(), (width and 0xFF).toByte(),
                    1, 0x01, 0x11, 0x00,
                ),
            ),
        )
        out.write(segment(0xC4, ByteArray(17)))
        out.write(segment(0xDA, byteArrayOf(1, 0x01, 0x00, 0x00, 0x3F, 0x00)))
        // 扫描数据：含 0xFF00 填充，确保 EOI 定位跳过填充而不是误判
        val scan = ByteArray(32) { (grey and 0x7F).toByte() }
        scan[10] = 0xFF.toByte()
        scan[11] = 0x00
        out.write(scan)
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = payload.size + 8
        val out = ByteArray(size)
        out[0] = ((size shr 24) and 0xFF).toByte()
        out[1] = ((size shr 16) and 0xFF).toByte()
        out[2] = ((size shr 8) and 0xFF).toByte()
        out[3] = (size and 0xFF).toByte()
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        require(typeBytes.size == 4) { "box type must be 4 chars: $type" }
        System.arraycopy(typeBytes, 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var cursor = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, cursor, part.size)
            cursor += part.size
        }
        return out
    }

    /** 最小可解析的 MP4：ftyp + moov(mvhd + 每轨 trak(hdlr)) + mdat。 */
    fun mp4(durationMs: Int = 3000, audio: Boolean = true, timescale: Int = 1000): ByteArray {
        // mvhd v0: version/flags(4) creation(4) modification(4) timescale(4) duration(4) → 偏移 12/16
        val mvhd = ByteArray(100)
        mvhd[12] = ((timescale shr 24) and 0xFF).toByte()
        mvhd[13] = ((timescale shr 16) and 0xFF).toByte()
        mvhd[14] = ((timescale shr 8) and 0xFF).toByte()
        mvhd[15] = (timescale and 0xFF).toByte()
        val duration = durationMs
        mvhd[16] = ((duration shr 24) and 0xFF).toByte()
        mvhd[17] = ((duration shr 16) and 0xFF).toByte()
        mvhd[18] = ((duration shr 8) and 0xFF).toByte()
        mvhd[19] = (duration and 0xFF).toByte()
        val handlers = if (audio) listOf("vide", "soun") else listOf("vide")
        var moovPayload = box("mvhd", mvhd)
        for (handler in handlers) {
            // hdlr: version/flags(4) pre_defined(4) handler_type(4) …
            val hdlr = ByteArray(24).also { handler.toByteArray(Charsets.ISO_8859_1).copyInto(it, 8) }
            val stsd = box("stsd", ByteArray(8))
            val stbl = box("stbl", stsd)
            val mdia = box("mdia", concat(box("mdhd", ByteArray(24)), box("hdlr", hdlr), box("minf", stbl)))
            moovPayload = concat(moovPayload, box("trak", concat(box("tkhd", ByteArray(84)), mdia)))
        }
        val ftyp = box("ftyp", "mp42".toByteArray() + ByteArray(4) + "isommp42".toByteArray())
        return concat(ftyp, box("moov", moovPayload), box("mdat", ByteArray(256) { 0xAA.toByte() }))
    }

    fun standardXmp(videoLength: Long, presentationUs: Long?): ByteArray {
        val ts = presentationUs?.let {
            "\n    GCamera:MotionPhotoPresentationTimestampUs=\"$it\""
        } ?: ""
        val xml = """
            <?xpacket begin="\uFEFF" id="W5M0MpCehiHzreSzNTczkc9d"?>
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
             <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
              <rdf:Description rdf:about=""
                xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                GCamera:MotionPhoto="1"
                GCamera:MotionPhotoVersion="1"$ts>
               <Container:Directory xmlns:Container="http://ns.google.com/photos/1.0/container/">
                <rdf:Seq>
                 <rdf:li rdf:parseType="Resource">
                  <Container:Item xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                    Item:Mime="image/jpeg" Item:Length="0" Item:Semantic="Primary"/>
                 </rdf:li>
                 <rdf:li rdf:parseType="Resource">
                  <Container:Item xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                    Item:Mime="video/mp4" Item:Length="$videoLength" Item:Semantic="MotionPhoto"/>
                 </rdf:li>
                </rdf:Seq>
               </Container:Directory>
              </rdf:Description>
             </rdf:RDF>
            </x:xmpmeta>
            <?xpacket end="w"?>
        """.trimIndent()
        return xml.toByteArray(Charsets.UTF_8)
    }

    fun microVideoXmp(videoLength: Long): ByteArray = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
          <rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
            GCamera:MicroVideo="1" GCamera:MicroVideoVersion="1"
            GCamera:MicroVideoOffset="$videoLength"
            GCamera:MicroVideoPresentationTimestampUs="900000"/>
        </rdf:RDF></x:xmpmeta>
    """.trimIndent().toByteArray(Charsets.UTF_8)

    /** 标准 Motion Photo 1.0 样本。 */
    fun standard(
        durationMs: Int = 3000,
        audio: Boolean = true,
        presentationUs: Long? = 500_000L,
        declareVideoLengthAdjustment: Int = 0,
        extraTrailingBytes: Int = 0,
    ): ByteArray {
        val video = mp4(durationMs = durationMs, audio = audio)
        val declared = video.size.toLong() + declareVideoLengthAdjustment
        val xmp = standardXmp(declared, presentationUs)
        return concat(jpeg(xmp = xmp), video, ByteArray(extraTrailingBytes))
    }

    /** 传统 MicroVideo 样本。 */
    fun microVideo(): ByteArray {
        val video = mp4(durationMs = 1500, audio = true)
        return concat(jpeg(xmp = microVideoXmp(video.size.toLong())), video)
    }

    /** 普通 JPEG（无动态）。 */
    fun plain(): ByteArray = jpeg()

    /** HEIC 容器 + mpvd box（必须被识别为“不支持”）。 */
    fun heicMotionPhoto(): ByteArray = concat(
        box("ftyp", "heic".toByteArray() + ByteArray(4) + "mif1".toByteArray()),
        box("meta", ByteArray(8)),
        box("mpvd", ByteArray(16)),
    )
}

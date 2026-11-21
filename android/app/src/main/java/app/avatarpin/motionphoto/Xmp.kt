package app.avatarpin.motionphoto

/**
 * 极简 XMP（RDF/XML）读取器：只用字符串扫描，不引入 XML 库。
 *
 * 为什么不用 `XmlPullParser`：XMP 常带 `<?xpacket?>` 处理指令与大量命名空间前缀变体，
 * 部分厂商还写入非法实体；一个 40 行的容错扫描器比通用解析器更可控，也方便与 Rust 侧
 * (`core-rust/crates/xmp`) 逐行对照——动态照片字段名只在这两处出现。
 *
 * 已覆盖字段（与 Rust 一致）：
 * - `GCamera:MotionPhoto` / `MotionPhotoVersion` / `MotionPhotoPresentationTimestampUs`
 * - `GCamera:MicroVideo` / `MicroVideoVersion` / `MicroVideoOffset` / `MicroVideoPresentationTimestampUs`
 * - `Container:Directory` 下的 `Container:Item`（Mime / Length / Padding / Semantic）
 */
object Xmp {

    const val NS_GOOGLE_CAMERA = "http://ns.google.com/photos/1.0/camera/"
    const val NS_CONTAINER = "http://ns.google.com/photos/1.0/container/"
    const val NS_ITEM = "http://ns.google.com/photos/1.0/container/item/"
    const val NS_XMP_META = "adobe:ns:meta/"
    const val NS_RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"

    /** Container Directory 中的一项。 */
    data class ContainerItem(
        val mime: String? = null,
        val semantic: String? = null,
        /** 长度；为 null 表示属性缺失（不等于 0）。 */
        val length: Long? = null,
        val padding: Long? = null,
    ) {
        /** 主图：Semantic 为 Primary/Image/Still，或 Mime 为 image 类型且没有 Video 语义。 */
        val isPrimary: Boolean
            get() = semantic in setOf("Primary", "Image", "Still") ||
                (semantic == null && mime?.startsWith("image/") == true)

        val isVideo: Boolean
            get() = semantic in setOf("MotionPhoto", "Video")

        /** 规范里主图项以 Length=0 表示"从文件起点开始"。 */
        val isLengthZero: Boolean get() = length != null && length == 0L
    }

    /** 解析结果：命名空间前缀映射 + 属性 + Container Directory。 */
    data class Info(
        val namespaces: Map<String, String> = emptyMap(),
        /** `prefix:local` → 原始字符串值。 */
        val properties: Map<String, String> = emptyMap(),
        val containerItems: List<ContainerItem> = emptyList(),
        val hasRdfDescription: Boolean = false,
    ) {
        /**
         * 按命名空间 + 本地名取值。
         *
         * 不能只查“第一个 URI 匹配的前缀”：真实文件里同一个 URI 常被声明多次、
         * 且 `xmlns:GCamera` 这类**属性名**也会被扫进命名空间表，如果它先出现，
         * 就会去找 `xmlns:GCamera:MotionPhoto` 而永远取不到值。
         * 因此这里遍历所有 URI 匹配的前缀，逐个尝试。
         */
        fun get(namespace: String, local: String): String? {
            for ((prefix, uri) in namespaces) {
                if (uri != namespace) continue
                val key = "$prefix:$local"
                if (properties.containsKey(key)) return properties[key]
            }
            return null
        }

        fun getBool(namespace: String, local: String): Boolean? = when (get(namespace, local)?.trim()?.lowercase()) {
            "1", "true", "yes" -> true
            "0", "false", "no" -> false
            else -> null
        }

        fun getLong(namespace: String, local: String): Long? = get(namespace, local)?.trim()?.toLongOrNull()

        /** `GCamera:MotionPhoto="1"`（标准 Motion Photo 1.0 的总开关）。 */
        val isStandardMotionPhoto: Boolean
            get() = getBool(NS_GOOGLE_CAMERA, "MotionPhoto") == true

        /** 传统封装（小米早期）：`GCamera:MicroVideo="1"`。 */
        val isLegacyMicroVideo: Boolean
            get() = getBool(NS_GOOGLE_CAMERA, "MicroVideo") == true

        /** 封面呈现时间（微秒）。 */
        val presentationTimestampUs: Long?
            get() = getLong(NS_GOOGLE_CAMERA, "MotionPhotoPresentationTimestampUs")
                ?: getLong(NS_GOOGLE_CAMERA, "MicroVideoPresentationTimestampUs")

        /** 传统封装的视频长度（字节）。 */
        val microVideoVideoLength: Long?
            get() = getLong(NS_GOOGLE_CAMERA, "MicroVideoOffset")

        fun vendorHints(): List<String> {
            val hints = ArrayList<String>()
            for ((prefix, uri) in namespaces) {
                val lower = uri.lowercase()
                when {
                    lower.contains("xiaomi") || lower.contains("mi.com") -> hints += "xiaomi($prefix)"
                    lower.contains("vivo") || lower.contains("iqoo") -> hints += "vivo($prefix)"
                    lower.contains("oppo") || lower.contains("oneplus") -> hints += "oppo($prefix)"
                    lower.contains("honor") || lower.contains("huawei") -> hints += "honor($prefix)"
                    lower.contains("samsung") -> hints += "samsung($prefix)"
                }
            }
            return hints
        }
    }

    fun parse(bytes: ByteArray): Info = parse(String(bytes, Charsets.UTF_8))

    fun parse(xml: String): Info {
        val namespaces = LinkedHashMap<String, String>()
        val properties = LinkedHashMap<String, String>()
        val items = ArrayList<ContainerItem>()

        for ((prefix, uri) in scanTag(xml, "rdf:Description").flatMap { attrsOf(it) }) {
            if ((uri.startsWith("http://") || uri.startsWith("adobe:ns:")) && !prefix.startsWith("xmlns")) {
                namespaces[prefix] = uri
            }
        }
        // 通用 XML 惯例：xmlns 声明可以在任意元素上（含 Container:Directory 等）
        for (m in Regex("""xmlns:([A-Za-z0-9_\-]+)\s*=\s*"([^"]*)"""").findAll(xml)) {
            val prefix = m.groupValues[1]
            val uri = m.groupValues[2]
            if (!namespaces.containsKey(prefix)) namespaces[prefix] = uri
        }

        val descriptionTags = scanTag(xml, "rdf:Description").ifEmpty { scanTag(xml, "Description") }
        val knownNs = namespaces.values.toSet()
        val prefixes = namespaces.keys
        for (tag in descriptionTags) {
            for ((name, value) in attrsOf(tag)) {
                val colon = name.indexOf(':')
                if (colon <= 0) continue
                val prefix = name.substring(0, colon)
                if (prefix == "xmlns" || prefix == "rdf" || prefix == "xml") continue
                // 只收已知命名空间下的属性（未知前缀多半是别的元数据，忽略）
                if (prefix !in prefixes && knownNs.isEmpty()) continue
                properties[name] = decodeEntities(value)
            }
        }

        for (itemTag in scanTag(xml, "Container:Item")) {
            var mime: String? = null
            var semantic: String? = null
            var length: Long? = null
            var padding: Long? = null
            for ((name, value) in attrsOf(itemTag)) {
                when (name.substringAfterLast(':')) {
                    "Mime" -> mime = decodeEntities(value)
                    "Semantic" -> semantic = decodeEntities(value)
                    "Length" -> length = value.trim().toLongOrNull()
                    "Padding" -> padding = value.trim().toLongOrNull()
                }
            }
            items += ContainerItem(mime = mime, semantic = semantic, length = length, padding = padding)
        }

        return Info(
            namespaces = namespaces,
            properties = properties,
            containerItems = items,
            hasRdfDescription = descriptionTags.isNotEmpty(),
        )
    }

    /** 找出所有指定名字的开标签，返回标签内部的字符串。 */
    private fun scanTag(xml: String, name: String): List<String> {
        val results = ArrayList<String>()
        var index = 0
        val open = "<$name"
        while (true) {
            val start = xml.indexOf(open, index)
            if (start < 0) break
            // 避免把 <rdf:DescriptionX 当成 <rdf:Description
            val after = start + open.length
            if (after < xml.length) {
                val ch = xml[after]
                if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n' && ch != '>' && ch != '/') {
                    index = after
                    continue
                }
            }
            val end = findTagEnd(xml, after)
            if (end < 0) break
            results += xml.substring(after, end)
            index = end
        }
        return results
    }

    private fun findTagEnd(xml: String, from: Int): Int {
        var i = from
        var quote: Char? = null
        while (i < xml.length) {
            val ch = xml[i]
            when {
                quote != null -> if (ch == quote) quote = null
                ch == '"' || ch == '\'' -> quote = ch
                ch == '>' -> return i
            }
            i++
        }
        return -1
    }

    /** 解析标签内部的 `name="value"` 属性对。 */
    private fun attrsOf(tag: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var i = 0
        val n = tag.length
        while (i < n) {
            while (i < n && (tag[i].isWhitespace() || tag[i] == '/')) i++
            val nameStart = i
            while (i < n && !tag[i].isWhitespace() && tag[i] != '=') i++
            if (i >= n) break
            val name = tag.substring(nameStart, i)
            while (i < n && tag[i].isWhitespace()) i++
            if (i >= n || tag[i] != '=') {
                // 不是属性（比如 parseType 之类的空值），跳过
                if (name.isEmpty()) i++ else continue
                continue
            }
            i++ // '='
            while (i < n && tag[i].isWhitespace()) i++
            if (i >= n) break
            val quote = tag[i]
            if (quote != '"' && quote != '\'') {
                // 未加引号的属性值：读到空白
                val valueStart = i
                while (i < n && !tag[i].isWhitespace()) i++
                out += name to tag.substring(valueStart, i)
                continue
            }
            i++
            val valueStart = i
            while (i < n && tag[i] != quote) i++
            out += name to tag.substring(valueStart, minOf(i, n))
            if (i < n) i++
        }
        return out
    }

    private fun decodeEntities(value: String): String {
        if (!value.contains('&')) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch != '&') {
                sb.append(ch)
                i++
                continue
            }
            val semi = value.indexOf(';', i)
            if (semi < 0 || semi - i > 10) {
                sb.append(ch)
                i++
                continue
            }
            val entity = value.substring(i + 1, semi)
            val decoded = when {
                entity == "amp" -> '&'
                entity == "lt" -> '<'
                entity == "gt" -> '>'
                entity == "quot" -> '"'
                entity == "apos" -> '\''
                entity.startsWith("#x") || entity.startsWith("#X") ->
                    entity.substring(2).toIntOrNull(16)?.let { Char(it) }
                entity.startsWith("#") -> entity.substring(1).toIntOrNull()?.let { Char(it) }
                else -> null
            }
            if (decoded == null) {
                sb.append(ch)
                i++
            } else {
                sb.append(decoded)
                i = semi + 1
            }
        }
        return sb.toString()
    }
}

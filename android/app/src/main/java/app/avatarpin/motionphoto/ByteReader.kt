package app.avatarpin.motionphoto

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 随机访问的字节读取抽象。
 *
 * 为什么不让解析器直接吃 `ByteArray`：真实动态照片动辄 8–20MB（主图 + 视频），
 * 解析只需要读少量头部/XMP 字段，整体读进内存会在低端机上放大 Java 堆压力。
 * 单元测试与小型样本用 [ByteArrayReader]；文件用 [FileReader]（走 `RandomAccessFile`）。
 */
interface ByteReader : AutoCloseable {
    val size: Long

    /** 从 [position] 起读最多 [length] 字节；到文件尾则返回较短数组（可能为空）。 */
    fun read(position: Long, length: Int): ByteArray

    fun readBytes(position: Long, length: Int): ByteArray = read(position, length)

    /** 读 1 字节为无符号整数；越界抛 [IndexOutOfBoundsException]。 */
    fun readU8(position: Long): Int {
        val b = read(position, 1)
        require(b.size == 1) { "read past end at $position (size=$size)" }
        return b[0].toInt() and 0xFF
    }

    /** 读大端 u16。 */
    fun readU16BE(position: Long): Int {
        val b = read(position, 2)
        require(b.size == 2) { "read past end at $position (size=$size)" }
        return ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
    }

    /** 读大端 u32。 */
    fun readU32BE(position: Long): Long {
        val b = read(position, 4)
        require(b.size == 4) { "read past end at $position (size=$size)" }
        return ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFF_FFFFL
    }

    /** 读大端 i64（ISOBMFF 64 位长度/时长）。 */
    fun readI64BE(position: Long): Long {
        val b = read(position, 8)
        require(b.size == 8) { "read past end at $position (size=$size)" }
        return ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).long
    }

    /** 读小端 u32（TIFF/EXIF 用）。 */
    fun readU32LE(position: Long): Long {
        val b = read(position, 4)
        require(b.size == 4) { "read past end at $position (size=$size)" }
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFF_FFFFL
    }

    /** 读小端 u16（TIFF/EXIF 用）。 */
    fun readU16LE(position: Long): Int {
        val b = read(position, 2)
        require(b.size == 2) { "read past end at $position (size=$size)" }
        return ((b[1].toInt() and 0xFF) shl 8) or (b[0].toInt() and 0xFF)
    }

    /** 顺序读取一段（用于把视频整体拷出到临时文件）。 */
    fun copyTo(position: Long, length: Long, sink: (ByteArray, Int) -> Unit) {
        require(position >= 0 && length >= 0) { "negative range" }
        var offset = 0L
        val chunk = 1 shl 16
        while (offset < length) {
            val want = minOf(chunk.toLong(), length - offset).toInt()
            val data = read(position + offset, want)
            if (data.isEmpty()) break
            sink(data, data.size)
            offset += data.size
        }
    }
}

class ByteArrayReader(private val bytes: ByteArray) : ByteReader {
    override val size: Long get() = bytes.size.toLong()

    override fun read(position: Long, length: Int): ByteArray {
        if (position < 0 || position >= bytes.size) return ByteArray(0)
        val start = position.toInt()
        val end = minOf(bytes.size.toLong(), position + length).toInt()
        return bytes.copyOfRange(start, end)
    }

    override fun close() = Unit
}

class FileReader(file: java.io.File) : ByteReader {
    private val raf = RandomAccessFile(file, "r")

    override val size: Long get() = raf.length()

    override fun read(position: Long, length: Int): ByteArray {
        if (position < 0 || position >= raf.length() || length <= 0) return ByteArray(0)
        val want = minOf(length.toLong(), raf.length() - position).toInt()
        val buffer = ByteArray(want)
        raf.seek(position)
        var read = 0
        while (read < want) {
            val n = raf.read(buffer, read, want - read)
            if (n <= 0) break
            read += n
        }
        return if (read == want) buffer else buffer.copyOf(read)
    }

    override fun close() = raf.close()
}

package com.luna.music.lyrics

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.luna.music.data.Song
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** 逐字（增强 LRC `<mm:ss.xx>`）片段 */
data class LyricWord(val timeMs: Long, val text: String)

data class LyricsLine(
    val timeMs: Long,
    val text: String,
    /** 译文（同时间戳的第二行） */
    val translation: String? = null,
    /** 逐字时间表；为空表示仅行级同步 */
    val words: List<LyricWord> = emptyList(),
)

data class Lyrics(val lines: List<LyricsLine>, val synced: Boolean)

object LyricsParser {

    private val tagRegex = Regex("""\[(\d{1,2}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val wordTagRegex = Regex("""<(\d{1,2}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val offsetRegex = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)

    fun parse(raw: String): Lyrics? {
        val offsetMs = offsetRegex.find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val collected = mutableListOf<LyricsLine>()
        raw.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val stamps = tagRegex.findAll(line).toList()
            if (stamps.isEmpty()) {
                val text = line.trim()
                // 纯文本歌词行；忽略 [ti:xxx] 之类的元数据行
                if (!text.startsWith("[") || wordTagRegex.containsMatchIn(text)) {
                    collected += LyricsLine(-1L, text)
                }
            } else {
                val body = line.substringAfterLast(']').trim()
                val (text, words) = parseWords(body, offsetMs)
                stamps.forEach { m ->
                    var time = timeOf(m)
                    if (offsetMs != 0L) time = (time - offsetMs).coerceAtLeast(0L)
                    collected += LyricsLine(time, text, words = words)
                }
            }
        }
        val timed = collected.filter { it.timeMs >= 0 && it.text.isNotEmpty() }.sortedBy { it.timeMs }
        if (timed.isNotEmpty()) {
            // 同时间戳的第二行视为译文（常见双语歌词格式）
            val merged = mutableListOf<LyricsLine>()
            for (line in timed) {
                val last = merged.lastOrNull()
                if (last != null && last.timeMs == line.timeMs &&
                    last.translation == null && last.words.isEmpty() && line.words.isEmpty()
                ) {
                    merged[merged.lastIndex] = last.copy(translation = line.text)
                } else {
                    merged += line
                }
            }
            return Lyrics(merged, synced = true)
        }
        // 无时间轴：纯文本歌词（保留重复的副歌行，不再去重）
        val plain = collected.filter { it.text.isNotBlank() }
        return if (plain.isNotEmpty()) Lyrics(plain, synced = false) else null
    }

    private fun timeOf(m: MatchResult): Long {
        val minutes = m.groupValues[1].toLong()
        val seconds = m.groupValues[2].toLong()
        val frac = when (val f = m.groupValues[3]) {
            "" -> 0L
            else -> f.take(3).padEnd(3, '0').toLong()
        }
        return minutes * 60_000 + seconds * 1000 + frac
    }

    /** 解析增强 LRC 的逐字时间标签 `<mm:ss.xx>`，返回 (整行文本, 逐字片段)。 */
    private fun parseWords(body: String, offsetMs: Long): Pair<String, List<LyricWord>> {
        val matches = wordTagRegex.findAll(body).toList()
        if (matches.isEmpty()) return body to emptyList()
        val words = mutableListOf<LyricWord>()
        val text = StringBuilder()
        matches.forEachIndexed { i, m ->
            val start = (m.range.last + 1).coerceAtMost(body.length)
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else body.length
            if (end > start) {
                val segment = body.substring(start, end)
                if (segment.isNotEmpty()) {
                    var t = timeOf(m)
                    if (offsetMs != 0L) t = (t - offsetMs).coerceAtLeast(0L)
                    words += LyricWord(t, segment)
                    text.append(segment)
                }
            }
        }
        val line = text.toString().trim()
        return line to if (line.isEmpty()) emptyList() else words
    }
}

object LyricsLoader {

    private data class CacheEntry(val lyrics: Lyrics?)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() {
        cache.clear()
    }

    /**
     * 加载歌词：优先内嵌歌词，其次同目录 `.lrc/.LRC/.txt`（旧式路径访问），
     * 最后通过用户授权的歌词文件夹（SAF tree URI，解决 Android 11+ scoped storage 读不到 .lrc 的问题）。
     */
    fun load(context: Context?, song: Song, treeUri: String? = null): Lyrics? {
        val key = "${song.id}|${song.path}|${treeUri.orEmpty()}"
        cache[key]?.let { return it.lyrics }
        val result = parseEmbedded(song)
            ?: parseSidecarFile(song)
            ?: if (context != null && !treeUri.isNullOrBlank()) parseSidecarSaf(context, song, treeUri) else null
        if (cache.size > 200) cache.clear()
        cache[key] = CacheEntry(result)
        return result
    }

    private fun namesFor(song: Song): List<String> {
        val base = song.fileName.substringBeforeLast('.')
        return listOf("$base.lrc", "$base.txt", "${song.title}.lrc")
    }

    private fun parseSidecarFile(song: Song): Lyrics? {
        val dir = File(song.path.substringBeforeLast('/'))
        if (!dir.isDirectory) return null
        val wanted = namesFor(song).map { it.lowercase() }.toSet()
        val files = dir.listFiles() ?: return null
        for (f in files) {
            if (!f.isFile) continue
            if (f.name.lowercase() in wanted) {
                val content = readTextSmart(f) ?: continue
                LyricsParser.parse(content)?.let { return it }
            }
        }
        return null
    }

    /** 通过 SAF 授权的歌词目录读取同名 .lrc（Android 11+ 非媒体文件需授权目录才可读）。 */
    private fun parseSidecarSaf(context: Context, song: Song, treeUriStr: String): Lyrics? {
        return runCatching {
            val treeUri = Uri.parse(treeUriStr)
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val wanted = namesFor(song).map { it.lowercase() }.toSet()
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            )
            var foundDocId: String? = null
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (name.lowercase() in wanted) {
                        foundDocId = c.getString(0)
                        break
                    }
                }
            }
            val docIdFound = foundDocId ?: return null
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docIdFound)
            val content = context.contentResolver.openInputStream(docUri)?.use { input ->
                decodeTextSmart(input.readBytes())
            } ?: return null
            LyricsParser.parse(content)
        }.getOrNull()
    }

    private fun parseEmbedded(song: Song): Lyrics? {
        val file = File(song.path)
        if (!file.isFile) return null
        val raw: String? = when (file.extension.lowercase()) {
            "mp3" -> parseId3Lyrics(file)
            "flac" -> parseFlacLyrics(file)
            else -> null
        }
        return raw?.let { LyricsParser.parse(it) }
    }

    // ---------- MP3: ID3v2 USLT / SYLT ----------

    private fun parseId3Lyrics(file: File): String? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(10)
                if (raf.read(header) != 10) return null
                if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) return null
                val major = header[3].toInt() and 0xFF
                if (major < 3 || major > 4) return null
                val tagFlags = header[5].toInt()
                val tagSize = syncsafe(header, 6)
                if (tagSize <= 0) return null

                val data = ByteArray(minOf(tagSize, 8_000_000))
                val read = raf.read(data)
                if (read <= 0) return null
                val buf = data.copyOf(read)

                var pos = 0
                if (tagFlags and 0x40 != 0) {
                    // 跳过扩展头
                    if (pos + 4 > buf.size) return null
                    val extSize = if (major == 4) syncsafe(buf, pos) else fourBytes(buf, pos)
                    pos += if (major == 4) extSize else extSize + 4
                }

                while (pos + 10 <= buf.size) {
                    val id = String(buf, pos, 4, Charsets.ISO_8859_1)
                    if (!id.matches(Regex("[A-Z0-9]{4}"))) break
                    val frameSize = if (major == 4) syncsafe(buf, pos + 4) else fourBytes(buf, pos + 4)
                    if (frameSize <= 0 || pos + 10 + frameSize > buf.size) break
                    val frameData = buf.copyOfRange(pos + 10, pos + 10 + frameSize)
                    when (id) {
                        "USLT" -> decodeUslt(frameData)?.let { return it }
                        "SYLT" -> decodeSylt(frameData)?.let { return it }
                    }
                    pos += 10 + frameSize
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeUslt(data: ByteArray): String? {
        if (data.size < 5) return null
        val encoding = data[0].toInt()
        val (_, next) = readTerminated(data, 4, encoding)
        if (next >= data.size) return null
        val text = decodeString(data, next, encoding)
        return text?.takeIf { it.isNotBlank() }
    }

    private fun decodeSylt(data: ByteArray): String? {
        if (data.size < 6) return null
        val encoding = data[0].toInt()
        val (_, next) = readTerminated(data, 6, encoding)
        var offset = next
        val parts = mutableListOf<LyricsLine>()
        while (offset < data.size) {
            val (line, afterText) = readTerminated(data, offset, encoding)
            offset = afterText
            if (offset + 4 > data.size) break
            val timeMs = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
            offset += 4
            if (line.isNotBlank()) {
                parts += LyricsLine(timeMs, line.trim())
            }
        }
        if (parts.size < 2) return null
        // 转成 LRC 文本，交给统一解析器（必须用 Locale.ROOT，避免小数点为逗号的地区格式）
        return parts.joinToString("\n") { line ->
            val totalSec = line.timeMs / 1000.0
            val mm = totalSec.toInt() / 60
            val ss = totalSec - mm * 60
            String.format(Locale.ROOT, "[%02d:%05.2f]%s", mm, ss, line.text)
        }
    }

    private fun readTerminated(data: ByteArray, start: Int, encoding: Int): Pair<String, Int> {
        if (encoding == 1 || encoding == 2) {
            var i = start
            while (i + 1 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    val text = decodeString(data, start, encoding, i - start) ?: ""
                    return text to i + 2
                }
                i += 2
            }
            return "" to data.size
        } else {
            var i = start
            while (i < data.size && data[i] != 0.toByte()) i++
            val text = decodeString(data, start, encoding, i - start) ?: ""
            return text to (i + 1).coerceAtMost(data.size)
        }
    }

    private fun decodeString(data: ByteArray, offset: Int, encoding: Int, length: Int = data.size - offset): String? {
        if (offset >= data.size || length <= 0) return null
        val end = (offset + length).coerceAtMost(data.size)
        val slice = data.copyOfRange(offset, end)
        return when (encoding) {
            1 -> {
                if (slice.size >= 2 && slice[0] == 0xFF.toByte() && slice[1] == 0xFE.toByte()) {
                    String(slice, 2, slice.size - 2, Charsets.UTF_16LE)
                } else if (slice.size >= 2 && slice[0] == 0xFE.toByte() && slice[1] == 0xFF.toByte()) {
                    String(slice, 2, slice.size - 2, Charsets.UTF_16BE)
                } else {
                    String(slice, Charsets.UTF_16LE)
                }
            }
            2 -> String(slice, Charsets.UTF_16BE)
            3 -> String(slice, Charsets.UTF_8)
            else -> String(slice, Charsets.ISO_8859_1)
        }
    }

    private fun syncsafe(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0x7F) shl 21) or
            ((b[offset + 1].toInt() and 0x7F) shl 14) or
            ((b[offset + 2].toInt() and 0x7F) shl 7) or
            (b[offset + 3].toInt() and 0x7F)

    private fun fourBytes(b: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(b, offset, 4).order(ByteOrder.BIG_ENDIAN).int

    // ---------- FLAC: VORBIS_COMMENT ----------

    private fun parseFlacLyrics(file: File): String? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(4)
                if (raf.read(magic) != 4 || String(magic, Charsets.ISO_8859_1) != "fLaC") return null
                while (true) {
                    val header = ByteArray(4)
                    if (raf.read(header) != 4) return null
                    val isLast = header[0].toInt() and 0x80 != 0
                    val type = header[0].toInt() and 0x7F
                    val size = ((header[1].toInt() and 0xFF) shl 16) or
                        ((header[2].toInt() and 0xFF) shl 8) or
                        (header[3].toInt() and 0xFF)
                    if (size <= 0 || size > 16_000_000) return null
                    if (type == 4) {
                        val block = ByteArray(size)
                        if (raf.read(block) != size) return null
                        val lyrics = vorbisCommentLyrics(block)
                        if (lyrics != null) return lyrics
                    } else {
                        raf.seek(raf.filePointer + size)
                    }
                    if (isLast) return null
                }
                @Suppress("UNREACHABLE_CODE") null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun vorbisCommentLyrics(block: ByteArray): String? {
        val buf = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        val vendorLen = buf.int
        if (vendorLen < 0 || vendorLen > buf.remaining()) return null
        buf.position(buf.position() + vendorLen)
        val count = buf.int
        var found: String? = null
        repeat(count.coerceAtMost(1000)) {
            if (found != null || buf.remaining() < 4) return@repeat
            val len = buf.int
            if (len <= 0 || len > buf.remaining()) return@repeat
            val bytes = ByteArray(len)
            buf.get(bytes)
            val entry = String(bytes, Charsets.UTF_8)
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val key = entry.substring(0, eq).uppercase()
                val value = entry.substring(eq + 1)
                if ((key == "LYRICS" || key == "UNSYNCEDLYRICS" || key == "LYRICS-CHT" || key == "LYRICS-CHS") && value.isNotBlank()) {
                    found = value
                }
            }
        }
        return found
    }

    private fun readTextSmart(file: File): String? {
        return try {
            decodeTextSmart(file.readBytes())
        } catch (_: Exception) {
            null
        }
    }

    /** 文本编码探测：UTF-16 BOM / UTF-8 BOM / UTF-8，失败回退 GBK。 */
    private fun decodeTextSmart(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        return if (utf8.contains('\uFFFD')) {
            runCatching { String(bytes, Charset.forName("GBK")) }.getOrDefault(utf8)
        } else {
            utf8
        }
    }
}

package com.typefree.core.ime.importer

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Local-only reader for the two classic, plain SCEL layouts. Never interprets file metadata as YAML. */
object ScelDictionary {
    private const val PINYIN = 0x1540
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_ENTRIES = 100_000
    private const val MAX_OUTPUT = 6_000_000
    private const val INVALID = "不支持或不完整的搜狗词库，请使用标准 .scel 或导出为带拼音的 TSV"

    fun convert(input: InputStream, name: String, expectedTitle: String? = null): String {
        require(name.startsWith("cn_dicts/") && name.removePrefix("cn_dicts/").matches(Regex("[a-zA-Z0-9_一-鿿-]{1,80}"))) { INVALID }
        val data = ByteArray(MAX_BYTES)
        var used = 0
        while (used < data.size) {
            val n = input.read(data, used, data.size - used)
            if (n < 0) break
            require(n > 0) { INVALID }
            used += n
        }
        require(used < MAX_BYTES || input.read() == -1) { "搜狗词库超过 8 MiB，请分批导入" }
        val buf = ByteBuffer.wrap(data, 0, used).order(ByteOrder.LITTLE_ENDIAN)
        require(used > PINYIN && buf.int == PINYIN) { INVALID }
        val words = when (buf.int) {
            0x01534344 -> 0x2628
            0x01534345 -> 0x26c4
            else -> throw IllegalArgumentException(INVALID)
        }
        require(used > words) { INVALID }
        // The 0x45 variant may end in a separate metadata trailer, not another word group.
        val groups = buf.getInt(0x120)
        val entries = buf.getInt(0x124)
        require(groups in 1..MAX_ENTRIES && entries in groups..MAX_ENTRIES) { INVALID }
        if (expectedTitle != null) {
            val title = String(data, 0x130, 0x200, Charsets.UTF_16LE).substringBefore('\u0000')
            require(title == expectedTitle) { "搜狗词库名称与请求不符" }
        }
        fun u16(): Int {
            require(buf.remaining() >= 2) { INVALID }
            return buf.short.toInt() and 0xffff
        }
        fun text(bytes: Int, max: Int): String {
            require(bytes in 2..max && bytes % 2 == 0 && bytes <= buf.remaining()) { INVALID }
            val start = buf.position()
            buf.position(start + bytes)
            return String(data, start, bytes, Charsets.UTF_16LE)
        }
        buf.position(PINYIN + 4)
        buf.limit(words)
        val syllables = HashMap<Int, String>()
        while (buf.remaining() >= 4) {
            val id = u16()
            val len = u16()
            if (len == 0 && id == 0) break
            val py = text(len, 32).replace('ü', 'v')
            // ECS adds A–Z tokens after the Pinyin syllables for mixed Latin entries.
            val latin = py.length == 1 && py[0] in 'A'..'Z'
            require(latin || py.all { it in 'a'..'z' }) { INVALID }
            require(syllables.put(id, py) == null) { INVALID }
        }
        require(syllables.isNotEmpty()) { INVALID }
        buf.limit(used)
        buf.position(words)
        val rows = LinkedHashMap<String, Int>()
        var total = 0
        var size = 0
        repeat(groups) {
            val count = u16()
            val len = u16()
            require(count > 0 && len in 2..128 && len % 2 == 0) { INVALID }
            total += count
            require(total <= MAX_ENTRIES) { "单个搜狗词库限十万条，请拆分导入" }
            val reading = List(len / 2) { syllables[u16()] ?: throw IllegalArgumentException(INVALID) }.joinToString(" ")
            val hasLatin = reading.any { it in 'A'..'Z' }
            repeat(count) wordEntry@{
                val word = text(u16(), 512)
                val extra = u16()
                require(extra in 2..buf.remaining()) { INVALID }
                val end = buf.position() + extra
                val weight = u16().coerceIn(1, 100)
                buf.position(end)
                // Exclude standalone characters, non-Han, readings with missing syllables and delimiters.
                if (hasLatin || word.length < 2 || word.length != len / 2 || word.any { it !in '\u3400'..'\u9fff' }) return@wordEntry
                val key = "$word\t$reading"
                val previous = rows[key]
                if (previous == null) size += key.length + 5
                require(size <= MAX_OUTPUT) { "词库展开后过大，请拆分导入" }
                if (previous == null || previous < weight) rows[key] = weight
            }
        }
        require(total == entries && (!buf.hasRemaining() || words == 0x26c4)) { INVALID }
        require(rows.isNotEmpty()) { "没有可导入的多字中文词条" }
        return buildString(size + 160) {
            appendLine("---")
            appendLine("name: $name")
            appendLine("version: '1.0'")
            appendLine("sort: by_weight")
            appendLine("...")
            for ((key, weight) in rows) append(key).append('\t').appendLine(weight)
        }
    }
}

package com.typefree.core.ime.importer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class ScelDictionaryTest {
    private fun sample(variant: Int = 0x44): ByteArray {
        val b = ByteBuffer.allocate(12000).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x1540).putInt(0x01534300 + variant)
        b.position(0x120)
        b.putInt(3).putInt(6)
        b.position(0x1540)
        b.putInt(4)
        fun n(v: Int) { b.putShort(v.toShort()) }
        fun s(v: String) { n(v.length * 2); b.put(v.toByteArray(Charsets.UTF_16LE)) }
        listOf("chong", "qing", "zhong", "ni").forEachIndexed { i, py -> n(i); s(py) }
        b.position(if (variant == 0x44) 0x2628 else 0x26c4)
        fun row(word: String, weight: Int) { s(word); n(10); n(weight); b.putLong(0) }
        n(4); n(4); n(0); n(1)
        row("重庆", 1); row("重庆", 4000); row("崇庆", 7); row("\t庆", 2)
        n(1); n(4); n(2); n(1); row("重庆", 2)
        n(1); n(2); n(3); row("你", 200)
        return b.array().copyOf(b.position())
    }

    private fun read(data: ByteArray) = SubDictToggleManager.normalizeDictOrTsvToRimeYaml(
        "../日常词汇.SCEL", data.inputStream(), "cn_dicts/user_"
    )

    @Test fun twoLayoutsPreserveReadingsAndHomophonesWithoutAmplifyingDuplicates() {
        for (variant in listOf(0x44, 0x45)) {
            val (stem, content) = read(sample(variant))
            assertEquals("scel_日常词汇", stem)
            assertTrue(content.contains("name: cn_dicts/user_$stem\n"))
            assertEquals("重庆\tchong qing\t100\n崇庆\tchong qing\t7\n重庆\tzhong qing\t2\n", content.substringAfter("...\n"))
        }
    }

    @Test fun malformedBlocksRejectWholeFileAndNeverFallBackToText() {
        val valid = sample()
        val withTrailer = sample(0x45)
        assertEquals(read(withTrailer), read(withTrailer + byteArrayOf(1, 2, 3)))
        assertThrows(IllegalArgumentException::class.java) {
            ScelDictionary.convert(valid.inputStream(), "cn_dicts/sogou_4", "网络流行新词")
        }
        for (broken in listOf(valid.clone().apply { this[0x124] = 8 }, valid.copyOf(4), valid.copyOf(valid.size - 1), valid.clone().apply { this[4] = 0 },
            valid.clone().apply { this[0x262c] = 88 }, valid.clone().apply { this[0x262a] = 3 })) {
            assertThrows(IllegalArgumentException::class.java) { read(broken) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SubDictToggleManager.normalizeDictOrTsvToRimeYaml("bad.scel", valid.inputStream(), "ext/")
        }
    }
}

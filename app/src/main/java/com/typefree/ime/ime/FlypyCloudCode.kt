package com.typefree.ime.ime

import com.typefree.ime.ime.engine.T9PinyinHelper

/** Invert the built-in syllable list, never the editor's preedit or surrounding text. */
internal object FlypySyllables {
    private val finals = mapOf(
        "iu" to 'q', "ei" to 'w', "uan" to 'r', "ue" to 't', "ve" to 't', "un" to 'y',
        "uo" to 'o', "ie" to 'p', "ong" to 's', "iong" to 's', "ai" to 'd', "en" to 'f',
        "eng" to 'g', "ang" to 'h', "an" to 'j', "ing" to 'k', "uai" to 'k', "iang" to 'l',
        "uang" to 'l', "ou" to 'z', "ia" to 'x', "ua" to 'x', "ao" to 'c', "ui" to 'v',
        "in" to 'b', "iao" to 'n', "ian" to 'm'
    )
    private val syllables by lazy {
        buildMap<String, String> {
            for (word in T9PinyinHelper.ALL_PINYIN_SYLLABLES) {
                if (word in listOf("lue", "nue")) continue
                if (word.first() in "aoe") {
                    val code = when (word) {
                        "ang" -> "ah"
                        "eng" -> "eg"
                        else -> word.padEnd(2, word.first())
                    }
                    put(code, word)
                    continue
                }
                val initial = when (word.take(2)) {
                    "zh" -> 'v'
                    "ch" -> 'i'
                    "sh" -> 'u'
                    else -> word.first()
                }
                val tail = word.drop(if (initial in "viu") 2 else 1)
                val key = finals[tail] ?: tail.singleOrNull() ?: continue
                put("$initial$key", word)
                if (initial in "jqxy" && tail == "u") put("${initial}v", word)
            }
        }
    }

    fun reading(pair: String): String? = syllables[pair]
}

internal object FlypyCloudCode {
    fun decode(raw: String): String? {
        if (raw.length !in 4..40 || raw.length % 2 != 0) return null
        val result = StringBuilder()
        for (i in raw.indices step 2) result.append(FlypySyllables.reading(raw.substring(i, i + 2)) ?: return null)
        return result.toString().takeIf { it.length <= 40 }
    }
}

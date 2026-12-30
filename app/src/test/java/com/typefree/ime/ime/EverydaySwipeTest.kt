package com.typefree.ime.ime

import com.typefree.ime.ui.screens.KeyGestureConfigCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EverydaySwipeTest {
    @Test fun everydayOnlyChangesChineseSwipeUp() {
        val classic = KeyGestureConfig.defaultProfile(true)
        val daily = KeyGestureConfig.qwertyPreset(true, false)
        assertEquals(classic, KeyGestureConfig.qwertyPreset(true, true))
        assertEquals(KeyGestureConfig.defaultProfile(false), KeyGestureConfig.qwertyPreset(false, false))
        assertEquals(classic.longPressMap, daily.longPressMap)
        assertEquals(classic.swipeDownMap, daily.swipeDownMap)
        assertEquals(26, daily.swipeUpMap.size)
        assertTrue(daily.swipeUpMap.values.all {
            it.type == KeyGestureActionType.COMMIT_TEXT || it.type == KeyGestureActionType.COMMIT_PAIRED
        })
        assertEquals("：", daily.resolveSwipeUp('q')?.text)
        assertEquals("；", daily.resolveSwipeUp('f')?.text)
        assertEquals("+", daily.resolveSwipeUp('i')?.text)
        assertEquals("】", daily.resolveSwipeUp('l')?.rightText)
    }

    @Test fun editorSavesOnlyOverridesAndKeepsThemAcrossPresets() {
        val base = KeyGestureConfigCodec.defaultProfile(classic = false)
        assertEquals("", KeyGestureConfigCodec.toDeltaJson(base, classic = false))
        val custom = base.copy(swipeUp = base.swipeUp + ('i' to base.swipeUp.getValue('m')))
        val json = KeyGestureConfigCodec.toDeltaJson(custom, classic = false)
        for (classic in listOf(false, true)) {
            val defaults = KeyGestureConfig.qwertyPreset(true, classic)
            val resolved = KeyGestureConfig.fromJson(json, defaults)
            assertEquals("@", resolved.resolveSwipeUp('i')?.text)
            assertEquals(defaults.resolveSwipeUp('q'), resolved.resolveSwipeUp('q'))
            assertEquals("@", KeyGestureConfigCodec.fromJsonOrDefault(json, classic = classic).swipeUp['i']?.text)
        }
    }
}

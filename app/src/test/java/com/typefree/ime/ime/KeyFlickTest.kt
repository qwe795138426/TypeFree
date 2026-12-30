package com.typefree.ime.ime

import com.typefree.ime.ime.KeyFlick.Phase
import com.typefree.ime.ui.screens.KeyGestureConfigCodec
import org.junit.Assert.*
import org.junit.Test

class KeyFlickTest {
    @Test fun directKeysAreLiteralAndNumbersFollowPhysicalOrder() {
        for (chinese in listOf(true, false)) {
            val p = KeyGestureConfig.qwertyPreset(chinese, classic = false, direct = true)
            assertEquals(26, p.swipeUpMap.size)
            assertEquals("1234567890", "qwertyuiop".map { p.resolveSwipeUp(it)!!.text }.joinToString(""))
            assertEquals(if (chinese) "？" else "?", p.resolveSwipeUp('m')!!.text)
            assertEquals(KeyGestureConfig.defaultProfile(chinese).longPressMap, p.longPressMap)
            for (binding in p.swipeUpMap.values) {
                assertEquals(KeyGestureActionType.COMMIT_TEXT, binding.type)
                assertEquals(1, binding.text.length)
                assertEquals(binding.text, binding.compactKeycapBadge())
            }
        }
    }

    @Test fun editorAndRuntimeAgreeWithoutSavingLayoutAsCustomOverrides() {
        val base = KeyGestureConfigCodec.defaultProfile(classic = false, direct = true)
        assertEquals("", KeyGestureConfigCodec.toDeltaJson(base, classic = false, direct = true))
        val edited = base.copy(swipeUp = base.swipeUp + ('q' to base.swipeUp.getValue('m')))
        val json = KeyGestureConfigCodec.toDeltaJson(edited, classic = false, direct = true)
        val classic = KeyGestureConfig.fromJson(json, KeyGestureConfig.defaultProfile(true))
        assertEquals("？", classic.resolveSwipeUp('q')?.text)
        assertEquals("？", classic.resolveSwipeUp('w')?.text)
    }

    @Test fun quickFlickIsShorterButSlowDriftDoesNotFire() {
        for (d in listOf(1f, 2f, 3.5f)) {
            val fast = KeyFlick(56*d, d, true, false)
            assertEquals(Phase.UP, fast.move(d, -12*d, 45))
            val slow = KeyFlick(56*d, d, true, false)
            assertEquals(Phase.TAP, slow.move(d, -12*d, 180))
            assertTrue(slow.suppressHold)
            assertEquals(Phase.UP, slow.move(d, -18*d, 240))
        }
    }

    @Test fun releaseToleratesJitterButWithdrawnFlickIsTerminal() {
        val f = KeyFlick(50f, 1f, true, true)
        assertEquals(Phase.UP, f.move(0f, -17f, 120))
        assertEquals(Phase.UP, f.move(4f, -10f, 160))
        assertEquals(Phase.CANCELLED, f.move(0f, -4f, 170))
        assertEquals(Phase.CANCELLED, f.move(0f, 30f, 220))
    }

    @Test fun cellEdgesKeepQuickTapsAndRejectNeighbourDrags() {
        val f = KeyFlick(54f, 1f, true, false)
        assertTrue(f.acceptsTap(-9f, 12f, 36, 54, 80))
        assertFalse(f.acceptsTap(-9f, 12f, 36, 54, 200))
        assertFalse(f.acceptsTap(53f, 20f, 36, 54, 80))
        assertFalse(f.acceptsTap(15f, 78f, 36, 54, 90))
        assertTrue(f.acceptsTap(6f, -4f, 36, 54, 115))
    }

    @Test fun disabledGestureAndSidewaysEscapeDoNotArm() {
        val f = KeyFlick(48f, 1f, false, true)
        assertEquals(Phase.TAP, f.move(0f, -20f, 100))
        assertFalse(f.suppressHold)
        assertEquals(Phase.CANCELLED, f.move(34f, 3f, 150))
        assertEquals(Phase.CANCELLED, f.move(0f, 32f, 190))
    }
}

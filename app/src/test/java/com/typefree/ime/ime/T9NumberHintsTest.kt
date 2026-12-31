package com.typefree.ime.ime

import com.typefree.ime.data.KeycapBadgeMode
import org.junit.Assert.*
import org.junit.Test

class T9NumberHintsTest {
    private val default = KeyGestureConfig.defaultT9Profile()

    private fun hints(key: Char, mode: KeycapBadgeMode, profile: T9KeyGestureProfile = default) =
        t9TopHints(mode, key, profile.resolveSwipeUp(key), profile.resolveLongPress(key))

    @Test fun letterKeysKeepADistinctSwipeNumberAlongsideTheHoldBadge() {
        val actual = ('2'..'9').map { hints(it, KeycapBadgeMode.LONG_PRESS) }
        assertEquals(('2'..'9').map { T9TopHints("Aa", "↑$it") }, actual)
    }

    @Test fun spaceShowsZeroWithoutLabellingVoiceHoldAsADigit() {
        assertEquals(T9TopHints("", "↑0"), hints('0', KeycapBadgeMode.LONG_PRESS))
        assertEquals(KeyGestureActionType.SPACE_DEFAULT_HOLD, default.resolveLongPress('0')?.type)
    }

    @Test fun swipeAndHiddenModesKeepTheirOriginalBadgesAndKeyOneIsNotDuplicated() {
        for (key in KeyGestureConfig.ALL_T9_KEYS) {
            assertEquals(T9TopHints(key.toString()), hints(key, KeycapBadgeMode.SWIPE_UP))
            assertEquals(T9TopHints(""), hints(key, KeycapBadgeMode.NONE))
        }
        assertEquals(T9TopHints("1"), hints('1', KeycapBadgeMode.LONG_PRESS))
    }

    @Test fun customBindingsRoundTripAndHintsOnlyDescribeARealNumericSwipe() {
        val custom = default.copy(
            swipeUpMap = default.swipeUpMap + mapOf(
                '2' to KeyGestureBinding(KeyGestureActionType.COMMIT_TEXT, text = "7", label = "七"),
                '3' to KeyGestureBinding(KeyGestureActionType.COMMIT_TEXT, text = "word", label = "3"),
                '4' to KeyGestureBinding(KeyGestureActionType.NONE),
                '0' to KeyGestureBinding(KeyGestureActionType.COMMIT_PAIRED, text = "(", rightText = ")")
            ),
            swipeDownMap = default.swipeDownMap + ('2' to KeyGestureBinding(KeyGestureActionType.UNDO_LAST)),
            longPressMap = default.longPressMap + mapOf(
                '2' to KeyGestureBinding(KeyGestureActionType.COMMIT_TEXT, text = "长按"),
                '3' to KeyGestureBinding(KeyGestureActionType.NONE),
                '0' to KeyGestureBinding(KeyGestureActionType.COMMIT_TEXT, text = "自定义")
            )
        )
        val restored = KeyGestureConfig.t9FromJson(KeyGestureConfig.t9ToDeltaJson(custom))
        assertEquals(custom, restored)
        assertEquals(T9TopHints("长按", "↑7"), hints('2', KeycapBadgeMode.LONG_PRESS, restored))
        assertEquals(T9TopHints("", ""), hints('3', KeycapBadgeMode.LONG_PRESS, restored))
        assertEquals(T9TopHints("Aa"), hints('4', KeycapBadgeMode.LONG_PRESS, restored))
        assertEquals(T9TopHints("自定"), hints('0', KeycapBadgeMode.LONG_PRESS, restored))
        val withNumericZero = restored.copy(swipeUpMap = restored.swipeUpMap + ('0' to default.swipeUpMap.getValue('0')))
        assertEquals(T9TopHints("自定", "↑0"), hints('0', KeycapBadgeMode.LONG_PRESS, withNumericZero))
        assertEquals(T9TopHints("七"), hints('2', KeycapBadgeMode.SWIPE_UP, restored))
        assertEquals("7", restored.resolveSwipeUp('2')?.text)
        assertEquals("长按", restored.resolveLongPress('2')?.text)
        assertEquals(KeyGestureActionType.UNDO_LAST, restored.resolveSwipeDown('2')?.type)
        assertEquals("自定义", restored.resolveLongPress('0')?.text)
    }

    @Test fun defaultLongPressStripStillCommitsTheCenterDigitOrTheSelectedLetter() {
        val letters = listOf("ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ")
        for ((key, label) in ('2'..'9').zip(letters)) {
            assertEquals(key.toString(), default.resolveSwipeUp(key)?.text)
            assertEquals(KeyGestureActionType.T9_LETTER_STRIP, default.resolveLongPress(key)?.type)
            val (choices, center) = T9LongPressStripHelper.buildLetterStripOptions(key.toString(), label)
            fun release(dx: Float) = choices[T9LongPressStripHelper.computeSelectedIndex(dx, 23f, center, choices.size)]
            assertEquals(key.toString(), release(0f))
            assertEquals(label.first().toString(), release(-500f))
            assertEquals(label.last().lowercase(), release(500f))
        }
        assertEquals("0", default.resolveSwipeUp('0')?.text)
        assertEquals(KeyGestureActionType.SPACE_DEFAULT_HOLD, default.resolveLongPress('0')?.type)
    }
}

package com.typefree.ime.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.KeycapBadgeMode
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.KeyGestureConfig
import com.typefree.ime.ime.KeyboardMetrics

/** A representative row, not a second live IME. It never dispatches text or voice actions. */
@Composable
internal fun KeyboardSample(settings: AppSettings, metrics: KeyboardMetrics, t9: Boolean, edit: (Boolean) -> Unit) {
    val chinese = settings.lastQwertyIsChinese
    val keys = remember(t9, chinese, settings.customKeyGesturesJson, settings.customT9KeyGesturesJson,
        settings.classicChineseSwipeUp, settings.everydayChineseSwipeUp, settings.keycapBadgeMode) {
        val profile = if (t9) null else KeyGestureConfig.fromJson(settings.customKeyGesturesJson,
            KeyGestureConfig.qwertyPreset(chinese, settings.classicChineseSwipeUp,
                direct = !settings.classicChineseSwipeUp && !settings.everydayChineseSwipeUp))
        val digits = if (t9) KeyGestureConfig.t9FromJson(settings.customT9KeyGesturesJson) else null
        (if (t9) "456" else "zxcvbnm").map { key ->
            val binding = when (settings.keycapBadgeMode) {
                KeycapBadgeMode.SWIPE_UP -> profile?.resolveSwipeUp(key) ?: digits?.resolveSwipeUp(key)
                KeycapBadgeMode.LONG_PRESS -> profile?.resolveLongPress(key) ?: digits?.resolveLongPress(key)
                KeycapBadgeMode.NONE -> null
            }
            val label = when (key) {
                '4' -> "GHI"
                '5' -> "JKL"
                '6' -> "MNO"
                else -> if (chinese) key.uppercase() else key.toString()
            }
            label to binding?.compactKeycapBadge().orEmpty()
        }
    }
    val colors = MaterialTheme.colorScheme
    val editLabel = tr("编辑按键", "Edit keys", "編輯按鍵")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainer)
        .clickable(onClickLabel = editLabel) { edit(t9) }.padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (chinese) "你好" else "Hello", color = colors.primary, fontSize = metrics.candidateFontSizeSp.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(if (chinese) "你" else "Hi", fontSize = metrics.candidateFontSizeSp.sp, maxLines = 1)
            Spacer(Modifier.weight(1f))
            Text(editLabel, style = MaterialTheme.typography.labelMedium, color = colors.primary, maxLines = 1)
        }
        if (metrics.showNumberRow) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                "1234567890".forEach { Text(it.toString(), fontSize = 13.sp) }
            }
        }
        val height = metrics.keyAreaHeight / (if (metrics.showNumberRow) 5f else 4f)
        Row(Modifier.fillMaxWidth().padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            keys.forEach { (letter, badge) ->
                Column(Modifier.weight(1f).height(height.coerceAtLeast(42.dp)).background(colors.surface, RoundedCornerShape(8.dp)),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    if (badge.isNotEmpty()) Text(badge, fontSize = 11.sp, lineHeight = 13.sp, color = colors.onSurfaceVariant, maxLines = 1)
                    Text(letter, fontSize = (18 * metrics.keyFontScale).sp, lineHeight = (21 * metrics.keyFontScale).sp, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(metrics.liftHeight / 2f))
    }
}

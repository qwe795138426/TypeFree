package com.typefree.ime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.i18n.tr
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette
import kotlinx.coroutines.delay

/** Replaces the active keyboard body across voice, in-place and selection entry.
 * Inline and non-persistent. The proposal is immutable; the UI returns only a local
 * index, never replacement text. A new stage gets a fresh click target and scroll. */
@Composable
internal fun VoiceReviewPanel(review: VoiceReview, modifier: Modifier) = key(review) {
    DisposableEffect(review) { onDispose { review.dismiss() } }
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(review) { delay(300); ready = true } // don't carry a double tap to the next stage
    val palette = LocalTypeFreeKeyboardPalette.current
    val phase = review.phase
    val sending = phase == VoiceReview.Phase.SEND || phase == VoiceReview.Phase.SEND_AND_EDIT
    val picking = phase == VoiceReview.Phase.PICK
    val selecting = review.scope == "select"
    val target = when (review.scope.substringBefore(':')) {
        "selection" -> tr("整个选区", "Entire selection", "整個選區")
        "previous" -> tr("上一轮全文", "Entire previous turn", "上一輪全文")
        "sentence" -> tr("末句", "Last sentence")
        "line" -> tr("指定行", "Line")
        "paragraph" -> tr("指定段落", "Paragraph")
        "turn" -> tr("本次成稿", "Draft")
        else -> tr("原文位置", "Location")
    }
    val title = when {
        sending -> tr("只发送下方原文给模型？", "Send only this passage to the model?", "只傳送下方原文給模型？")
        picking -> tr("有多处匹配，指的是哪一处？", "Which occurrence?", "有多處符合，指的是哪一處？")
        selecting -> tr("选中这里？", "Select this text?", "選取這裡？")
        else -> tr("这样修改？", "Apply this change?", "這樣修改？")
    }
    val action = when (phase) {
        VoiceReview.Phase.SEND -> tr("发送并预览", "Send & preview", "傳送並預覽")
        VoiceReview.Phase.SEND_AND_EDIT -> tr("发送并修改", "Send & apply", "傳送並修改")
        else -> if (selecting) tr("选中", "Select", "選取") else tr("应用", "Apply", "套用")
    }
    Column(modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        Text(title, color = palette.keyTextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(tr("口述：", "Speech: ", "口述：") + review.speech, color = palette.keyTextMuted, fontSize = 13.sp)
            review.items.forEachIndexed { i, item ->
                Column(Modifier.fillMaxWidth().background(palette.keyBorder.copy(alpha = .22f), RoundedCornerShape(10.dp)).padding(8.dp)) {
                    val line = item.line
                    val location = tr("第 $line 行", "Line $line")
                    Text(if (review.scope == "turn") target else "$target · $location", color = palette.keyTextMuted, fontSize = 12.sp)
                    if (picking) Text("${i + 1}.  ${item.left}【${item.old}】${item.right}",
                        color = palette.keyTextMuted, fontSize = 13.sp)
                    if (item.old.isNotEmpty()) Text((if (sending || selecting) "" else "−  ") + item.old,
                        color = palette.keyTextPrimary, fontSize = 15.sp)
                    if (!sending && !selecting) Text("+  " + item.draft.ifEmpty { tr("删除", "Delete", "刪除") },
                        color = palette.panelAccentSolid, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    if (picking) TextButton(onClick = { review.choose(i) }, enabled = ready,
                        modifier = Modifier.align(Alignment.End)) { Text("$action · ${i + 1}") }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { review.dismiss() }) { Text(tr("取消", "Cancel", "取消")) }
            if (!picking) Button(onClick = { review.choose(0) }, enabled = ready) { Text(action) }
        }
    }
}

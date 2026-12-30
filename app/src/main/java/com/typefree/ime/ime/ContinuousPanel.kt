package com.typefree.ime.ime

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.ime.ui.theme.LocalTypeFreeKeyboardPalette

enum class ContinuousControl { START, PAUSE, RESUME, END, CANCEL }

data class ContinuousUi(
    val status: String,
    val paused: Boolean = false,
    val finishing: Boolean = false,
    val preview: String? = null
)

@Composable
internal fun ContinuousButton(state: ImeUiState, onAction: (ImeUiAction) -> Unit, modifier: Modifier) {
    if (Build.VERSION.SDK_INT < 31 || state.isIncognitoMode || state.isAiInlineInputActive ||
        ImeLogic.isPasswordEditorInputType(state.currentInputType)) return
    val palette = LocalTypeFreeKeyboardPalette.current
    androidx.compose.runtime.key(state.inputSessionToken) {
        Text(
            if (state.effectiveSelectedText.isBlank()) "智能连说" else "口述纠错",
            color = palette.panelAccentSolid, fontSize = 13.sp,
            modifier = modifier.background(palette.keyCapBg)
                .clickable(onClick = continuousStartClick(state.inputSessionToken, onAction))
                .padding(8.dp)
        )
    }
}

@Composable
internal fun ContinuousPanel(ui: ContinuousUi, onAction: (ImeUiAction) -> Unit) {
    val palette = LocalTypeFreeKeyboardPalette.current
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        val heading = when {
            ui.paused -> "已暂停 · 麦克风关闭"
            ui.finishing -> "正在收尾"
            else -> "● 连续听写中 · 停顿分段"
        }
        Text(heading, color = palette.panelAccentSolid, fontSize = 15.sp)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text(ui.status, color = palette.keyTextPrimary, fontSize = 14.sp)
            Text(ui.preview ?: "用已配置的 AI 识别意图。可说「把刚才这些整理成通知」或「撤销」。静音 20 秒或满 2 分钟停止。",
                color = palette.keyTextMuted, fontSize = 13.sp)
        }
        Row {
            if (!ui.finishing) {
                TextButton(onClick = { onAction(ImeUiAction.Continuous(if (ui.paused) ContinuousControl.RESUME else ContinuousControl.PAUSE)) }) {
                    Text(if (ui.paused) "继续" else "暂停")
                }
                TextButton(onClick = { onAction(ImeUiAction.Continuous(ContinuousControl.END)) }) { Text("结束") }
            }
            TextButton(onClick = { onAction(ImeUiAction.Continuous(ContinuousControl.CANCEL)) }) { Text("丢弃未上屏") }
        }
    }
}

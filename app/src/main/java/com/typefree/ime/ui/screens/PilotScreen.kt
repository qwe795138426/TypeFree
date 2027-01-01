package com.typefree.ime.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.typefree.ime.data.AppSettings
import com.typefree.ime.ime.PilotDeck
import com.typefree.ime.ime.PilotFailure
import com.typefree.ime.ime.PilotReport
import com.typefree.ime.ime.PilotRow
import com.typefree.ime.ime.PilotStop
import com.typefree.ime.network.PilotSession
import com.typefree.ime.network.PilotTicket
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Separate destination, not the editable connectivity tester. No TextField, clipboard,
 * activity result, saveable consent, background worker, or automatic start. */
@Composable
internal fun PilotScreen(settings: StateFlow<AppSettings>, close: () -> Unit) {
    if (!com.typefree.ime.BuildConfig.SEMANTIC_PILOT_TRIAL) return
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val ticket = remember { PilotTicket(context.noBackupFilesDir) }
    val session = remember { PilotSession({ settings.value }, ticket) }
    val binding = session.binding
    val current by settings.collectAsState()
    val initial = remember { current }
    var consent by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf(false) }
    var samples by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(PilotReport(emptyList(), 0)) }
    val blocked = if (initial !== current) PilotStop.ROUTE else session.blocked()
    val ready = !running && !finished && blocked == null
    DisposableEffect(current) {
        if (initial !== current) { dialog = false; consent = false; session.cancel() }
        onDispose { }
    }
    val leave = { session.cancel(); close() }
    BackHandler { leave() }
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                dialog = false; consent = false
                if (running) session.cancel()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); session.cancel() }
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = leave) { Text("返回") }
            if (running) Button(onClick = { session.cancel() }) { Text("取消本批") }
        }
        Text("DeepSeek 合成评测 · 新批次 196", style = MaterialTheme.typography.titleLarge)
        Text(when {
            running -> "正在核对 ${report.rows.lastOrNull()?.id.orEmpty()} · 已尝试 ${report.requests}/11 次"
            finished -> report.stop?.let { "已停止：${it.label}" } ?: "本批已结束 · 请逐项核对，不代表发布通过"
            blocked != null -> "无法开始：${blocked.label}"
            else -> "新批次尚未发送 · 仅使用现有余额，按当前连接正常计费"
        })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("这是独立的第 196 版试用批次，不是续跑 195。旧批次和授权不沿用，需要重新确认。")
            Text("当前绑定：" + (session.model?.let { "DeepSeek · $it" } ?: "未核准"))
            Text("账户与线路版本 #$binding · ${session.origin}。编号仅绑定本次应用配置，不是服务商身份认证。切换配置即失效。")
            Text("每次请求体最多 ${PilotDeck.BODY_LIMIT} 字节。生成长度和思考模式按服务默认，不沿用日常思考设置。当前官方 Flash 默认开启高强度思考，每次生成额度默认 64K tokens（含思考），不是本应用设置的上限。其他线路或服务更新后可能不同。")
            Text("按实际输入和输出计费，思考也可能产生较高费用，无固定金额上限。超时、截断或响应过大仍可能计费。仅限已有余额；若有自动充值、透支、额外扣款或计费不明，请勿启动。")
            Text("只发送下列 10 条合成口述及必要的协议字段，最多 11 次请求。仅最后一轮允许再发一次合成成稿供复核。模拟编辑器不连接当前输入框，不使用麦克风、剪贴板或历史。重复位置按预案模拟选择第二处。")
            Text("本批只能启动一次。每次请求最多等待 ${PilotDeck.REQUEST_TIMEOUT_MS / 1000} 秒，请保持本页在前台。可随时取消；取消、离开或失败均不重试，无法收回已发送的请求。结果只在本页内存展示，退出即丢弃。")
            OutlinedButton(onClick = { samples = !samples }) { Text(if (samples) "收起样本" else "查看 10 条固定样本") }
            if (samples) PilotDeck.cases().forEach { Text("${it.id} · ${it.speech}\n本地模拟原文：${it.doc}") }
            if (!running && !finished) {
                Row {
                    Checkbox(checked = consent, enabled = ready, onCheckedChange = { consent = it })
                    Text("我已确认线路、服务默认生成与思考的费用风险，同意新批次 196 从 #$binding 当前账户的已有余额扣费，不授权充值、订阅或其他扣款。")
                }
                Button(enabled = ready && consent, onClick = { dialog = true }) { Text("核对并开始…") }
            }
            if (running || finished) {
                Text("已进入 ${report.rows.size}/10 轮 · 实际尝试 ${report.requests}/11 次 · 模拟写入 ${report.rows.sumOf { it.writes }} 次")
                Text("本地安全拒绝后继续：${report.rows.count { it.failure != null }} 轮；仍计失败。")
                Text("首答与客户端分别判定。W 仅核对结构，请人工检查正式短通知、下午四至五点、204 室，不能带旧时间、元指令或新增安排。")
                report.rows.forEach { PilotResult(it) }
            }
        }
    }
    if (dialog && ready && consent) AlertDialog(
        onDismissRequest = { dialog = false }, title = { Text("启动新批次 196？") },
        text = { Text("这不是续跑 195。仅当前 DeepSeek · ${session.model} · #$binding。10 轮，最多 11 次，每次最多等待 ${PilotDeck.REQUEST_TIMEOUT_MS / 1000} 秒。生成和思考按服务默认（官方 Flash 当前为高强度思考、默认 64K tokens/次）。按实际用量计费，金额不封顶，仅用已有余额。启动后不可重跑。") },
        dismissButton = { TextButton(onClick = { dialog = false }) { Text("暂不启动") } },
        confirmButton = { Button(onClick = {
            if (!running && !finished && consent && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                val approved = consent
                dialog = false; running = true; consent = false
                scope.launch {
                    try {
                        session.approveBalance(binding, approved)
                        report = session.start(consent = approved) { report = it }
                    }
                    catch (e: PilotFailure) { report = report.copy(stop = e.stop) }
                    catch (_: Exception) { report = report.copy(stop = PilotStop.SERVICE) }
                    finally { running = false; finished = true }
                }
            }
        }) { Text("使用余额并启动 196") } }
    )
}

@Composable
private fun PilotResult(row: PilotRow) {
    fun flag(ok: Boolean) = if (ok) "符合" else "未通过"
    Text(buildString {
        append("${row.id} · 首答 ${row.first} · ${if (row.first == "—") "无首答" else flag(row.modelOk)}")
        if (row.id == "W") append("（仅结构，待人工） · 复核 ${row.audit}")
        if (row.checks.isNotEmpty()) append("\n" + row.checks)
        row.failure?.let { append("\n" + it.label + " · 本轮未通过") }
        append("\n客户端 ${row.decision} · ${flag(row.clientOk)} · 确认 ${row.cards.size} ${row.cards.joinToString()}")
        append("\n目标 ${row.range} ${row.targetOk?.let(::flag).orEmpty()} · 写入 ${row.writes} · 回读 ${flag(row.readback)}")
        if (row.writes > 0) append(" · 撤销 ${flag(row.undo)}")
        if (row.restoredSpeech) append("（恢复口述原稿）")
        row.writeMicros?.let { append(" · 写入回读 $it μs") }
        if (row.value.isNotEmpty()) append("\n合成载荷：${row.value}")
        if (row.draft.isNotEmpty() && row.draft != row.value) append("\n未应用合成稿：${row.draft}")
        row.attempts.forEachIndexed { i, a ->
            append("\n#${i + 1} · ${row.outbound[i]} · HTTP ${a.http.takeIf { it > 0 } ?: "—"} · ${a.finish} · ${a.model.label} · ${a.output.label} · 等待完整响应或失败 ${a.waitMs} ms")
        }
    }, style = MaterialTheme.typography.bodyMedium)
}

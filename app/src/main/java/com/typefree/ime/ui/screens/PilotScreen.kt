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
import com.typefree.ime.network.PilotBatchStore
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Separate destination: no text input, reusable consent, or automatic start. */
@Composable
internal fun PilotScreen(settings: StateFlow<AppSettings>, close: () -> Unit) {
    if (!com.typefree.ime.BuildConfig.SEMANTIC_PILOT_TRIAL) return
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val store = remember { PilotBatchStore(context.noBackupFilesDir) }
    val legacy = remember(store) { store.legacySpent() }
    val current by settings.collectAsState()
    var session by remember { mutableStateOf<PilotSession?>(null) }
    var consent by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf(false) }
    var samples by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var recent by remember(store) { mutableStateOf(store.recent()) }
    var running by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(PilotReport(emptyList(), 0)) }
    val displayed = session
    val blocked = if (displayed?.isBoundTo(current) == false) PilotStop.ROUTE else displayed?.blocked()
    val ready = displayed != null && !running && !finished && blocked == null
    DisposableEffect(current) {
        if (session?.isBoundTo(current) == false) { dialog = false; consent = false; session?.cancel() }
        onDispose { }
    }
    val leave = { session?.cancel(); close() }
    BackHandler { leave() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                dialog = false; consent = false
                session?.cancel()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); session?.cancel() }
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = leave) { Text("返回") }
            if (running) Button(onClick = { session?.cancel() }) { Text("取消本批") }
        }
        Text("DeepSeek 合成评测", style = MaterialTheme.typography.titleLarge)
        Text(when {
            running -> "正在核对批次 #${displayed?.displayBatchId.orEmpty()} · 已尝试 ${report.requests}/11 次"
            finished -> report.stop?.let { "已停止：${it.label}" } ?: "本批已结束 · 请逐项核对，不代表发布通过"
            blocked != null -> "无法开始：${blocked.label}"
            displayed != null -> "独立批次 #${displayed.displayBatchId} 尚未发送"
            else -> "请选择准备新批次。打开本页或升级均不会发送请求。"
        })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (legacy.isNotEmpty()) Text("旧批 ${legacy.joinToString("、")} 已消费，不可重跑。旧版详情不在此页恢复。")
            OutlinedButton(enabled = !running, onClick = {
                if (!running && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    session?.cancel()
                    consent = false; dialog = false; finished = false
                    report = PilotReport(emptyList(), 0)
                    session = PilotSession({ settings.value }, store.newTicket())
                }
            }) { Text("准备一个独立新批次（不发送）") }
            if (displayed != null) {
                Text("当前绑定：" + (displayed.model?.let { "DeepSeek · $it" } ?: "未核准"))
                Text("账户与线路版本 #${displayed.binding} · ${displayed.origin}。编号仅绑定本次应用配置，不是服务商身份认证。切换配置后须重新准备并确认。")
            }
            Text("每次请求体最多 ${PilotDeck.BODY_LIMIT} 字节。生成和思考按服务默认，不沿用日常思考设置。当前官方 Flash 默认开启高强度思考、默认 64K 生成 tokens（含思考）；其他线路或服务更新后可能不同。")
            Text("按实际输入和输出计费，金额不固定。超时、截断、取消或响应过大仍可能计费。仅限已有余额；若有自动充值、透支、额外扣款或计费不明，请勿启动。")
            Text("只发送 10 条预登记合成口述及必要协议字段，最多 11 次请求，只有 W 可复核同一合成成稿。本地模拟编辑不接当前输入框，不用麦克风、剪贴板或历史。重复位置按预案模拟选择第二处。")
            Text("一次只运行一批，每次请求最多等待 ${PilotDeck.REQUEST_TIMEOUT_MS / 1000} 秒。请保持本页在前台；取消、离开、失败或进程重启均不续跑。历史仅保留脱敏请求登记与结果摘要，不保存口述或成稿。")
            OutlinedButton(onClick = { samples = !samples }) { Text(if (samples) "收起样本" else "查看 10 条固定样本") }
            if (samples) PilotDeck.cases().forEach { Text("${it.id} · ${it.speech}\n本地模拟原文：${it.doc}") }
            if (displayed != null && !running && !finished) {
                Row {
                    Checkbox(checked = consent, enabled = ready, onCheckedChange = { consent = it })
                    Text("我确认仅对批次 #${displayed.displayBatchId} 同意使用 #${displayed.binding} 当前账户已有余额，并接受服务默认生成和思考的费用风险。不授权充值、订阅或其他扣款。")
                }
                Button(enabled = ready && consent, onClick = { dialog = true }) { Text("核对并开始…") }
            }
            if (running || finished) {
                Text("已进入 ${report.rows.size}/10 轮 · 实际尝试 ${report.requests}/11 次 · 模拟写入 ${report.rows.sumOf { it.writes }} 次")
                Text("本地安全拒绝后继续：${report.rows.count { it.failure != null }} 轮；仍计失败。")
                Text("首答与客户端分别判定。W 仅核对结构，请人工检查正式短通知、下午四至五点、204 室，不能带旧时间、元指令或新增安排。")
                report.rows.forEach { PilotResult(it) }
            }
            OutlinedButton(onClick = { recent = store.recent(); showHistory = !showHistory }) {
                Text(if (showHistory) "收起本机批次摘要" else "查看本机批次摘要")
            }
            if (showHistory) {
                if (recent.isEmpty()) Text("没有新的本机批次记录。")
                recent.forEach { batch ->
                    val status = when (batch.outcome) {
                        null -> "已领取，无终态摘要（可能运行中或中断；不可续跑）"
                        "END" -> "本批已结束（不代表通过）"
                        else -> "已停止：${PilotStop.valueOf(batch.outcome).label}"
                    }
                    val updated = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(batch.observedAt))
                    val binding = batch.binding?.let { " · 确认时绑定 #$it" }.orEmpty()
                    Text("#${batch.displayId}$binding · $updated · $status\n出站前登记 ${batch.registered}/11 次，不代表实际账单。")
                    batch.rows.forEach { row ->
                        Text("${row.id} · ${row.first} · 首答${if (row.modelOk) "符合" else "未通过"} · 客户端${if (row.clientOk) "符合" else "未通过"}" +
                            (if (row.localRefusal) " · 本地拒绝后继续" else "") +
                            " · 尝试 ${row.attempts} · 写入 ${if (row.wrote) 1 else 0} · 撤销 ${if (row.undo) 1 else 0}")
                    }
                }
            }
        }
    }
    if (dialog && ready && consent && displayed != null) AlertDialog(
        onDismissRequest = { dialog = false; consent = false }, title = { Text("启动独立批次 #${displayed.displayBatchId}？") },
        text = { Text("仅当前 DeepSeek · ${displayed.model} · #${displayed.binding}。10 轮、最多 11 次，按服务默认生成和思考、实际用量计费，仅用已有余额。此确认仅对该批有效，旧批不可续跑。") },
        dismissButton = { TextButton(onClick = { dialog = false; consent = false }) { Text("暂不启动") } },
        confirmButton = { Button(onClick = {
            if (session === displayed && !running && !finished && consent && dialog &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                dialog = false; running = true; consent = false
                scope.launch {
                    try {
                        displayed.approveBalance(displayed.binding, prepaidOnly = true, displayedBatchId = displayed.batchId)
                        report = displayed.start(consent = true) { report = it }
                    }
                    catch (e: PilotFailure) { report = report.copy(stop = e.stop) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { report = report.copy(stop = PilotStop.SERVICE) }
                    finally { running = false; finished = true; recent = store.recent() }
                }
            }
        }) { Text("使用已有余额并启动此批") } }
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

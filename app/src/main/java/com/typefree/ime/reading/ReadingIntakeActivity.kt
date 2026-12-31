package com.typefree.ime.reading

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PersistableBundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.typefree.core.offline.AiTask
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.ToneStyle
import kotlinx.coroutines.*

class ReadingIntakeActivity : Activity() {
    private val scope = MainScope()
    private val signal = CancellationSignal()
    private val app get() = application as TypeFreeApp
    private lateinit var panel: LinearLayout
    private var pending: Snapshot? = null
    private var cloudDisclosed = false
    private var active: ReadingRequest? = null
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED) // PROCESS_TEXT never replaces the selection.
        if (savedInstanceState != null || isLaunchedFromHistory()) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        title = "TypeFree · 阅读整理"
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(panel) })
        screen("正在读取分享内容…")
        scope.launch {
            try {
                val material = withContext(Dispatchers.IO) {
                    when (val source = sourceOf(intent.action, intent.type)) {
                        Source.PDF -> sharedPdf(intent, signal)
                        Source.SELECTION -> snapshot(source, intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
                        Source.SHARE -> snapshot(source, intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
                    }
                }
                preview(material)
            } catch (e: CancellationException) { throw e }
            catch (e: IntakeError) { screen(e.hint) }
            catch (_: Exception) { screen("材料格式异常或 PDF 无法解析。$SHARE_AGAIN") }
        }
    }

    private fun isLaunchedFromHistory() = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    private fun preview(material: Snapshot) {
        val settings = app.repository.settings.value
        val plan = app.aiEngine.resolveRoutePlan(AiTask.TEXT_TRANSFORM, settings)
        pending = material
        cloudDisclosed = plan.egressAllowed
        val notice = if (cloudDisclosed) "全文可能发送到云端模型（包括本机失败时）。" else "仅本机模型，不发送到云端。"
        screen("${material.scope}\n${plan.badge.shortLabel} · $notice\n仅发送文字，不抓取网页。确认整理后才处理。")
        button("整理摘要") { startReading(material, ReadingIntent.SUMMARIZE) }
        button("整理并复制摘要") { startReading(material, ReadingIntent.SUMMARIZE_AND_COPY) }
        label(material.text)
    }

    // Internal call only. The unified router must supply a trusted intent, never an Intent extra.
    internal fun startReading(material: Snapshot, operation: ReadingIntent) {
        if (pending !== material || !resumed || !hasWindowFocus() || active != null || isFinishing) return
        val settings = app.repository.settings.value
        if (!cloudDisclosed && app.aiEngine.isEgressAllowed(settings, AiTask.TEXT_TRANSFORM)) {
            preview(material)
            return
        }
        pending = null
        val request = ReadingRequest(material, operation)
        active = request
        screen("${material.scope}\n正在整理…")
        scope.launch {
            val summary = try {
                val output = app.aiEngine.runTextTransform(
                    settings = settings.copy(dictionary = emptyList()),
                    activeStyle = ToneStyle(name = "摘要", emoji = "", summary = "", promptInstruction = SUMMARY_TASK),
                    rawOrSelectedText = request.input,
                    explicitInstruction = SUMMARY_TASK,
                    includePersonalSlots = false
                ).getOrThrow().finalOutput
                ensureActive()
                request.accept(output)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (active !== request || isFinishing) return@launch
            if (summary == null) {
                request.cancel()
                active = null
                screen("未生成摘要。请检查文本模型配置或缩短材料。")
                button("返回材料") { preview(material) }
            } else {
                screen("${material.scope} · 摘要")
                button("复制摘要") { copy(request, true) }
                label(summary)
                copy(request, false)
            }
        }
    }

    private fun copy(request: ReadingRequest, manual: Boolean) {
        try {
            val done = request.deliver(resumed && hasWindowFocus() && !isFinishing && active === request, manual) {
                val clip = ClipData.newPlainText("TypeFree 摘要", it)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true)
                }
                getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip)
            }
            if (done) finish()
        } catch (_: Exception) { label("复制失败，请重试。") }
    }

    private fun screen(message: String) {
        panel.removeAllViews()
        label(message)
        button("关闭") { finish() }
        (panel.parent as ScrollView).scrollTo(0, 0)
    }
    private fun label(value: String) = panel.addView(TextView(this).apply { textSize = 17f; text = value })
    private fun button(value: String, action: () -> Unit) = panel.addView(Button(this).apply {
        text = value
        filterTouchesWhenObscured = true
        setOnClickListener { action() }
    })
    override fun onResume() { super.onResume(); resumed = true }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onStop() {
        pending = null
        active?.cancel()
        active = null
        scope.cancel()
        signal.cancel()
        super.onStop()
        finish()
    }
}

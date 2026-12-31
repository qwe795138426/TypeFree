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
import android.widget.EditText
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.EditorInfo
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.typefree.core.offline.AiTask
import com.typefree.ime.TypeFreeApp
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
    private var binding: ReadingPreview? = null
    private var command: EditText? = null
    private var generation: Job? = null
    private fun foreground() = resumed && hasWindowFocus() && !isFinishing && !isDestroyed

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
                        Source.SHARE -> sharedText(
                            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
                            intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString(),
                            intent.getCharSequenceExtra(Intent.EXTRA_TITLE)?.toString()
                        )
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
        binding?.close()
        command = null
        val settings = app.repository.settings.value
        val plan = app.aiEngine.resolveRoutePlan(AiTask.TEXT_TRANSFORM, settings)
        pending = material
        cloudDisclosed = plan.egressAllowed
        val notice = if (cloudDisclosed) "收到的材料可能发送到云端模型（包括本机失败时）。" else "仅本机模型，不发送到云端。"
        screen("${material.scope}\n${plan.badge.shortLabel} · $notice\n语音按键盘设置识别。确认整理后才处理正文。")
        val input = EditText(this).apply {
            hint = "用 TypeFree 麦克风说「整理成三条，复制到剪贴板」"
            maxLines = 2
            isSaveEnabled = false
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            filterTouchesWhenObscured = true
        }
        val session = ReadingPreview(material, { foreground() && input.hasFocus() && command === input },
            { pending }, ::startReading)
        binding = session
        command = input
        input.privateImeOptions = session.editorHint
        input.setOnFocusChangeListener { _, focused -> if (focused) session.bind() else session.close() }
        panel.addView(input)
        input.requestFocus()
        session.bind()
        val actions = LinearLayout(this)
        panel.addView(actions)
        button("整理摘要", actions) { startReading(material, ReadingIntent.SUMMARIZE) }
        button("整理并复制", actions) { startReading(material, ReadingIntent.SUMMARIZE_AND_COPY) }
        label(material.text)
    }

    // Internal call only. The unified router must supply a trusted intent, never an Intent extra.
    internal fun startReading(material: Snapshot, operation: ReadingIntent) {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (pending !== material || !foreground() || active != null) return
        binding?.close()
        binding = null
        command?.let { getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        command = null
        val settings = app.repository.settings.value
        if (!cloudDisclosed && app.aiEngine.isEgressAllowed(settings, AiTask.TEXT_TRANSFORM)) {
            preview(material)
            return
        }
        pending = null
        val request = ReadingRequest(material, operation)
        active = request
        val format = operation.points?.let { "$it 条要点" } ?: "摘要"
        val destination = if (operation.copyResult) "，完成后复制" else "，仅显示"
        screen("${material.scope}\n正在整理$format$destination…")
        generation = scope.launch {
            val summary = try {
                request.generate(app.aiEngine, settings)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (active !== request || !foreground()) return@launch
            if (summary == null) {
                request.cancel()
                active = null
                screen("未生成摘要。请检查文本模型配置或缩短材料。")
                button("返回材料") { preview(material) }
            } else {
                screen("${material.scope}\n摘要")
                request.countWarning?.let { label(it) }
                button("复制摘要") { copy(request, true) }
                label(summary)
                copy(request, false)
            }
        }
    }

    private fun copy(request: ReadingRequest, manual: Boolean) {
        try {
            val done = request.deliver(foreground() && active === request, manual) {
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
    private fun button(value: String, parent: LinearLayout = panel, action: () -> Unit) = parent.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
        text = value
        filterTouchesWhenObscured = true
        setOnClickListener { action() }
    })
    private fun loseFocus() {
        binding?.close()
        val request = active ?: return
        active = null
        request.cancel()
        generation?.cancel()
        if (!isFinishing) {
            screen("已停止整理。")
            button("返回材料") { if (foreground()) preview(request.material) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) binding?.bind() else loseFocus()
    }
    override fun onResume() { super.onResume(); resumed = true; binding?.bind() }
    override fun onPause() { resumed = false; loseFocus(); super.onPause() }
    override fun onStop() {
        loseFocus()
        pending = null
        binding = null
        command = null
        scope.cancel()
        signal.cancel()
        super.onStop()
        finish()
    }
}

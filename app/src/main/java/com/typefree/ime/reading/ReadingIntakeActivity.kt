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
import android.graphics.Color
import android.graphics.Rect
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.EditorInfo
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnLayout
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
        val canFind = ReadingFind.supports(material.source)
        val input = EditText(this).apply {
            hint = if (canFind) "用麦克风说「请在正文里找交付日期」或「整理成三条」"
            else "用 TypeFree 麦克风说「整理成三条，复制到剪贴板」"
            maxLines = 2
            isSaveEnabled = false
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            filterTouchesWhenObscured = true
        }
        panel.addView(input)
        val body = TextView(this).apply { textSize = 17f; text = material.text }
        fun samePreview() = foreground() && pending === material && command === input
        val showFind = if (canFind) addFindControls(body, ::samePreview) else null
        val session = ReadingPreview(material, { samePreview() && input.hasFocus() }, { pending },
            onFind = { original, matches ->
                if (original === material && samePreview() && input.hasFocus()) showFind?.invoke(matches)
            }, submit = ::startReading)
        binding = session
        command = input
        input.privateImeOptions = session.editorHint
        input.setOnFocusChangeListener { _, focused -> if (focused) session.bind() else session.close() }
        input.requestFocus()
        session.bind()
        val actions = LinearLayout(this)
        panel.addView(actions)
        button("整理摘要", actions) { startReading(material, ReadingIntent.SUMMARIZE) }
        button("整理并复制", actions) { startReading(material, ReadingIntent.SUMMARIZE_AND_COPY) }
        panel.addView(body)
    }

    private fun addFindControls(body: TextView, current: () -> Boolean): (List<IntRange>) -> Unit {
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        panel.addView(controls)
        val status = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val excerpt = TextView(this).apply { textSize = 17f }
        controls.addView(status)
        controls.addView(excerpt)
        val nav = LinearLayout(this)
        controls.addView(nav)
        val previous = button("上一处", nav) {}
        val next = button("下一处", nav) {}
        val locate = button("看原文", nav) {}
        val text = body.text.toString()
        val background = BackgroundColorSpan(0xFFFFDE73.toInt())
        val foreground = ForegroundColorSpan(Color.BLACK)
        val document by lazy {
            body.setText(text, TextView.BufferType.SPANNABLE)
            body.text as Spannable
        }
        var selection = ReadingFindSelection(emptyList())
        fun show() {
            controls.visibility = View.VISIBLE
            val hit = selection.hit
            document.removeSpan(background)
            document.removeSpan(foreground)
            nav.visibility = if (hit == null) View.GONE else View.VISIBLE
            excerpt.visibility = nav.visibility
            if (hit == null) {
                status.text = "当前材料中未找到原句"
                excerpt.text = ""
                return
            }
            status.text = "第 ${selection.index + 1} 处，共 ${selection.count} 处"
            previous.isEnabled = selection.hasPrevious
            next.isEnabled = selection.hasNext
            document.setSpan(background, hit.first, hit.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            document.setSpan(foreground, hit.first, hit.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val range = ReadingFind.excerpt(text, hit)
            excerpt.setText(SpannableString(text.substring(range)).apply {
                val start = hit.first - range.first
                val end = hit.last - range.first + 1
                setSpan(BackgroundColorSpan(background.backgroundColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(Color.BLACK), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            })
        }
        previous.setOnClickListener { if (current() && selection.previous()) show() }
        next.setOnClickListener { if (current() && selection.next()) show() }
        locate.setOnClickListener {
            val shown = selection
            val hit = shown.hit ?: return@setOnClickListener
            if (!current()) return@setOnClickListener
            panel.doOnLayout {
                if (!current() || selection !== shown || shown.hit != hit) return@doOnLayout
                val layout = body.layout ?: return@doOnLayout
                val line = layout.getLineForOffset(hit.first)
                val pad = body.totalPaddingTop
                body.requestRectangleOnScreen(Rect(0, pad + layout.getLineTop(line),
                    body.width, pad + layout.getLineBottom(line)), true)
            }
        }
        return { matches ->
            selection = ReadingFindSelection(matches)
            show()
        }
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
    private fun button(value: String, parent: LinearLayout = panel, action: () -> Unit) = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
        text = value
        filterTouchesWhenObscured = true
        setOnClickListener { action() }
        parent.addView(this)
    }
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

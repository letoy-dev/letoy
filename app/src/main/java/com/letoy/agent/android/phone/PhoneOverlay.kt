package com.letoy.agent.android.phone

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.toColorInt
import com.letoy.agent.android.R

/**
 * 操作手机时的状态条：顶部一条「Claude · 正在操作 ‖暂停 ■停止」，
 * 第二行是现在在做什么；要确认/接管时展开成卡片。四周一圈呼吸的光边提醒正在被操作。
 * 都是无障碍悬浮层（TYPE_ACCESSIBILITY_OVERLAY），不需要「在其他应用上层显示」权限；状态条外的触摸照常穿透。
 */
internal class PhoneOverlay(private val service: AccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private var view: LinearLayout? = null

    /** 第二行：现在在做什么。后面跟着没动静的秒数，让人看出不是卡死了。 */
    private var detailView: TextView? = null
    private var detailText = ""
    private var detailAt = 0L
    private val ticker = object : Runnable {
        override fun run() { renderDetail(); detailView?.postDelayed(this, 1000) }
    }
    fun detail(text: String) {
        var line = text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: return
        if (line.length > DETAIL_CHARS) line = "…" + line.takeLast(DETAIL_CHARS)
        if (line != detailText) { detailText = line; detailAt = android.os.SystemClock.uptimeMillis() }
        renderDetail()
    }
    private fun renderDetail() {
        val v = detailView ?: return
        if (detailText.isEmpty()) { v.visibility = View.GONE; return }
        val idle = (android.os.SystemClock.uptimeMillis() - detailAt) / 1000
        v.text = if (idle >= 3) "$detailText · ${idle}s" else detailText
        v.visibility = View.VISIBLE
    }
    private fun dp(n: Int) = (n * service.resources.displayMetrics.density).toInt()
    /** 跟 App 内选的语言走（服务的 Context 只认系统语言） */
    private fun str(id: Int) = com.letoy.agent.android.core.prefs.AppLocale.wrap(service).getString(id)
    private fun shape(color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        border?.let { setStroke(dp(1), it) }
    }

    /** [question] + [decision] 有值时展开成确认/接管卡片；否则是运行中的状态条（[pause] 有值多一个暂停/继续钮）。 */
    fun show(label: String, stop: () -> Unit, question: String? = null, decision: ((Boolean) -> Unit)? = null, handoff: Boolean = false,
             pause: (() -> Unit)? = null, paused: Boolean = false): Boolean {
        removeCard()
        val dark = service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val surface = (if (dark) "#22252A" else "#FCFCFD").toColorInt()
        val ink = (if (dark) "#F2F2F4" else "#1E2126").toColorInt()
        val muted = (if (dark) "#A8ADB6" else "#5F6673").toColorInt()
        val border = (if (dark) "#3A3E46" else "#E3E5E9").toColorInt()
        val accent = (if (dark) "#F5C518" else "#7A5F00").toColorInt()
        val danger = (if (dark) "#FFB3AC" else "#B43C3C").toColorInt()
        fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(service).apply {
            text = value; textSize = size; setTextColor(color); gravity = Gravity.CENTER_VERTICAL
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        fun button(title: String, color: Int, filled: Boolean = false, onClick: () -> Unit) = text(title, 14f, if (filled) surface else color, true).apply {
            gravity = Gravity.CENTER; minHeight = dp(48); minWidth = dp(64)
            setPadding(dp(14), 0, dp(14), 0)
            background = RippleDrawable(ColorStateList.valueOf(0x22667788), shape(if (filled) color else Color.TRANSPARENT, 24), null)
            isClickable = true; isFocusable = true; setOnClickListener { onClick() }
        }
        val expanded = question != null && decision != null
        val content = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(if (expanded) 10 else 4))
            background = shape(surface, 28, border)
            elevation = dp(12).toFloat()
            clipToOutline = true
        }
        val header = LinearLayout(service).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(View(service).apply { background = shape(if (paused) PAUSED_GLOW else ACTIVE_GLOW, 4) },
            LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginStart = dp(12); marginEnd = dp(10) })
        header.addView(text(label, 13f, ink, true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        if (!expanded && pause != null) header.addView(button(str(if (paused) R.string.phone_overlay_resume else R.string.phone_overlay_pause), accent, onClick = pause))
        header.addView(button(str(R.string.phone_overlay_stop), danger, onClick = stop))
        content.addView(header)
        if (!expanded) {
            val line = text("", 12f, muted).apply {
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(12), 0, dp(12), dp(8)); setLineSpacing(dp(2).toFloat(), 1f)
                visibility = View.GONE
            }
            content.addView(line, LinearLayout.LayoutParams(-1, -2))
            detailView = line; renderDetail(); line.postDelayed(ticker, 1000)
        } else {
            content.addView(text(str(if (handoff) R.string.phone_overlay_handoff_title else R.string.phone_overlay_confirm_title), 19f, ink, true).apply {
                setPadding(dp(16), dp(8), dp(16), dp(4))
            })
            val body = text(question.orEmpty().take(1400), 14f, muted).apply {
                setPadding(dp(16), dp(8), dp(16), dp(12)); setLineSpacing(dp(3).toFloat(), 1f)
            }
            // 说明很长、系统字体又大时，正文限高可滚
            content.addView(object : ScrollView(service) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec((service.resources.displayMetrics.heightPixels * .3f).toInt(), View.MeasureSpec.AT_MOST))
                }
            }.apply { isFillViewport = false; addView(body) }, LinearLayout.LayoutParams(-1, -2))
            val actions = LinearLayout(service).apply { gravity = Gravity.END; setPadding(dp(8), dp(4), dp(4), 0) }
            actions.addView(button(str(R.string.phone_overlay_cancel), muted) { decision!!.invoke(false) },
                LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(8) })
            actions.addView(button(str(if (handoff) R.string.phone_overlay_handoff_done else R.string.phone_overlay_confirm), accent, true) { decision!!.invoke(true) })
            content.addView(actions)
        }
        val metrics = service.resources.displayMetrics
        // 运行中的状态条宽度固定：第二行文字一直在变，跟着内容伸缩会来回跳
        val width = if (expanded) minOf(metrics.widthPixels - dp(32), dp(360)) else minOf(metrics.widthPixels - dp(24), dp(380))
        val params = WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(10) // 系统会把它放到状态栏/挖孔下面，再留一点空
        }
        val added = runCatching { wm.addView(content, params); view = content }.isSuccess
        if (added) showGlow(if (paused) PAUSED_GLOW else ACTIVE_GLOW)
        return added
    }

    /**
     * 注入手势期间状态条不接收触摸，点击落到下面的 App 上（状态条正好压在列表第一行时，之前点了没反应）。
     * 改完窗口标志要等输入系统拿到新的窗口信息（下一两帧）再下手。
     */
    suspend fun passThrough(block: suspend () -> Unit) {
        val card = view ?: return block()
        val params = card.layoutParams as? WindowManager.LayoutParams ?: return block()
        val flags = params.flags
        params.flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm.updateViewLayout(card, params) }
        try { kotlinx.coroutines.delay(TOUCH_SETTLE_MS); block() }
        finally {
            // 期间状态条可能已被换掉（确认卡片、暂停），只恢复还是同一个窗口的
            if (view === card) { params.flags = flags; runCatching { wm.updateViewLayout(card, params) } }
        }
    }
    /** 截图前藏起来（截图里不该有状态条和光边） */
    fun hidden(hidden: Boolean) {
        val v = if (hidden) View.INVISIBLE else View.VISIBLE
        view?.visibility = v; glow?.visibility = v
    }
    fun hide() {
        removeCard(); detailText = ""
        removeGlow()
    }

    private fun removeGlow() { glow?.let { it.animate().cancel(); runCatching { wm.removeViewImmediate(it) } }; glow = null }
    private fun removeCard() {
        detailView?.removeCallbacks(ticker); detailView = null
        view?.let { runCatching { wm.removeViewImmediate(it) } }; view = null
    }

    /** 操作期间沿屏幕四周一圈细细的发光边。不接收触摸，截图时随状态条一起隐藏。 */
    private var glow: GlowBorder? = null
    private fun showGlow(color: Int) {
        glow?.let { it.color = color; return }
        val border = GlowBorder(service, color)
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS; fitInsetsTypes = 0 }
            else if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        runCatching { wm.addView(border, params); glow = border }
    }

    private class GlowBorder(context: Context, color: Int) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rect = RectF()
        private var radius = 0f
        var color = color
            set(value) { field = value; invalidate() }
        private val breathe = ValueAnimator.ofFloat(.55f, 1f).apply {
            duration = 1400; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { alpha = it.animatedValue as Float }
        }
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            // 圆角跟着屏幕走；拿不到时用一个常见值
            radius = if (Build.VERSION.SDK_INT >= 31)
                rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: (28 * density)
            else 28 * density
            breathe.start()
        }
        override fun onDetachedFromWindow() { breathe.cancel(); super.onDetachedFromWindow() }
        override fun onDraw(canvas: Canvas) {
            // 由外向内几层渐淡的描边：最外一条实线，里面低透明度叠出柔和的光晕，不用模糊滤镜（全屏软件层太贵）
            val layers = intArrayOf(255, 110, 60, 30, 14)
            val step = 1.6f * density
            layers.forEachIndexed { i, a ->
                val inset = step * i + step / 2
                paint.strokeWidth = if (i == 0) 2f * density else step
                paint.color = color; paint.alpha = a
                rect.set(inset, inset, width - inset, height - inset)
                val r = (radius - inset).coerceAtLeast(0f)
                canvas.drawRoundRect(rect, r, r, paint)
            }
        }
    }

    companion object {
        private const val ACTIVE_GLOW = 0xFF3DDC84.toInt()
        private const val PAUSED_GLOW = 0xFFFFB300.toInt()
        private const val DETAIL_CHARS = 60
        private const val TOUCH_SETTLE_MS = 100L
    }
}

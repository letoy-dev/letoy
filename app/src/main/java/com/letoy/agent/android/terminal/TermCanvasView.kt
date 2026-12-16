package com.letoy.agent.android.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.Magnifier
import android.widget.OverScroller
import androidx.core.content.res.ResourcesCompat
import com.letoy.agent.android.R
import com.letoy.agent.android.terminal.engine.TermRow
import com.letoy.agent.android.terminal.engine.TermText
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Termux 同款单 Canvas 单元格终端视图：
 *
 * - 逐单元格/字形按精确像素网格 `(row * rowH, col * cellW)` 绘制，宽字符（中文/emoji）
 *   严格对齐 2 格槽位，选区高亮、块光标、水滴手柄、触摸命中 100% 同源零错位；
 * - 原生 `OverScroller` + `GestureDetector` + `ScaleGestureDetector` 接管惯性滚动、
 *   双指缩放、长按跨软换行选词；
 * - 左右非对称 Material/Termux 水滴手柄锚定在文字底边下方，不遮挡文字、不重叠；
 *   拖拽全程在静止视口坐标系下追踪（含 `touchOffset`、越过自动交换角色、边缘渐进自动滚动、
 *   Android 原生 `Magnifier` 放大镜），零重组零抖动；
 * - 长按进入选区不强收软键盘，不触发视口高度跳动或 SIGWINCH。
 */
class TermCanvasView(context: Context) : View(context) {

    /** 上报给 Compose 悬浮操作条的只读选区状态。 */
    data class SelectionUiState(
        val active: Boolean = false,
        val hasText: Boolean = false,
        val dragging: Boolean = false,
        val topY: Float = 0f,
        val bottomY: Float = 0f,
        val handleBottomY: Float = 0f,
        val centerX: Float = 0f,
        val viewportW: Int = 0,
        val viewportH: Int = 0,
        val singleUrl: String? = null,
    )

    internal data class SelAnchor(
        val startId: Long,
        val startCol: Int,
        val endId: Long,
        val endCol: Int,
    )

    // ---- 外部回调 ----
    var onViewportSize: ((Int, Int) -> Unit)? = null
    var onTapNormal: (() -> Unit)? = null
    var onZoom: ((Float) -> Unit)? = null
    var onSelectionChanged: ((SelectionUiState) -> Unit)? = null
    var onScrollStateChanged: ((canScrollForward: Boolean, following: Boolean) -> Unit)? = null

    // ---- 数据与索引 ----
    internal var rows: List<TermRow> = emptyList()
    internal val rowIndexById = HashMap<Long, Int>(256)
    /** 有效内容行数（最后一个非空行或光标行下标 + 1）：忽略 AnsiTerm 底部补齐屏高的纯空白行，
     *  避免键盘弹收逐帧 resize 增删尾部空行时 maxScrollY 阶梯跳变引起画面锯齿抖动。 */
    internal var effectiveRowCount = 0
    internal var connected = false

    // 行内 URL 列区间缓存（按 row.id + spans 引用校验，内容未变零正则开销，内容一变立即刷新）
    internal val urlColsCache = HashMap<Long, Pair<List<com.letoy.agent.android.terminal.engine.TermSpan>, List<IntRange>>>(64)

    // ---- 字体与像素网格（与 TerminalActivity.ptySize 同源） ----
    internal val dm = resources.displayMetrics
    internal val density = dm.density
    internal val monoTypeface: Typeface = ResourcesCompat.getFont(context, R.font.jetbrains_mono) ?: Typeface.MONOSPACE
    internal var fontSp = 13f
    internal var cellW = 20f
    internal var rowH = 44f
    internal var baselineOffset = 32f
    internal var underlineOffset = 3f
    internal val padH = 10f * density
    internal val padV = TERM_PAD_V * density

    // 水滴手柄几何参数（标准 Material/Termux 形态）
    internal val handleRadius = 11f * density
    internal val handleDiameter = handleRadius * 2f
    internal val handleHitRadius = 34f * density
    internal val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // ---- 绘制画笔（预分配，onDraw 零 GC） ----
    internal val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoTypeface
        color = COLOR_FG
    }
    internal val bgPaint = Paint().apply { style = Paint.Style.FILL }
    internal val selPaint = Paint().apply {
        style = Paint.Style.FILL
        color = COLOR_SEL_BG
    }
    internal val cursorPaint = Paint().apply {
        style = Paint.Style.FILL
        color = COLOR_CURSOR_BG
    }
    internal val underlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, 1.15f * density)
    }
    internal val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_HANDLE
    }
    internal val handleStemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1.5f, 1.8f * density)
        color = COLOR_HANDLE
    }
    internal val handleShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x55000000
    }
    internal val handlePath = Path()
    internal val tmpRect = RectF()
    internal val leftRadii = floatArrayOf(
        handleRadius, handleRadius, // 左上圆
        0f, 0f,                     // 右上尖角
        handleRadius, handleRadius, // 右下圆
        handleRadius, handleRadius, // 左下圆
    )
    internal val rightRadii = floatArrayOf(
        0f, 0f,                     // 左上尖角
        handleRadius, handleRadius, // 右上圆
        handleRadius, handleRadius, // 右下圆
        handleRadius, handleRadius, // 左下圆
    )

    // ---- 滚动与跟底状态 ----
    internal val scroller = OverScroller(context)
    internal var contentScrollY = 0f
    internal var follow = true
    internal var lastReportedCanScrollForward = false
    internal var lastReportedFollow = true

    // ---- 选区与交互状态 ----
    internal var selection: SelAnchor? = null
    internal var activeHandle = 0 // 0=无，1=起点左手柄，2=终点右手柄
    internal var dragOffsetX = 0f
    internal var dragOffsetY = 0f
    internal var lastTouchX = 0f
    internal var lastTouchY = 0f
    internal var wasScaling = false

    // 长按不松手直接划选支持
    internal var longPressDragging = false
    internal var longPressOriginX = 0f
    internal var longPressOriginY = 0f
    internal var longPressMoved = false
    internal var longPressAnchorStartId = -1L
    internal var longPressAnchorStartCol = 0
    internal var longPressAnchorEndId = -1L
    internal var longPressAnchorEndCol = 0

    // 原生放大镜（API 28+）
    internal var magnifier: Magnifier? = null
    internal var autoScrollScheduled = false

    internal val autoScrollRunnable = object : Runnable {
        override fun run() {
            autoScrollScheduled = false
            if (activeHandle == 0 && !longPressMoved) return
            val targetY = if (activeHandle != 0) lastTouchY - dragOffsetY else lastTouchY
            val edgeZone = rowH * 1.6f
            val h = height.toFloat()
            if (h <= 0f) return
            val speed = when {
                targetY < edgeZone -> {
                    val ratio = ((edgeZone - targetY) / edgeZone).coerceIn(0.15f, 1.5f)
                    -rowH * 0.45f * ratio
                }
                targetY > h - edgeZone -> {
                    val ratio = ((targetY - (h - edgeZone)) / edgeZone).coerceIn(0.15f, 1.5f)
                    rowH * 0.45f * ratio
                }
                else -> 0f
            }
            if (speed != 0f) {
                val prev = contentScrollY
                setScrollYClamped(contentScrollY + speed)
                if (contentScrollY != prev) {
                    if (activeHandle != 0) {
                        updateHandleFromTouch(lastTouchX, lastTouchY)
                    } else if (longPressMoved) {
                        updateLongPressDrag(lastTouchX, lastTouchY)
                    }
                    invalidate()
                }
                scheduleAutoScroll()
            }
        }
    }

    internal val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isFinite() && factor != 1f) {
                    onZoom?.invoke(factor)
                }
                return true
            }
        })

    internal val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                if (!scroller.isFinished) scroller.forceFinished(true)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (selection != null) {
                    clearSelection()
                    return true
                }
                if (connected) onTapNormal?.invoke()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (scaleDetector.isInProgress || wasScaling || rows.isEmpty()) return
                val (rowIdx, col) = pointToRowCol(e.x, e.y, roundCol = false) ?: return
                val word = TermText.wordAtWrapped(rows, rowIdx, col) ?: return
                follow = false
                selection = SelAnchor(word.startId, word.startCol, word.endId, word.endCol)
                longPressDragging = true
                longPressMoved = false
                longPressOriginX = e.x
                longPressOriginY = e.y
                longPressAnchorStartId = word.startId
                longPressAnchorStartCol = word.startCol
                longPressAnchorEndId = word.endId
                longPressAnchorEndCol = word.endCol
                lastTouchX = e.x
                lastTouchY = e.y
                parent?.requestDisallowInterceptTouchEvent(true)
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                ensureHandleVisible(rowIdx)
                notifySelectionChanged()
                notifyScrollStateIfChanged()
                invalidate()
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                if (scaleDetector.isInProgress || activeHandle != 0 || longPressDragging) return false
                val maxY = maxScrollY()
                if (maxY <= 0f) return false
                val next = (contentScrollY + distanceY).coerceIn(0f, maxY)
                if (next != contentScrollY) {
                    contentScrollY = next
                    if (distanceY < 0f) follow = false
                    else if (selection == null && maxY - contentScrollY <= 1f) follow = true
                    notifyScrollStateIfChanged()
                    if (selection != null) notifySelectionChanged()
                    invalidate()
                }
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float,
            ): Boolean {
                if (scaleDetector.isInProgress || activeHandle != 0 || longPressDragging) return false
                val maxY = maxScrollY().roundToInt()
                if (maxY <= 0) return false
                if (velocityY > 0f) follow = false
                scroller.fling(
                    0,
                    contentScrollY.roundToInt(),
                    0,
                    (-velocityY).roundToInt(),
                    0,
                    0,
                    0,
                    maxY,
                )
                postInvalidateOnAnimation()
                return true
            }
        }).apply {
        setIsLongpressEnabled(true)
    }

    init {
        isClickable = true
        isFocusable = false
        updateFontMetrics()
    }

    // ---- 公共 API ----

    fun setConnected(on: Boolean) {
        connected = on
    }

    fun setFontSp(sp: Float) {
        if (abs(fontSp - sp) < 0.01f) return
        val anchorRow = if (!follow) firstVisibleRowIndex() else -1
        fontSp = sp
        updateFontMetrics()
        if (follow && selection == null) {
            contentScrollY = maxScrollY()
        } else if (anchorRow >= 0) {
            setScrollYClamped(padV + anchorRow * rowH)
        } else {
            setScrollYClamped(contentScrollY)
        }
        if (selection != null) notifySelectionChanged()
        notifyScrollStateIfChanged()
        invalidate()
    }

    fun setRows(newRows: List<TermRow>) {
        if (rows === newRows) return
        // 记录当前视口首行锚点：不在跟底时即使 scrollback 裁剪也不跳动
        val anchorIdx = if (!follow || selection != null) firstVisibleRowIndex() else -1
        val anchorId = rows.getOrNull(anchorIdx)?.id ?: -1L
        val anchorRowScreenY = if (anchorIdx >= 0) rowTopY(anchorIdx) else 0f

        rows = newRows
        // 仅在行序列身份变化（数量或首尾 id 改变）时重建 rowIndexById；同屏原地刷新跳过 O(N) 哈希重建
        val needRebuildIndex = rowIndexById.size != newRows.size ||
            (newRows.isNotEmpty() && (rowIndexById[newRows.first().id] != 0 ||
                rowIndexById[newRows.last().id] != newRows.lastIndex))
        if (needRebuildIndex) {
            rowIndexById.clear()
            for (i in newRows.indices) {
                rowIndexById[newRows[i].id] = i
            }
        }
        // 从后往前扫第一个非空/含光标行即可得 effectiveRowCount，避免每帧对 ~2040 行全量计算 displayWidth
        var lastUsed = -1
        for (i in newRows.lastIndex downTo 0) {
            val r = newRows[i]
            if (r.cursorCol >= 0 || r.spans.isNotEmpty()) {
                lastUsed = i
                break
            }
        }
        effectiveRowCount = lastUsed + 1
        if (urlColsCache.size > 512) urlColsCache.clear()

        // 锚点行被 reset 或回滚区裁剪掉时安全退选区
        selection?.let { s ->
            if (!rowIndexById.containsKey(s.startId) || !rowIndexById.containsKey(s.endId)) {
                selection = null
                activeHandle = 0
                longPressDragging = false
                dismissMagnifier()
            }
        }

        if (follow && selection == null) {
            contentScrollY = maxScrollY()
        } else if (anchorId > 0L) {
            val newAnchorIdx = rowIndexById[anchorId]
            if (newAnchorIdx != null) {
                val targetScroll = padV + newAnchorIdx * rowH - anchorRowScreenY
                setScrollYClamped(targetScroll)
            } else {
                setScrollYClamped(contentScrollY)
            }
        } else {
            setScrollYClamped(contentScrollY)
        }

        notifyScrollStateIfChanged()
        notifySelectionChanged()
        invalidate()
    }

    /** 顶栏「选择」兜底入口：选中当前视口最下方可见的非空行。 */
    fun enterSelectionMode() {
        if (rows.isEmpty()) return
        var idx = lastVisibleRowIndex().coerceIn(0, rows.lastIndex)
        while (idx > 0 && (rows[idx].id == 0L || TermText.displayWidth(rows[idx]) == 0)) idx--
        val row = rows[idx]
        val w = TermText.displayWidth(row)
        if (row.id == 0L || w <= 0) return
        follow = false
        selection = SelAnchor(row.id, 0, row.id, w)
        ensureHandleVisible(idx)
        notifyScrollStateIfChanged()
        notifySelectionChanged()
        invalidate()
    }

    fun selectAll() {
        val first = rows.firstOrNull { it.id != 0L } ?: return
        val last = rows.lastOrNull { it.id != 0L && TermText.displayWidth(it) > 0 } ?: return
        follow = false
        selection = SelAnchor(first.id, 0, last.id, TermText.displayWidth(last))
        notifyScrollStateIfChanged()
        notifySelectionChanged()
        invalidate()
    }

    fun clearSelection() {
        if (selection == null && activeHandle == 0) return
        selection = null
        activeHandle = 0
        longPressDragging = false
        longPressMoved = false
        dismissMagnifier()
        setScrollYClamped(contentScrollY)
        if (maxScrollY() - contentScrollY <= 1f) follow = true
        notifyScrollStateIfChanged()
        notifySelectionChanged()
        invalidate()
    }

    fun selectedText(): String {
        val s = selection ?: return ""
        return TermText.selectedText(rows, s.startId, s.startCol, s.endId, s.endCol)
    }

    fun scrollToBottom() {
        scroller.forceFinished(true)
        follow = true
        contentScrollY = maxScrollY()
        notifyScrollStateIfChanged()
        invalidate()
    }

    // ---- 布局与生命周期 ----

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            onViewportSize?.invoke(w, h)
        }
        if (follow && selection == null) {
            contentScrollY = maxScrollY()
        } else {
            setScrollYClamped(contentScrollY)
        }
        notifyScrollStateIfChanged()
        if (selection != null) notifySelectionChanged()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(autoScrollRunnable)
        autoScrollScheduled = false
        dismissMagnifier()
        super.onDetachedFromWindow()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            contentScrollY = scroller.currY.toFloat().coerceIn(0f, maxScrollY())
            if (selection == null && maxScrollY() - contentScrollY <= 1f) {
                follow = true
            }
            notifyScrollStateIfChanged()
            if (selection != null) notifySelectionChanged()
            postInvalidateOnAnimation()
        }
    }

    // ---- 触摸状态机 ----

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) {
            wasScaling = true
            if (activeHandle != 0 || longPressDragging) {
                activeHandle = 0
                longPressDragging = false
                longPressMoved = false
                dismissMagnifier()
                notifySelectionChanged()
            }
            return true
        }
        if (wasScaling) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                wasScaling = false
            }
            return true
        }

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitTestHandle(event.x, event.y)
                if (hit != 0) {
                    activeHandle = hit
                    lastTouchX = event.x
                    lastTouchY = event.y
                    val anchor = handleAnchorCenter(hit)
                    if (anchor != null) {
                        dragOffsetX = event.x - anchor.first
                        dragOffsetY = event.y - anchor.second
                        showMagnifier(anchor.first, anchor.second)
                    } else {
                        dragOffsetX = 0f
                        dragOffsetY = handleRadius + rowH * 0.5f
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    notifySelectionChanged()
                    scheduleAutoScroll()
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeHandle != 0) {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    updateHandleFromTouch(event.x, event.y)
                    scheduleAutoScroll()
                    invalidate()
                    return true
                }
                if (longPressDragging) {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    if (!longPressMoved &&
                        hypot((event.x - longPressOriginX).toDouble(), (event.y - longPressOriginY).toDouble()) > touchSlop
                    ) {
                        longPressMoved = true
                        notifySelectionChanged()
                    }
                    if (longPressMoved) {
                        updateLongPressDrag(event.x, event.y)
                        scheduleAutoScroll()
                        invalidate()
                    }
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle != 0) {
                    activeHandle = 0
                    dismissMagnifier()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    notifySelectionChanged()
                    invalidate()
                    return true
                }
                if (longPressDragging) {
                    longPressDragging = false
                    longPressMoved = false
                    dismissMagnifier()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    notifySelectionChanged()
                    invalidate()
                    return true
                }
            }
        }

        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    // ---- 绘制（120Hz 单元格直画） ----

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val save = canvas.save()
        // 严格裁剪到本 View 边界内再画底色：Compose AndroidView 共享父级 Canvas，
        // 禁止用 canvas.drawColor（会涂黑整屏盖掉顶部标题/会话栏）。
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        bgPaint.color = COLOR_BG
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (rows.isEmpty()) {
            canvas.restoreToCount(save)
            return
        }

        val firstVis = firstVisibleRowIndex()
        val lastVis = lastVisibleRowIndex()
        val orderedSel = normalizedSelectionIndices()

        for (idx in firstVis..lastVis) {
            val row = rows[idx]
            val top = rowTopY(idx)
            val bottom = top + rowH
            if (bottom < 0f || top > height) continue

            // 1. Span 背景色（含反显）
            for (s in row.spans) {
                val bgColor = if (s.inverse) (s.fg ?: COLOR_FG) else s.bg
                if (bgColor != null) {
                    bgPaint.color = bgColor
                    canvas.drawRect(colToX(s.col), top, colToX(s.endCol), bottom, bgPaint)
                }
            }

            // 2. 选区高亮矩形（直接画在单元格网格上）
            if (orderedSel != null && idx in orderedSel.startIdx..orderedSel.endIdx) {
                val c1 = if (idx == orderedSel.startIdx) orderedSel.startCol else 0
                val c2 = if (idx == orderedSel.endIdx) orderedSel.endCol
                else max(TermText.displayWidth(row), 1)
                if (c2 > c1) {
                    canvas.drawRect(colToX(c1), top, colToX(c2), bottom, selPaint)
                }
            }

            // 3. 文字与 URL 下划线
            val urlRanges = urlColsFor(row)
            val baseY = top + baselineOffset
            for (s in row.spans) {
                if (s.text.isEmpty()) continue
                val fgColor = if (s.inverse) (s.bg ?: COLOR_BG) else (s.fg ?: COLOR_FG)
                drawSpanText(canvas, s.text, s.col, fgColor, s.underline, baseY, urlRanges)
            }

            // 4. 块光标（按显示列精确反色，宽字符占 2 格）
            if (row.cursorCol >= 0) {
                drawCursor(canvas, row, top, bottom, baseY)
            }
        }

        // 5. 左右非对称水滴手柄（位于文字底边下方，不挡字、不重叠；拖手柄中即使暂时落到空行也保留手柄不消失）
        if (orderedSel != null && (!orderedSel.isEmpty || activeHandle != 0)) {
            drawHandle(canvas, orderedSel.startIdx, orderedSel.startCol, isStart = true)
            drawHandle(canvas, orderedSel.endIdx, orderedSel.endCol, isStart = false)
        }
        canvas.restoreToCount(save)
    }

    private fun drawSpanText(
        canvas: Canvas,
        text: String,
        startCol: Int,
        defaultFg: Int,
        spanUnderline: Boolean,
        baseY: Float,
        urlRanges: List<IntRange>,
    ) {
        val len = text.length
        var i = 0
        var col = startCol
        while (i < len) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val w = TermText.charWidth(cp)

            // 收集紧跟其后的组合附加符
            var next = i + charCount
            while (next < len) {
                val ncp = text.codePointAt(next)
                if (TermText.charWidth(ncp) != 0) break
                next += Character.charCount(ncp)
            }

            val isUrl = isColInRanges(col, urlRanges)
            val fg = if (isUrl) COLOR_LINK else defaultFg
            val ul = spanUnderline || isUrl

            // 快速路径：连续 ASCII 单宽且样式一致，一次 drawText 画完
            if (w == 1 && next == i + 1 && cp in 0x20..0x7E) {
                val runStart = i
                val runCol = col
                i = next
                col += 1
                while (i < len) {
                    val cp2 = text.codePointAt(i)
                    if (cp2 !in 0x20..0x7E) break
                    // 下一个字符如果是组合符就不能并入 ASCII fast path
                    if (i + 1 < len && TermText.charWidth(text.codePointAt(i + 1)) == 0) break
                    if (isColInRanges(col, urlRanges) != isUrl) break
                    i++
                    col++
                }
                val x = colToX(runCol)
                textPaint.color = fg
                textPaint.textScaleX = 1f
                canvas.drawText(text, runStart, i, x, baseY, textPaint)
                if (ul) {
                    underlinePaint.color = fg
                    val uy = baseY + underlineOffset
                    canvas.drawLine(x, uy, colToX(col), uy, underlinePaint)
                }
                continue
            }

            // 宽字符 / 非 ASCII / 带组合符：严格放入 [col, col + slotCols) 像素槽
            val slotCols = max(w, 1)
            val slotW = slotCols * cellW
            val x = colToX(col)
            textPaint.color = fg
            textPaint.textScaleX = 1f
            val measured = textPaint.measureText(text, i, next)
            if (measured > slotW && measured > 0f) {
                textPaint.textScaleX = slotW / measured
                canvas.drawText(text, i, next, x, baseY, textPaint)
                textPaint.textScaleX = 1f
            } else {
                val dx = (slotW - measured) * 0.5f
                canvas.drawText(text, i, next, x + dx, baseY, textPaint)
            }
            if (ul) {
                underlinePaint.color = fg
                val uy = baseY + underlineOffset
                canvas.drawLine(x, uy, x + slotW, uy, underlinePaint)
            }
            col += max(w, 0)
            i = next
        }
    }

    private fun drawCursor(canvas: Canvas, row: TermRow, top: Float, bottom: Float, baseY: Float) {
        val cCol = row.cursorCol
        var glyphText: String? = null
        var glyphCols = 1
        for (s in row.spans) {
            if (cCol in s.col until s.endCol) {
                var i = 0
                var col = s.col
                val t = s.text
                while (i < t.length) {
                    val cp = t.codePointAt(i)
                    val w = TermText.charWidth(cp)
                    var next = i + Character.charCount(cp)
                    while (next < t.length && TermText.charWidth(t.codePointAt(next)) == 0) {
                        next += Character.charCount(t.codePointAt(next))
                    }
                    val slotW = max(w, 1)
                    if (cCol in col until (col + slotW)) {
                        glyphText = t.substring(i, next)
                        glyphCols = slotW
                        break
                    }
                    col += max(w, 0)
                    i = next
                }
                break
            }
        }
        val x = colToX(cCol)
        val slotW = glyphCols * cellW
        canvas.drawRect(x, top, x + slotW, bottom, cursorPaint)
        if (glyphText != null) {
            textPaint.color = COLOR_CURSOR_FG
            textPaint.textScaleX = 1f
            val measured = textPaint.measureText(glyphText)
            if (measured > slotW && measured > 0f) {
                textPaint.textScaleX = slotW / measured
                canvas.drawText(glyphText, x, baseY, textPaint)
                textPaint.textScaleX = 1f
            } else {
                canvas.drawText(glyphText, x + (slotW - measured) * 0.5f, baseY, textPaint)
            }
        }
    }

    companion object {
        internal const val COLOR_BG = 0xFF000000.toInt()
        internal const val COLOR_FG = 0xFFF0F0F0.toInt()
        internal const val COLOR_LINK = 0xFF79B8FF.toInt()
        internal const val COLOR_SEL_BG = 0x664A90D9
        internal const val COLOR_HANDLE = 0xFF6FA8FF.toInt()
        internal const val COLOR_CURSOR_BG = 0xFFF0F0F0.toInt()
        internal const val COLOR_CURSOR_FG = 0xFF000000.toInt()
        internal val UrlRegex = Regex("https?://\\S+")
    }
}

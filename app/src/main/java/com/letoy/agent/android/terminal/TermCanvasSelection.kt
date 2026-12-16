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

internal fun TermCanvasView.handleDropLeft(tipX: Float, isStart: Boolean): Float {
    val raw = if (isStart) tipX - handleDiameter else tipX
    val margin = 2f * density
    val maxLeft = max(margin, width - handleDiameter - margin)
    return raw.coerceIn(margin, maxLeft)
}

internal fun TermCanvasView.drawHandle(canvas: Canvas, rowIdx: Int, col: Int, isStart: Boolean) {
    val tipX = colToX(col).coerceIn(0f, width.toFloat())
    val topY = rowTopY(rowIdx)
    val tipY = topY + rowH
    if (tipY + handleDiameter < 0f || topY > height) return

    // 细竖线贯穿选中行边缘，直观标示起止列
    canvas.drawLine(tipX, topY, tipX, tipY, handleStemPaint)

    // 标准 Material/Termux 非对称水滴：左手柄偏左下、右手柄偏右下；靠屏边时收进视口内不裁切
    val left = handleDropLeft(tipX, isStart)
    val right = left + handleDiameter
    val radii = if (isStart) leftRadii else rightRadii
    // 底行选区时把水滴顶部钳制在视口内，防止被 Canvas 裁剪导致手指误点下方功能键
    val dropTop = handleDropTop(tipY)

    // 轻投影
    handlePath.reset()
    tmpRect.set(left, dropTop + 1.5f * density, right, dropTop + handleDiameter + 1.5f * density)
    handlePath.addRoundRect(tmpRect, radii, Path.Direction.CW)
    canvas.drawPath(handlePath, handleShadowPaint)

    // 主体水滴
    handlePath.reset()
    tmpRect.set(left, dropTop, right, dropTop + handleDiameter)
    handlePath.addRoundRect(tmpRect, radii, Path.Direction.CW)
    canvas.drawPath(handlePath, handlePaint)
}

// ---- 选区与手柄几何 ----

internal data class OrderedSel(
    val startIdx: Int,
    val startCol: Int,
    val endIdx: Int,
    val endCol: Int,
) {
    val isEmpty: Boolean get() = startIdx == endIdx && startCol == endCol
}

internal fun TermCanvasView.normalizedSelectionIndices(): OrderedSel? {
    val s = selection ?: return null
    var si = rowIndexById[s.startId] ?: return null
    var ei = rowIndexById[s.endId] ?: return null
    var sc = s.startCol
    var ec = s.endCol
    if (si > ei || (si == ei && sc > ec)) {
        val tr = si; si = ei; ei = tr
        val tc = sc; sc = ec; ec = tc
    }
    return OrderedSel(si, sc, ei, ec)
}

internal fun TermCanvasView.handleDropCenter(which: Int): Pair<Float, Float>? {
    val o = normalizedSelectionIndices() ?: return null
    if (o.isEmpty && activeHandle == 0) return null
    val isStart = which == 1
    val rowIdx = if (isStart) o.startIdx else o.endIdx
    val col = if (isStart) o.startCol else o.endCol
    val tipX = colToX(col).coerceIn(0f, width.toFloat())
    val tipY = rowTopY(rowIdx) + rowH
    if (tipY + handleDiameter < -handleHitRadius || tipY > height + handleHitRadius) return null
    val left = handleDropLeft(tipX, isStart)
    val dropTop = handleDropTop(tipY)
    val cx = left + handleRadius
    val cy = dropTop + handleRadius
    return cx to cy
}

/** 对应手柄所指向文字行的目标锚点（供 touchOffset 与 Magnifier 使用）。 */
internal fun TermCanvasView.handleAnchorCenter(which: Int): Pair<Float, Float>? {
    val o = normalizedSelectionIndices() ?: return null
    val isStart = which == 1
    val rowIdx = if (isStart) o.startIdx else o.endIdx
    val col = if (isStart) o.startCol else o.endCol
    val x = colToX(col).coerceIn(0f, width.toFloat())
    val y = rowTopY(rowIdx) + rowH * 0.5f
    return x to y
}

internal fun TermCanvasView.hitTestHandle(x: Float, y: Float): Int {
    val c1 = handleDropCenter(1)
    val c2 = handleDropCenter(2)
    val d1 = c1?.let { hypot((x - it.first).toDouble(), (y - it.second).toDouble()).toFloat() } ?: Float.MAX_VALUE
    val d2 = c2?.let { hypot((x - it.first).toDouble(), (y - it.second).toDouble()).toFloat() } ?: Float.MAX_VALUE
    val best = min(d1, d2)
    if (best > handleHitRadius) return 0
    return if (d1 <= d2) 1 else 2
}

internal fun TermCanvasView.updateHandleFromTouch(touchX: Float, touchY: Float) {
    val ordered = normalizedSelectionIndices() ?: return
    val targetX = touchX - dragOffsetX
    val targetY = touchY - dragOffsetY
    val (rowIdx, rawCol) = pointToRowCol(targetX, targetY, roundCol = true) ?: return
    val row = rows[rowIdx]

    var si = ordered.startIdx
    var sc = ordered.startCol
    var ei = ordered.endIdx
    var ec = ordered.endCol

    if (activeHandle == 1) {
        val col = TermText.snapCol(row, rawCol, forEnd = false)
        if (rowIdx > ei || (rowIdx == ei && col > ec)) {
            // 拖过右手柄：自然交换角色，平滑继续向右/向下扩选
            si = ei
            sc = ec
            ei = rowIdx
            ec = TermText.snapCol(row, rawCol, forEnd = true)
            activeHandle = 2
            // 同步更新横向 offset，避免交换瞬间水滴偏移跳变
            dragOffsetX = touchX - colToX(ec)
        } else {
            si = rowIdx
            sc = col
        }
    } else {
        val col = TermText.snapCol(row, rawCol, forEnd = true)
        if (rowIdx < si || (rowIdx == si && col < sc)) {
            // 拖过左手柄：自然交换角色，平滑继续向左/向上扩选
            ei = si
            ec = sc
            si = rowIdx
            sc = TermText.snapCol(row, rawCol, forEnd = false)
            activeHandle = 1
            dragOffsetX = touchX - colToX(sc)
        } else {
            ei = rowIdx
            ec = col
        }
    }

    // 防止拖成 0 宽空选区导致手柄消失（至少留 1 字宽或停在相邻边）
    if (si == ei && sc == ec) {
        val maxW = TermText.displayWidth(rows[si])
        if (activeHandle == 2 && ec < maxW) ec = TermText.snapCol(rows[si], ec + 1, forEnd = true)
        else if (activeHandle == 1 && sc > 0) sc = TermText.snapCol(rows[si], sc - 1, forEnd = false)
    }

    selection = TermCanvasView.SelAnchor(rows[si].id, sc, rows[ei].id, ec)
    val magRowIdx = if (activeHandle == 1) si else ei
    val magCol = if (activeHandle == 1) sc else ec
    showMagnifier(colToX(magCol), rowTopY(magRowIdx) + rowH * 0.5f)
}

internal fun TermCanvasView.updateLongPressDrag(touchX: Float, touchY: Float) {
    val startIdx = rowIndexById[longPressAnchorStartId] ?: return
    val endIdx = rowIndexById[longPressAnchorEndId] ?: startIdx
    val (rowIdx, rawCol) = pointToRowCol(touchX, touchY, roundCol = true) ?: return
    val row = rows[rowIdx]
    val beforeAnchor = rowIdx < startIdx || (rowIdx == startIdx && rawCol < longPressAnchorStartCol)
    if (beforeAnchor) {
        val sc = TermText.snapCol(row, rawCol, forEnd = false)
        selection = TermCanvasView.SelAnchor(row.id, sc, rows[endIdx].id, longPressAnchorEndCol)
        showMagnifier(colToX(sc), rowTopY(rowIdx) + rowH * 0.5f)
    } else {
        val ec = TermText.snapCol(row, rawCol, forEnd = true)
        selection = TermCanvasView.SelAnchor(rows[startIdx].id, longPressAnchorStartCol, row.id, ec)
        showMagnifier(colToX(ec), rowTopY(rowIdx) + rowH * 0.5f)
    }
}

// ---- 放大镜 ----

internal fun TermCanvasView.showMagnifier(x: Float, y: Float) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
    if (!isAttachedToWindow || width <= 0 || height <= 0) return
    val mag = magnifier ?: createMagnifier()?.also { magnifier = it } ?: return
    mag.show(x.coerceIn(0f, width.toFloat()), y.coerceIn(0f, height.toFloat()))
}

internal fun TermCanvasView.createMagnifier(): Magnifier? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        return runCatching {
            Magnifier.Builder(this)
                .setSize((116f * density).roundToInt(), (48f * density).roundToInt())
                .setInitialZoom(1.45f)
                .setCornerRadius(10f * density)
                .setElevation(6f * density)
                .setDefaultSourceToMagnifierOffset(0, -(54f * density).roundToInt())
                .build()
        }.getOrNull()
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        @Suppress("DEPRECATION")
        return runCatching { Magnifier(this) }.getOrNull()
    }
    return null
}

internal fun TermCanvasView.dismissMagnifier() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        runCatching { magnifier?.dismiss() }
    }
}

// ---- 坐标换算与辅助 ----

internal fun TermCanvasView.updateFontMetrics() {
    textPaint.textSize = fontSp * dm.scaledDensity
    textPaint.textScaleX = 1f
    cellW = max(1f, textPaint.measureText("MMMMMMMMMM") / 10f)
    rowH = termRowPx(fontSp, dm.scaledDensity)
    val fm = textPaint.fontMetrics
    baselineOffset = (rowH - (fm.ascent + fm.descent)) * 0.5f
    underlineOffset = max(1.5f * density, fm.descent * 0.65f)
}

internal fun TermCanvasView.colToX(col: Int): Float = padH + col * cellW

internal fun TermCanvasView.rowTopY(idx: Int): Float = padV + idx * rowH - contentScrollY

internal fun TermCanvasView.handleDropTop(tipY: Float): Float {
    if (height <= 0) return tipY
    val margin = 2f * density
    val maxTop = max(margin, height - handleDiameter - margin)
    return tipY.coerceAtMost(maxTop)
}

/** 选中底部行时自动向上微滚，给下方水滴手柄留出完整可拖空间。 */
internal fun TermCanvasView.ensureHandleVisible(rowIdx: Int) {
    if (height <= 0) return
    val bottomNeed = rowTopY(rowIdx) + rowH + handleDiameter + 6f * density
    if (bottomNeed > height) {
        setScrollYClamped(contentScrollY + (bottomNeed - height))
    }
}

internal fun TermCanvasView.maxScrollY(): Float {
    if (height <= 0) return 0f
    // 选区激活时底部多留水滴手柄空间，确保底行手柄完整露出不贴边
    val extraBottom = if (selection != null) handleDiameter + 8f * density else 0f
    val contentH = padV * 2f + effectiveRowCount * rowH + extraBottom
    return max(0f, contentH - height)
}

internal fun TermCanvasView.setScrollYClamped(v: Float) {
    contentScrollY = v.coerceIn(0f, maxScrollY())
}

internal fun TermCanvasView.firstVisibleRowIndex(): Int {
    if (rows.isEmpty()) return 0
    return floor((contentScrollY - padV) / rowH).toInt().coerceIn(0, rows.lastIndex)
}

internal fun TermCanvasView.lastVisibleRowIndex(): Int {
    if (rows.isEmpty()) return 0
    return ceil((contentScrollY + height - padV) / rowH).toInt().coerceIn(0, rows.lastIndex)
}

internal fun TermCanvasView.pointToRowCol(x: Float, y: Float, roundCol: Boolean): Pair<Int, Int>? {
    if (rows.isEmpty()) return null
    val contentY = y + contentScrollY - padV
    val idx = floor(contentY / rowH).toInt().coerceIn(0, rows.lastIndex)
    val row = rows[idx]
    val raw = (x - padH) / cellW
    val col = if (roundCol) raw.roundToInt() else floor(raw).toInt()
    val maxCol = max(TermText.displayWidth(row), 0)
    return idx to col.coerceIn(0, maxCol)
}

internal fun TermCanvasView.scheduleAutoScroll() {
    if (autoScrollScheduled) return
    autoScrollScheduled = true
    postOnAnimation(autoScrollRunnable)
}

internal fun TermCanvasView.urlColsFor(row: TermRow): List<IntRange> {
    if (row.spans.isEmpty()) return emptyList()
    urlColsCache[row.id]?.let { (cachedSpans, cachedRanges) ->
        if (cachedSpans === row.spans) return cachedRanges
    }
    val text = TermText.rowText(row)
    if (!text.contains("http://") && !text.contains("https://")) {
        urlColsCache[row.id] = row.spans to emptyList()
        return emptyList()
    }
    val matches = TermCanvasView.UrlRegex.findAll(text).toList()
    if (matches.isEmpty()) {
        urlColsCache[row.id] = row.spans to emptyList()
        return emptyList()
    }
    val ranges = ArrayList<IntRange>(matches.size)
    for (m in matches) {
        val c1 = TermText.charToCol(row, m.range.first, end = false)
        val c2 = TermText.charBoundaryCol(row, m.range.last + 1)
        if (c2 > c1) ranges.add(c1 until c2)
    }
    urlColsCache[row.id] = row.spans to ranges
    return ranges
}

internal fun TermCanvasView.isColInRanges(col: Int, ranges: List<IntRange>): Boolean {
    for (r in ranges) {
        if (col in r) return true
    }
    return false
}

internal fun TermCanvasView.notifyScrollStateIfChanged() {
    val canForward = maxScrollY() - contentScrollY > 1f
    if (canForward != lastReportedCanScrollForward || follow != lastReportedFollow) {
        lastReportedCanScrollForward = canForward
        lastReportedFollow = follow
        onScrollStateChanged?.invoke(canForward, follow)
    }
}

internal fun TermCanvasView.notifySelectionChanged() {
    val ordered = normalizedSelectionIndices()
    if (ordered == null) {
        onSelectionChanged?.invoke(TermCanvasView.SelectionUiState(active = false))
        return
    }
    val text = TermText.selectedText(
        rows,
        rows[ordered.startIdx].id,
        ordered.startCol,
        rows[ordered.endIdx].id,
        ordered.endCol,
    )
    val topY = rowTopY(ordered.startIdx)
    val bottomY = rowTopY(ordered.endIdx) + rowH
    val handleBottomY = if (ordered.isEmpty) bottomY else bottomY + handleDiameter
    val cx = if (ordered.startIdx == ordered.endIdx) {
        (colToX(ordered.startCol) + colToX(ordered.endCol)) * 0.5f
    } else {
        width * 0.5f
    }
    onSelectionChanged?.invoke(
        TermCanvasView.SelectionUiState(
            active = true,
            hasText = text.isNotEmpty(),
            dragging = activeHandle != 0 || longPressMoved,
            topY = topY,
            bottomY = bottomY,
            handleBottomY = handleBottomY,
            centerX = cx,
            viewportW = width,
            viewportH = height,
            singleUrl = if (text.isNotEmpty()) TermText.extractSingleUrl(text) else null,
        )
    )
}


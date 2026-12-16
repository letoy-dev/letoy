package com.letoy.agent.android.edge

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.AndroidUiFrameClock
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.letoy.agent.android.AppNav
import com.letoy.agent.android.R
import com.letoy.agent.android.runtime.daemon.UdsClient
import com.letoy.agent.android.runtime.daemon.WorkerDaemon
import com.letoy.agent.android.ui.theme.LetoyTheme
import kotlin.math.abs

internal enum class EdgeSide { LEFT, RIGHT }

/**
 * 边缘面板（docs/edge-float.md）。管理两个悬浮窗：
 * - 把手窗口：屏幕左/右边缘一条窄触摸区。往里滑呼出面板（整段手势都归它，面板跟手）；
 *   长按后可自由拖动，松手吸附到最近的一侧。
 * - 面板窗口：全屏透明，常驻但平时隐藏（不可见 + 不可触摸），避免每次呼出时临时建窗口。
 *
 * [offset] 是面板离展开位置的距离（0 = 完全展开，[closedOffset] = 完全收起），方向由 [side] 决定，
 * 所有拖动距离/速度都先换算成「朝收起方向为正」再处理。
 */
/** [context] 必须是已连接的无障碍服务：TYPE_ACCESSIBILITY_OVERLAY 窗口只能用它的 WindowManager 添加。 */
internal class EdgePanelController(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    // Animatable.animateTo 需要帧时钟（MonotonicFrameClock）驱动；Compose 外面的协程要自己带上
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + AndroidUiFrameClock(Choreographer.getInstance())
    )
    private val lifecycleOwner = OverlayLifecycleOwner()
    private val prefs = EdgePanel.prefs(context)

    /** 把手/面板所在的一侧（Compose 读它决定面板贴哪边）。 */
    var side by mutableStateOf(EdgeSide.valueOf(prefs.getString(KEY_SIDE, null) ?: EdgeSide.RIGHT.name))
        private set
    private var configRev by mutableStateOf(0)
    private var handleYFraction = prefs.getFloat(KEY_Y_FRACTION, DEFAULT_Y_FRACTION)

    /** 把手中心的屏幕纵坐标：面板底部「letoy ●」按钮的中心对齐它（见 [panelTop]）。 */
    private var handleCenterY by mutableIntStateOf(0)

    // 面板宽 + 边距 + 阴影余量，保证收起时完全在屏幕外
    private val closedOffset = (PanelWidth.value + PanelEdgeMargin.value + 24f) * density
    val offset = Animatable(closedOffset)

    fun progress(): Float = (1f - offset.value / closedOffset).coerceIn(0f, 1f)

    /** 面板的 translationX：右侧往右为收起，左侧往左为收起。 */
    fun panelTranslationX(): Float = if (side == EdgeSide.RIGHT) offset.value else -offset.value

    /** 屏幕坐标系的横向量（位移/速度）换算成「朝收起方向为正」。 */
    fun toClosing(screenDx: Float): Float = if (side == EdgeSide.RIGHT) screenDx else -screenDx

    private val handleWidth = dp(HANDLE_TOUCH_WIDTH_DP)
    private val handleHeight = dp(HANDLE_HEIGHT_DP)
    private val handleBar = View(context).apply {
        background = GradientDrawable().apply {
            cornerRadius = dp(3).toFloat()
            setColor(HANDLE_COLOR)
        }
    }
    private val handleView = createHandleView()
    private val handleParams = WindowManager.LayoutParams(
        handleWidth, handleHeight,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        title = "LetoyEdgeHandle"
    }
    private var handleSnapJob: Job? = null

    private val panelRoot = PanelRootLayout(context) { close() }
    private val panelParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        title = "LetoyEdgePanel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private enum class Mode { HIDDEN, MOVING, OPEN }
    private var mode: Mode? = null

    /** workerd 是否在线（「letoy ●」胶囊上的状态点）；面板可见期间每 3 秒经 UDS 探一次 /health。 */
    var serviceOnline by mutableStateOf(false)
        private set
    private var probeJob: Job? = null
    private var backCallback: Any? = null

    fun attach() {
        lifecycleOwner.start()
        // 把手先加、面板后加：面板展开后盖在把手上面，隐藏时又不挡把手
        applySideToHandleBar()
        placeHandleOnEdge()
        wm.addView(handleView, handleParams)

        lifecycleOwner.attachTo(panelRoot)
        panelRoot.addView(ComposeView(context).apply {
            setContent {
                LetoyTheme {
                    EdgePanelOverlay(this@EdgePanelController, defaultPanelItems(context), chatPanelAction(context), phonePanelAction(context))
                }
            }
        })
        setMode(Mode.HIDDEN, apply = false)
        wm.addView(panelRoot, panelParams)
    }

    fun detach() {
        scope.cancel()
        unregisterBack()
        handleView.setOnTouchListener(null)
        runCatching { wm.removeView(panelRoot) }
        runCatching { wm.removeView(handleView) }
        lifecycleOwner.destroy()
    }

    fun onConfigurationChanged() {
        configRev++
        handleSnapJob?.cancel()
        placeHandleOnEdge()
        updateHandleLayout()
    }

    // ---- 面板：手势 / 动画 ----

    /** 从把手往里拖了 [distance] px（已扣除触摸阈值）。 */
    private fun dragFromHandle(distance: Float) {
        showPanel()
        var target = closedOffset - distance
        if (target < 0f) target *= OVERDRAG_RESISTANCE
        scope.launch { offset.snapTo(target) }
    }

    /** 面板上拖动，[closingDx] 朝收起方向为正。 */
    fun dragBy(closingDx: Float) {
        val current = offset.value
        val next = current + if (current + closingDx < 0f) closingDx * OVERDRAG_RESISTANCE else closingDx
        scope.launch { offset.snapTo(next.coerceAtMost(closedOffset)) }
    }

    /** 松手：按速度（px/s，朝收起方向为正）和当前位置决定展开还是收起。 */
    fun settle(closingVelocity: Float) {
        val fling = FLING_VELOCITY_DP * density
        val open = when {
            closingVelocity < -fling -> true
            closingVelocity > fling -> false
            else -> offset.value < closedOffset / 2
        }
        if (open) open(closingVelocity) else close(closingVelocity)
    }

    fun open(closingVelocity: Float = 0f) {
        showPanel()
        setMode(Mode.OPEN)
        // 限制初速度 + 偏大阻尼：快速甩出也只轻微回弹，不会冲出去一大截
        val v = closingVelocity.coerceIn(-MAX_SETTLE_VELOCITY_DP * density, MAX_SETTLE_VELOCITY_DP * density)
        scope.launch {
            offset.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 500f), v)
        }
    }

    fun close(closingVelocity: Float = 0f) {
        if (mode == Mode.HIDDEN) return
        setMode(Mode.MOVING)
        val v = closingVelocity.coerceIn(-MAX_SETTLE_VELOCITY_DP * density, MAX_SETTLE_VELOCITY_DP * density)
        scope.launch {
            offset.animateTo(closedOffset, spring(dampingRatio = 1f, stiffness = 600f), v)
            setMode(Mode.HIDDEN)
        }
    }

    fun launch(item: PanelItem) {
        if (item.slideOut) return launch(PanelAction(item.label, item.intent))
        try {
            val target = Intent(item.intent)
            // letoy 自己的页（终端）：压在主任务的聊天页上开（AppNav），返回落到聊天、不叠第二个终端页；
            // 「letoy」图标是桌面启动 intent（带 MAIN），照桌面图标原样恢复
            if (target.component?.packageName == context.packageName && target.action == null) AppNav.openOver(context, target)
            else context.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, context.getString(R.string.edge_open_fail_fmt, item.label), Toast.LENGTH_SHORT).show()
        }
        close()
    }

    /**
     * 打开悬浮对话框：Activity 自己做从面板后面滑出的动画（不用系统切换动画），
     * 面板稍晚一点缩回，看起来是卡片从面板里「接力」出来。
     */
    fun launch(action: PanelAction) {
        val intent = Intent(action.intent)
            .putExtra(EdgePanel.EXTRA_SIDE, side.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent, ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle())
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, context.getString(R.string.edge_open_fail_fmt, action.label), Toast.LENGTH_SHORT).show()
        }
        scope.launch {
            delay(ACTION_CLOSE_DELAY_MS)
            close()
        }
    }

    // ---- 面板：位置 ----

    /** 面板最大高度：超出时入口区滚动，底部按钮固定。 */
    fun maxPanelHeight(): Int {
        @Suppress("UNUSED_VARIABLE") val rev = configRev
        return (screenSize().second * MAX_PANEL_HEIGHT_FRACTION).toInt()
    }

    /**
     * 高 [panelHeight] 的面板顶部纵坐标：底部按钮中心对齐把手中心，面板往上长；
     * 离状态栏/导航栏不足 12dp 就整体平移（按钮会略偏离把手，但面板完整可见）。
     */
    fun panelTop(panelHeight: Int): Int {
        val (_, h) = screenSize()
        val (barTop, barBottom) = systemBarInsets()
        val minY = barTop + dp(PANEL_BAR_GAP_DP)
        val maxY = h - barBottom - dp(PANEL_BAR_GAP_DP) - panelHeight
        val y = handleCenterY - (panelHeight - (PanelButtonCenterFromBottom.value * density).toInt())
        return if (maxY < minY) minY else y.coerceIn(minY, maxY)
    }

    private fun systemBarInsets(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                .let { it.top to it.bottom }
        } else {
            dp(24) to dp(48)
        }

    private fun showPanel() {
        if (mode == Mode.HIDDEN) {
            setMode(Mode.MOVING)
            setHandleRetracted(true)
            startProbing()
        }
    }

    private fun startProbing() {
        probeJob?.cancel()
        probeJob = scope.launch {
            while (isActive && mode != Mode.HIDDEN) {
                serviceOnline = withContext(Dispatchers.IO) { probeService() }
                delay(3000)
            }
        }
    }

    private fun probeService(): Boolean = runCatching {
        UdsClient.get(WorkerDaemon.socketFile(context), "/health", timeoutMs = 800)
        true
    }.getOrDefault(false)

    // ---- 面板窗口状态 ----

    /**
     * HIDDEN：不可见、不可触摸、不抢焦点（alpha=0 才能让触摸穿透到下面的 App，Android 12+ 的限制）。
     * MOVING：可见但不可触摸（拖动由把手窗口接收）。
     * OPEN：可触摸、可获焦（接收返回键）。
     */
    private fun setMode(newMode: Mode, apply: Boolean = true) {
        if (mode == newMode) return
        val wasHidden = mode == Mode.HIDDEN
        mode = newMode
        val passive = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        panelParams.flags = if (newMode == Mode.OPEN) panelParams.flags and passive.inv() else panelParams.flags or passive
        panelParams.alpha = if (newMode == Mode.HIDDEN) 0f else 1f
        panelRoot.visibility = if (newMode == Mode.HIDDEN) View.INVISIBLE else View.VISIBLE
        if (apply && panelRoot.isAttachedToWindow) runCatching { wm.updateViewLayout(panelRoot, panelParams) }
        if (newMode == Mode.OPEN) registerBack() else unregisterBack()
        if (newMode == Mode.HIDDEN && apply && !wasHidden) setHandleRetracted(false)
    }

    private fun registerBack() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || backCallback != null) return
        backCallback = registerBackApi33()
    }

    private fun unregisterBack() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val cb = backCallback as? OnBackInvokedCallback ?: return
        panelRoot.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
        backCallback = null
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun registerBackApi33(): OnBackInvokedCallback? {
        val dispatcher = panelRoot.findOnBackInvokedDispatcher() ?: return null
        val cb = OnBackInvokedCallback { close() }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
        return cb
    }

    // ---- 把手 ----

    private var captureHidden = false
    private var suppressed = false

    /** 截屏时暂时藏起把手（只藏画面：截图前后一两帧，用户来不及点）。 */
    fun setHandleHidden(hidden: Boolean) {
        captureHidden = hidden
        applyHandleVisibility()
    }

    /**
     * 手机任务进行中（letoy 在操作屏幕）：把手藏起来且不接触摸，面板收起。
     * 无障碍注入的点按会落到最上层窗口，把手留着就会把贴边的点按吃掉；光设 INVISIBLE 不够，
     * 窗口本身照样接触摸，要加 FLAG_NOT_TOUCHABLE。
     */
    fun setSuppressed(on: Boolean) {
        if (suppressed == on) return
        suppressed = on
        if (on) close()
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        handleParams.flags = if (on) handleParams.flags or f else handleParams.flags and f.inv()
        updateHandleLayout()
        applyHandleVisibility()
    }

    private fun applyHandleVisibility() {
        handleView.visibility = if (captureHidden || suppressed) View.INVISIBLE else View.VISIBLE
    }

    private fun screenSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            context.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        }

    private fun edgeX(s: EdgeSide): Int = if (s == EdgeSide.LEFT) 0 else screenSize().first - handleWidth

    /** 按保存的一侧和高度比例摆放把手（避让顶部/底部系统栏，小窗下不因 h < handleHeight 崩溃）。 */
    private fun placeHandleOnEdge() {
        val (_, h) = screenSize()
        val minY = dp(48).coerceAtMost((h - handleHeight).coerceAtLeast(0))
        val maxY = (h - handleHeight - dp(36)).coerceAtLeast(minY)
        handleParams.x = edgeX(side)
        handleParams.y = (h * handleYFraction).toInt().coerceIn(minY, maxY)
        handleCenterY = handleParams.y + handleHeight / 2
    }

    private fun updateHandleLayout() {
        if (handleView.isAttachedToWindow) runCatching { wm.updateViewLayout(handleView, handleParams) }
    }

    /** 把手竖条贴着所在一侧的屏幕边缘。 */
    private fun applySideToHandleBar() {
        val lp = handleBar.layoutParams as FrameLayout.LayoutParams
        lp.gravity = (if (side == EdgeSide.LEFT) Gravity.LEFT else Gravity.RIGHT) or Gravity.CENTER_VERTICAL
        lp.leftMargin = if (side == EdgeSide.LEFT) dp(2) else 0
        lp.rightMargin = if (side == EdgeSide.RIGHT) dp(2) else 0
        handleBar.layoutParams = lp
    }

    /** 面板出来时把手缩进屏幕边缘，面板收起后再滑出来。 */
    private fun setHandleRetracted(retracted: Boolean) {
        val hiddenTx = (handleWidth).toFloat() * if (side == EdgeSide.LEFT) -1f else 1f
        handleBar.animate().cancel()
        handleBar.animate()
            .translationX(if (retracted) hiddenTx else 0f)
            .setDuration(if (retracted) 140L else 260L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** 长按拖动松手后：吸附到最近一侧，记住位置。 */
    private fun snapHandleToNearestEdge() {
        val (w, h) = screenSize()
        val newSide = if (handleParams.x + handleWidth / 2 < w / 2) EdgeSide.LEFT else EdgeSide.RIGHT
        side = newSide
        applySideToHandleBar()
        handleYFraction = handleParams.y.toFloat() / h
        handleCenterY = handleParams.y + handleHeight / 2
        prefs.edit().putString(KEY_SIDE, newSide.name).putFloat(KEY_Y_FRACTION, handleYFraction).apply()

        val anim = Animatable(handleParams.x.toFloat())
        handleSnapJob?.cancel()
        handleSnapJob = scope.launch {
            anim.animateTo(edgeX(newSide).toFloat(), spring(dampingRatio = 0.8f, stiffness = 500f)) {
                handleParams.x = value.toInt()
                updateHandleLayout()
            }
        }
    }

    private fun setHandleLifted(lifted: Boolean) {
        handleBar.animate().cancel()
        handleBar.animate()
            .scaleX(if (lifted) 1.8f else 1f)
            .scaleY(if (lifted) 1.1f else 1f)
            .alpha(if (lifted) 1f else 0.85f)
            .setDuration(150L)
            .start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createHandleView(): View =
        FrameLayout(context).apply {
            addView(handleBar, FrameLayout.LayoutParams(dp(HANDLE_BAR_WIDTH_DP), dp(HANDLE_BAR_HEIGHT_DP)))
            handleBar.alpha = 0.85f
            // 全面屏手势下，屏幕边缘的横滑默认是系统返回；把把手区域排除掉
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
                }
            }
            setOnTouchListener(HandleTouchListener())
        }

    /**
     * 把手手势：
     * - 往屏幕内横滑 → 面板跟手，松手吸附展开/收起；
     * - 轻点 → 展开；
     * - 长按（不动）→ 进入拖动，松手吸附到最近一侧。
     */
    private inner class HandleTouchListener : View.OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var swiping = false
        private var repositioning = false
        private var tracker: VelocityTracker? = null
        private var view: View? = null

        private val enterReposition = Runnable {
            repositioning = true
            handleSnapJob?.cancel()
            view?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            setHandleLifted(true)
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view = v
                    downX = e.rawX
                    downY = e.rawY
                    startX = handleParams.x
                    startY = handleParams.y
                    swiping = false
                    repositioning = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().apply { addMovement(e) }
                    v.postDelayed(enterReposition, longPressTimeout)
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(e)
                    if (repositioning) {
                        moveHandleTo(startX + (e.rawX - downX).toInt(), startY + (e.rawY - downY).toInt())
                        return true
                    }
                    val inward = -toClosing(e.rawX - downX)
                    if (!swiping && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) {
                        v.removeCallbacks(enterReposition)
                    }
                    if (!swiping && inward > slop && inward > abs(e.rawY - downY)) {
                        swiping = true
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                    if (swiping) dragFromHandle(inward - slop)
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(enterReposition)
                    tracker?.addMovement(e)
                    when {
                        repositioning -> {
                            setHandleLifted(false)
                            snapHandleToNearestEdge()
                        }
                        swiping -> {
                            val vx = tracker?.let { t -> t.computeCurrentVelocity(1000); toClosing(t.xVelocity) } ?: 0f
                            settle(vx)
                        }
                        // 不再允许轻点直接展开面板，仅明确向内横滑才展开，彻底避免打字/点右下角按钮误触
                    }
                    reset()
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(enterReposition)
                    when {
                        repositioning -> {
                            setHandleLifted(false)
                            snapHandleToNearestEdge()
                        }
                        swiping -> settle(0f)
                    }
                    reset()
                }
            }
            return true
        }

        private fun moveHandleTo(x: Int, y: Int) {
            val (w, h) = screenSize()
            val maxX = (w - handleWidth).coerceAtLeast(0)
            val minY = dp(48).coerceAtMost((h - handleHeight).coerceAtLeast(0))
            val maxY = (h - handleHeight - dp(36)).coerceAtLeast(minY)
            handleParams.x = x.coerceIn(0, maxX)
            handleParams.y = y.coerceIn(minY, maxY)
            updateHandleLayout()
        }

        private fun reset() {
            tracker?.recycle()
            tracker = null
            swiping = false
            repositioning = false
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    /** 面板窗口的根布局；Android 12 及以下用返回键事件关闭面板。 */
    private class PanelRootLayout(context: Context, private val onBack: () -> Unit) : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) onBack()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private companion object {
        const val KEY_SIDE = "handle_side"
        const val KEY_Y_FRACTION = "handle_y_fraction"
        // 默认放中上部，避开软键盘右侧按键区与拇指右下角常用热区
        const val DEFAULT_Y_FRACTION = 0.42f
        const val MAX_PANEL_HEIGHT_FRACTION = 0.62f
        const val PANEL_BAR_GAP_DP = 12
        const val ACTION_CLOSE_DELAY_MS = 80L

        const val HANDLE_TOUCH_WIDTH_DP = 16
        const val HANDLE_HEIGHT_DP = 100
        const val HANDLE_BAR_WIDTH_DP = 5
        const val HANDLE_BAR_HEIGHT_DP = 88
        const val HANDLE_COLOR = 0x99888888.toInt()
        const val FLING_VELOCITY_DP = 400f
        const val MAX_SETTLE_VELOCITY_DP = 1500f
        const val OVERDRAG_RESISTANCE = 0.3f
    }
}

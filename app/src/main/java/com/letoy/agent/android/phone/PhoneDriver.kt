package com.letoy.agent.android.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

class PhoneFailure(val code: String, message: String, val data: JSONObject? = null) : Exception(message)
internal fun fail(code: String, message: String): Nothing = throw PhoneFailure(code, message)

/**
 * 读界面树、注入手势、输入（主屏前台模式）。
 * 只在主线程用。节点每次动作现找，不跨窗口保留。
 * [touchThrough] 包住每次注入的手势：状态条是能点的浮窗，压在目标上时会把点击吃掉，手势期间要让它不接收触摸。
 */
internal class PhoneDriver(private val service: AccessibilityService,
                           private val touchThrough: suspend (suspend () -> Unit) -> Unit = { it() }) {
    data class Entry(val path: List<Int>, val bounds: Rect, val label: String, val editable: Boolean, val password: Boolean,
                     val clickable: Boolean, val scrollable: Boolean)
    private val entries = linkedMapOf<String, Entry>()
    private var serial = 0L
    private var signature = ""
    private var snapScan: Scan? = null
    private var currentId = ""
    private var rootWindow = -1

    fun windows(): List<AccessibilityWindowInfo> = service.windows

    fun activeRoot(): AccessibilityNodeInfo? = service.rootInActiveWindow

    private fun root(): AccessibilityNodeInfo = activeRoot()
        ?: fail("A11Y_UNAVAILABLE", "当前窗口没有可读取的界面树；可尝试截图")

    fun size(): Pair<Int, Int> {
        val wm = service.getSystemService(android.view.WindowManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
        }
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return if (dm.widthPixels > 0 && dm.heightPixels > 0) dm.widthPixels to dm.heightPixels
        else service.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
    }

    @Suppress("DEPRECATION")
    fun rotation(): Int = service.getSystemService(android.view.WindowManager::class.java).defaultDisplay.rotation

    /** [frame]：方向、应用窗口和根窗口，节点之外的那部分指纹。 */
    data class Scan(val entries: List<Entry>, val fingerprint: String, val windows: JSONArray,
                    val packageName: String?, val treeAvailable: Boolean, val limited: Boolean, val frame: String = fingerprint)

    private var cacheClearedAt = 0L

    /** 节点缓存只靠被限流的事件（notificationTimeout 500ms）得知内容变化，动作后马上取快照可能还是旧字。现取。 */
    private fun dropStaleCache() {
        if (android.os.Build.VERSION.SDK_INT < 34) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - cacheClearedAt < 100) return // 同一个动作里连续检查共用一次
        service.clearCache(); cacheClearedAt = now
    }

    fun scan(): Scan {
        dropStaleCache()
        val windows = JSONArray()
        var fallbackPackage: String? = null
        val fingerprint = StringBuilder().append(service.resources.configuration.orientation)
        fingerprint.append(':').append(rotation())
        windows().take(20).forEach { w ->
            if (w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                val bounds = Rect().also { w.getBoundsInScreen(it) }
                val wr = w.root
                val pkg = try { wr?.packageName?.toString() } finally { @Suppress("DEPRECATION") wr?.recycle() }
                if (w.isActive) fallbackPackage = pkg
                windows.put(JSONObject().put("id", w.id).put("type", w.type).put("active", w.isActive)
                    .put("focused", w.isFocused).put("title", w.title?.toString()?.take(80))
                    .put("package", pkg).put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))))
                // 键盘和临时系统窗口不算进界面身份
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION)
                    fingerprint.append('|').append(w.id).append(':').append(bounds).append(':').append(w.isActive)
            }
        }
        val root = activeRoot()
        rootWindow = root?.windowId ?: -1
        val pkg = root?.packageName?.toString() ?: fallbackPackage
        fingerprint.append('|').append(pkg).append(':').append(rootWindow)
        val frame = fingerprint.toString()
        val list = ArrayList<Entry>()
        var visited = 0
        var limited = false
        fun walk(n: AccessibilityNodeInfo, path: List<Int>, depth: Int): String {
            if (++visited > 3000 || depth > 40) { limited = true; return "" }
            if (!n.isVisibleToUser) return ""
            val r = Rect().also { n.getBoundsInScreen(it) }
            val own = if (n.isPassword) "[密码内容隐藏]" else
                listOf(n.text?.toString(), n.contentDescription?.toString()).filterNotNull().distinct().joinToString(" ").take(300)
            val include = !r.isEmpty && (own.isNotBlank() || n.isClickable || n.isEditable || n.isScrollable)
            val index = if (include && list.size < 1200) list.size else -1
            if (index >= 0) list += Entry(path, r, own, n.isEditable, n.isPassword, n.isClickable, n.isScrollable)
            else if (include) limited = true
            val children = ArrayList<String>()
            for (i in 0 until n.childCount) {
                if (visited >= 3000) { limited = true; break }
                n.getChild(i)?.let { child ->
                    try { walk(child, path + i, depth + 1).takeIf { it.isNotBlank() }?.let { if (children.size < 6) children += it } }
                    finally { @Suppress("DEPRECATION") child.recycle() }
                }
            }
            val label = if (own.isBlank() && n.isClickable) children.distinct().joinToString(" ").take(300) else own
            if (index >= 0) list[index] = list[index].copy(label = label)
            // 只算模型看得到的节点：视频进度条、轮播图这类没字又不能点的节点一直在动，算进来快照就总是过期
            if (include) fingerprint.append('|').append(path).append(':').append(r).append(':').append(label.replace(SECONDS_CLOCK, "#"))
                .append(':').append(n.isEnabled).append(':').append(n.isClickable).append(':').append(n.isEditable)
            return if (n.isPassword) "[密码内容隐藏]" else label.ifBlank { children.joinToString(" ").take(300) }
        }
        if (root != null) try { walk(root, emptyList(), 0) } finally { @Suppress("DEPRECATION") root.recycle() }
        return Scan(list, fingerprint.toString(), windows, pkg, root != null, limited, frame = frame)
    }

    fun snapshot(full: Boolean = false, offset: Int = 0): JSONObject = snapshot(scan(), full, offset)

    fun snapshot(scan: Scan, full: Boolean = false, offset: Int = 0): JSONObject {
        signature = scan.fingerprint
        snapScan = scan
        currentId = "s${++serial}"
        entries.clear()
        val nodes = JSONArray()
        var budget = 0
        var next = offset.coerceIn(0, scan.entries.size)
        scan.entries.forEachIndexed { i, e ->
            val id = "$currentId:${i + 1}"
            entries[id] = e
            val estimate = 35 + e.label.sumOf { if (it.code > 127) 1.0 else 0.25 }.toInt()
            if (i >= offset && nodes.length() < (if (full) 300 else 65) && (full || budget + estimate <= 1500 || nodes.length() == 0)) {
                // 只写为真的标志，省模型上下文
                nodes.put(JSONObject().put("id", id).put("text", e.label)
                    .also { n -> if (e.editable) n.put("editable", true); if (e.clickable) n.put("clickable", true); if (e.scrollable) n.put("scrollable", true) }
                    .put("bounds", JSONArray(listOf(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom))))
                budget += estimate; next = i + 1
            } else if (i >= offset) budget = Int.MAX_VALUE / 2 // 保持连续的一页
        }
        val keyboard = windows().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        return JSONObject().put("snapshotId", currentId).put("package", scan.packageName ?: JSONObject.NULL)
            .put("keyboard", keyboard).put("treeAvailable", scan.treeAvailable)
            // 窗口列表只在没有界面树（靠它判断弹窗/系统窗口）或 full 时给
            .also { if (full || !scan.treeAvailable) it.put("windows", scan.windows) }
            .put("nodes", nodes).put("truncated", next < scan.entries.size || scan.limited)
            .put("totalNodes", scan.entries.size).put("scanLimited", scan.limited).put("offset", offset)
            .put("nextOffset", if (next < scan.entries.size) next else JSONObject.NULL)
    }

    /** 前台 App 的包名（活动的应用窗口），不扫界面树。 */
    fun activePackage(): String? {
        val w = windows().firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: return activeRoot()?.let { r -> r.packageName?.toString().also { @Suppress("DEPRECATION") r.recycle() } }
        val r = w.root ?: return null
        return try { r.packageName?.toString() } finally { @Suppress("DEPRECATION") r.recycle() }
    }

    /** 三星「letoy 想要打开 X 应用程序。」跳转确认（只认本 App 发起的）：勾「总是允许」再点「打开」。点了返回 true。 */
    fun allowAppJump(self: String): Boolean {
        val r = activeRoot() ?: return false
        val found = ArrayList<AccessibilityNodeInfo>()
        try {
            if (r.packageName?.toString() != "android") return false
            found += r.findAccessibilityNodeInfosByText("想要打开").orEmpty()
            if (found.none { it.text?.toString()?.startsWith("$self 想要打开") == true }) return false
            found += r.findAccessibilityNodeInfosByText("总是允许").orEmpty()
            found.firstOrNull { it.text?.toString() == "总是允许" && it.isVisibleToUser }
                ?.takeIf { !(it.isCheckable && it.isChecked) }?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            found += r.findAccessibilityNodeInfosByText("打开").orEmpty()
            val open = found.firstOrNull { it.text?.toString() == "打开" && it.isClickable && it.isVisibleToUser } ?: return false
            return open.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } finally { @Suppress("DEPRECATION") found.forEach { it.recycle() }; @Suppress("DEPRECATION") r.recycle() }
    }

    fun hasTree(): Boolean = activeRoot()?.let { @Suppress("DEPRECATION") it.recycle(); true } ?: false

    fun screenSignature(): String = scan().fingerprint

    /** 同一个界面：窗口相同，节点一一对应（文字、标志一样），位置只差几十像素以内。
     *  转动的唱片、跳动的角标这类节点一直在挪，要求完全一致的话截图和点击永远报界面已变化；点击时按路径重新取节点，小偏移没关系。 */
    fun sameScreen(a: Scan, b: Scan): Boolean {
        if (a.fingerprint == b.fingerprint) return true
        if (a.frame != b.frame) return false
        val x = a.entries; val y = b.entries
        return x.size == y.size && x.indices.all { i ->
            val p = x[i]; val q = y[i]
            p.path == q.path && p.editable == q.editable && p.clickable == q.clickable && p.scrollable == q.scrollable &&
                p.label.replace(SECONDS_CLOCK, "#") == q.label.replace(SECONDS_CLOCK, "#") &&
                kotlin.math.abs(p.bounds.left - q.bounds.left) <= MOVE_TOLERANCE && kotlin.math.abs(p.bounds.top - q.bounds.top) <= MOVE_TOLERANCE &&
                kotlin.math.abs(p.bounds.right - q.bounds.right) <= MOVE_TOLERANCE && kotlin.math.abs(p.bounds.bottom - q.bounds.bottom) <= MOVE_TOLERANCE
        }
    }
    fun unchangedSince(scan: Scan): Boolean = sameScreen(scan(), scan)

    fun assertFresh(id: String) {
        val stored = snapScan
        if (id != currentId || currentId.isEmpty() || stored == null || scan().let { it.fingerprint != signature && !sameScreen(it, stored) })
            fail("STALE_SNAPSHOT", "界面已变化，请先 observe 再操作")
    }

    private fun resolveEntry(target: String, snapshot: String): Entry {
        assertFresh(snapshot)
        return if (target.contains(':')) entries[target] ?: fail("STALE_SNAPSHOT", "节点已过期") else {
            val exact = entries.values.filter { it.label == target }
            val matches = if (exact.isNotEmpty()) exact else entries.values.filter { it.label.contains(target) }
            // 父节点和文字子节点同名时，优先唯一一个能操作的
            val actionable = matches.filter { it.clickable || it.editable || it.scrollable }
            val choice = if (actionable.size == 1) actionable else matches
            if (choice.isEmpty()) fail("TARGET_NOT_FOUND", "找不到目标")
            if (choice.size != 1) fail("AMBIGUOUS_TARGET", "有多个匹配，请使用节点编号")
            choice.single()
        }
    }

    private fun resolve(target: String, snapshot: String): Pair<AccessibilityNodeInfo, Entry> {
        val e = resolveEntry(target, snapshot)
        var n = root()
        for (i in e.path) {
            val next = n.getChild(i)
            @Suppress("DEPRECATION") n.recycle()
            n = next ?: fail("STALE_SNAPSHOT", "节点已失效")
        }
        if (n.windowId != rootWindow || !n.refresh()) {
            @Suppress("DEPRECATION") n.recycle()
            fail("STALE_SNAPSHOT", "窗口已变化")
        }
        return n to e
    }

    fun targetLabel(target: String, snapshot: String): String = resolve(target, snapshot).let { (n, e) ->
        @Suppress("DEPRECATION") n.recycle()
        // tap 可能往上找四层父节点去点：把它们的文字也算进风险判断，免得点个无害的子文字绕过敏感的父按钮
        val ancestors = (1..minOf(4, e.path.size)).mapNotNull { depth ->
            entries.values.firstOrNull { it.path == e.path.dropLast(depth) && it.clickable }?.label
        }
        (listOf(e.label) + ancestors).filter { it.isNotBlank() }.distinct().joinToString(" · ")
    }

    suspend fun tap(target: String, snapshot: String, long: Boolean) {
        val (node, entry) = resolve(target, snapshot)
        try {
            if (entry.password) fail("HANDOFF_REQUIRED", "密码字段请人工接管")
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            var n: AccessibilityNodeInfo? = node
            var done = false
            repeat(5) {
                val current = n ?: return@repeat
                if (!done && current.performAction(action)) done = true
                val parent = if (!done) current.parent else null
                if (current !== node) { @Suppress("DEPRECATION") current.recycle() }
                n = parent
            }
            n?.let { if (it !== node) { @Suppress("DEPRECATION") it.recycle() } }
            if (!done) gesture(entry.bounds.centerX().toFloat(), entry.bounds.centerY().toFloat(), long)
        } finally { @Suppress("DEPRECATION") node.recycle() }
    }

    fun assertCoordinates(x: Float, y: Float) {
        val (w, h) = size()
        if (x < 0 || y < 0 || x >= w || y >= h) fail("BAD_REQUEST", "坐标超出屏幕")
    }

    suspend fun gesture(x: Float, y: Float, long: Boolean = false) {
        assertCoordinates(x, y)
        if (isPasswordAt(x, y)) fail("HANDOFF_REQUIRED", "密码字段请人工接管")
        val p = Path().apply { moveTo(x, y) }
        touchThrough { stroke(p, if (long) 650L else 60L) }
    }

    private suspend fun stroke(path: Path, duration: Long) = dispatch(GestureDescription.StrokeDescription(path, 0, duration))

    /** 没有可滚动控件时（不给界面树的页面）用手指划：在屏幕中间慢慢划过约 56% 屏高，到终点再按住 250ms 才抬起——
     *  抬手速度为零就不会甩出惯性，每次滚动距离可预期、相邻两屏有重叠。down = 看下面的内容（手指往上划）。 */
    suspend fun swipe(direction: String, checkCancelled: () -> Unit = {}) {
        val (wi, hi) = size()
        val w = wi.toFloat(); val h = hi.toFloat()
        val (x0, y0, x1, y1) = when (direction) {
            "down" -> listOf(w / 2, h * .78f, w / 2, h * .22f)
            "up" -> listOf(w / 2, h * .22f, w / 2, h * .78f)
            "right" -> listOf(w * .8f, h / 2, w * .2f, h / 2)
            "left" -> listOf(w * .2f, h / 2, w * .8f, h / 2)
            else -> fail("BAD_REQUEST", "方向应为 up/down/left/right")
        }
        val path = Path().apply { moveTo(x0, y0); lineTo(x1, y1) }
        val move = GestureDescription.StrokeDescription(path, 0, 450, true)
        touchThrough {
            checkCancelled()
            dispatch(move)
            checkCancelled()
            dispatch(move.continueStroke(Path().apply { moveTo(x1, y1) }, 0, 250, false))
        }
    }

    /** 有界面树里的可滚动控件（或指定了目标）时走无障碍滚动动作；否则只能用 [swipe]。 */
    fun canScroll(target: String?): Boolean = target != null || entries.values.any { it.scrollable }

    private suspend fun dispatch(stroke: GestureDescription.StrokeDescription) {
        val done = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
            suspendCancellableCoroutine<Unit> { c ->
                val builder = GestureDescription.Builder().addStroke(stroke)
                val accepted = service.dispatchGesture(builder.build(),
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription) { if (c.isActive) c.resume(Unit) }
                        override fun onCancelled(g: GestureDescription) { if (c.isActive) c.resumeWith(Result.failure(PhoneFailure("OUTCOME_UNKNOWN", "手势被取消，请重新观察"))) }
                    }, null)
                if (!accepted && c.isActive) c.resumeWith(Result.failure(PhoneFailure("ACTION_FAILED", "系统拒绝手势")))
            }
        }
        if (done == null) fail("OUTCOME_UNKNOWN", "手势执行超时（无障碍可能已断开），请重新观察")
    }

    fun type(target: String, snapshot: String, text: String, enter: Boolean) {
        val (node, entry) = resolve(target, snapshot)
        try {
            if (entry.password || node.isPassword) fail("HANDOFF_REQUIRED", "密码字段请人工接管")
            if (!node.isEditable) fail("BAD_REQUEST", "目标不是输入框")
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            })
            if (!ok) fail("ACTION_FAILED", "系统拒绝输入")
            if (!node.refresh() || node.text?.toString() != text) fail("OUTCOME_UNKNOWN", "输入回读不一致，请观察确认")
            if (enter && !node.performAction(android.R.id.accessibilityActionImeEnter)) fail("ACTION_FAILED", "输入成功，但该输入框不支持回车动作")
        } finally { @Suppress("DEPRECATION") node.recycle() }
    }

    /** 当前快照里盖住 (x, y) 的节点文字（由外到内），给坐标点击做风险判断。没有树时为空。 */
    fun labelsAt(x: Float, y: Float): String = entries.values
        .filter { it.bounds.contains(x.toInt(), y.toInt()) && it.label.isNotBlank() }
        .map { it.label }.distinct().joinToString(" · ").take(600)

    /** 坐标 (x, y) 是否命中密码输入框，防止坐标点击绕过密码人工接管保护。 */
    fun isPasswordAt(x: Float, y: Float): Boolean = entries.values
        .any { it.password && it.bounds.contains(x.toInt(), y.toInt()) }

    /** 当前屏幕界面树是否包含高危上下文文案（如支付/删除/权限弹窗正文），防止通用「确定/允许」按钮绕过拦截。 */
    fun hasScreenContext(pattern: Regex): Boolean = entries.values.any { pattern.containsMatchIn(it.label) }

    /** 当前前台是否为系统权限/安装授权弹窗。 */
    fun isSystemPermissionDialog(): Boolean {
        val pkg = activePackage()?.lowercase().orEmpty()
        return pkg.contains("permissioncontroller") || pkg.contains("packageinstaller")
    }

    /**
     * 往当前有焦点的输入框写字，不需要界面树（自己画界面的 App 拿不到节点）。走 Android 13+ 无障碍服务自带的输入通道
     * （配置里的 flagInputMethodEditor），和用户正在用的键盘并存，不切输入法。整框替换成 [text]，再回读核对。
     */
    @android.annotation.SuppressLint("NewApi")
    suspend fun typeFocused(text: String, enter: Boolean, checkCancelled: () -> Unit = {}): JSONObject {
        if (android.os.Build.VERSION.SDK_INT < 33) fail("TARGET_NOT_FOUND", "Android 13 以下只能对界面树里的输入框输入")
        val im = service.inputMethod ?: fail("A11Y_UNAVAILABLE", "无障碍输入通道未启用；请在系统设置里把 letoy 的无障碍服务关掉再打开")
        val ic = im.currentInputConnection
        val info = im.currentInputEditorInfo
        if (!im.currentInputStarted || ic == null || info == null)
            fail("TARGET_NOT_FOUND", "没有获得焦点的输入框：先点一下输入框（键盘弹出）再输入")
        val cls = info.inputType and InputType.TYPE_MASK_CLASS
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val password = (cls == InputType.TYPE_CLASS_TEXT && variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
            (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        if (password) fail("HANDOFF_REQUIRED", "密码字段请人工接管")
        checkCancelled()
        ic.performContextMenuAction(android.R.id.selectAll)
        ic.commitText(text, 1, null)
        // commitText 是单向调用，等输入框处理完再读
        var actual: String? = null
        for (i in 0 until 10) {
            delay(80)
            checkCancelled()
            actual = ic.getSurroundingText(4000, 4000, 0)?.text?.toString()
            if (actual == text) break
        }
        if (actual != text) fail("OUTCOME_UNKNOWN", if (actual == null) "已写入，但输入框不支持回读，请截图确认" else "输入回读不一致，请截图确认")
        if (enter) {
            checkCancelled()
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) ic.performEditorAction(action)
            else {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
        }
        return JSONObject().put("focusedPackage", info.packageName ?: "").put("hint", info.hintText?.toString()?.take(60) ?: "")
    }

    fun scroll(direction: String, target: String?, snapshot: String) {
        assertFresh(snapshot)
        val e = target ?: entries.entries.filter { it.value.scrollable }.maxByOrNull { it.value.path.size }?.key
            ?: fail("TARGET_NOT_FOUND", "没有找到可滚动控件")
        val (node, _) = resolve(e, snapshot)
        try {
            val directionalAction = when (direction) {
                "up" -> android.R.id.accessibilityActionScrollUp
                "down" -> android.R.id.accessibilityActionScrollDown
                "left" -> android.R.id.accessibilityActionScrollLeft
                "right" -> android.R.id.accessibilityActionScrollRight
                else -> fail("BAD_REQUEST", "方向应为 up/down/left/right")
            }
            // 有的列表只给老的前进/后退动作：先挑一个声明过的，做完的滚动绝不重试
            val supported = node.actionList.map { it.id }.toSet()
            val legacyAction = when (direction) {
                "down" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                "up" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> null // 从右往左排版时「前进」不一定是右
            }
            val action = when {
                directionalAction in supported -> directionalAction
                legacyAction != null && legacyAction in supported -> legacyAction
                else -> fail("SCROLL_LIMIT", "控件未提供该方向的滚动动作")
            }
            if (!node.performAction(action)) fail("SCROLL_LIMIT", "不能继续滚动或控件不支持该方向")
        } finally { @Suppress("DEPRECATION") node.recycle() }
    }

    fun navigate(command: String) {
        val action = when (command) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> fail("BAD_REQUEST", "未知导航动作")
        }
        if (!service.performGlobalAction(action)) fail("ACTION_FAILED", "系统拒绝导航")
    }

    private fun launchIntent(target: String): Intent {
        val pm = service.packageManager
        return if (target.startsWith("https://") || target.startsWith("http://"))
            Intent(Intent.ACTION_VIEW, target.toUri())
        else if (target.contains('/')) {
            val component = android.content.ComponentName.unflattenFromString(target) ?: fail("BAD_REQUEST", "无效的应用组件")
            Intent().setComponent(component)
        } else {
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val all = pm.queryIntentActivities(query, 0)
            val matched = all.filter {
                it.activityInfo.packageName == target || it.loadLabel(pm).toString().contains(target, ignoreCase = true)
            }.distinctBy { it.activityInfo.packageName }
            // 名字完全一样的只有一个就用它：「微信」不该和「企业微信」算歧义
            val candidates = matched.filter { it.activityInfo.packageName == target || it.loadLabel(pm).toString().equals(target, ignoreCase = true) }
                .takeIf { it.size == 1 } ?: matched
            // 系统语言是英文时启动器里叫英文名（微信 = Weixin）：按中文名找不到再查对照表
            val alias = if (candidates.isEmpty()) BUILTIN_ALIASES[target]?.let { pkg -> all.firstOrNull { it.activityInfo.packageName == pkg } } else null
            if (candidates.isEmpty() && alias == null) fail("TARGET_NOT_FOUND", "未找到应用")
            if (alias == null && candidates.size > 1) fail("AMBIGUOUS_TARGET", candidates.joinToString { "${it.loadLabel(pm)} (${it.activityInfo.packageName})" })
            val info = (alias ?: candidates.single()).activityInfo
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(info.packageName, info.name)
        }
    }

    fun open(target: String): String {
        val pm = service.packageManager
        val intent = launchIntent(target)
        val expected = intent.component?.packageName ?: intent.resolveActivity(pm)?.packageName.orEmpty()
        try { service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { fail("ACTION_FAILED", "应用启动失败") }
        return expected
    }

    data class Settle(val settled: Boolean, val scan: Scan?)
    suspend fun settled(check: () -> Unit): Settle {
        var prev: Scan? = null
        var last: Scan? = null
        repeat(12) {
            check()
            last = runCatching { scan() }.getOrNull()
            val now = last; val before = prev
            if (now != null && before != null && sameScreen(before, now)) return Settle(true, now)
            prev = now
            delay(150)
        }
        return Settle(false, last)
    }

    private companion object {
        /** 桌面时钟小部件这类每秒变化的时间（12:50:11）不算界面变化，否则快照永远过期；只到分钟的照常比较。 */
        val SECONDS_CLOCK = Regex("\\b\\d{1,2}:\\d{2}:\\d{2}\\b")
        const val MOVE_TOLERANCE = 64
        /** 常用 App 的中文名（系统语言是英文时启动器里显示英文名）。只在按名字找不到时用，且要装了才算。 */
        val BUILTIN_ALIASES = mapOf(
            "微信" to "com.tencent.mm", "企业微信" to "com.tencent.wework", "QQ" to "com.tencent.mobileqq", "支付宝" to "com.eg.android.AlipayGphone",
            "淘宝" to "com.taobao.taobao", "天猫" to "com.tmall.wireless", "闲鱼" to "com.taobao.idlefish", "京东" to "com.jingdong.app.mall",
            "拼多多" to "com.xunmeng.pinduoduo", "美团" to "com.sankuai.meituan", "大众点评" to "com.dianping.v1", "饿了么" to "me.ele",
            "小红书" to "com.xingin.xhs", "抖音" to "com.ss.android.ugc.aweme", "快手" to "com.smile.gifmaker", "微博" to "com.sina.weibo",
            "知乎" to "com.zhihu.android", "哔哩哔哩" to "tv.danmaku.bili", "B站" to "tv.danmaku.bili", "高德地图" to "com.autonavi.minimap",
            "百度地图" to "com.baidu.BaiduMap", "滴滴" to "com.sdu.didi.psnger", "滴滴出行" to "com.sdu.didi.psnger", "12306" to "com.MobileTicket",
            "网易云音乐" to "com.netease.cloudmusic", "QQ音乐" to "com.tencent.qqmusic", "BOSS直聘" to "com.hpbr.bosszhipin", "脉脉" to "com.taou.maimai",
            "唯品会" to "com.achievo.vipshop", "盒马" to "com.wudaokou.hippo", "腾讯会议" to "com.tencent.wemeet.app", "QQ邮箱" to "com.tencent.androidqqmail",
            "设置" to "com.android.settings", "Chrome" to "com.android.chrome",
        )
    }
}

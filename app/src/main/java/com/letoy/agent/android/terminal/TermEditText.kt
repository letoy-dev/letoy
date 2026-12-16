package com.letoy.agent.android.terminal

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText

/**
 * 隐形 IME 载体（Termux 口径）：文本永不落框——commitText 直进 PTY，退格转
 * DEL，框恒空，PTY 命令行（含 ↑ 历史、Ctrl-C 清行）与 IME 状态永不错位。
 * 拼音组合期间文本暂存框内由 IME 自己增删，commit/finish 时才整段上屏。
 * BasicTextField 方案（onValueChange 对账）的教训：软键盘在缓冲空时退格既不
 * 回调也不发 keyevent，靠 IME 文本状态推断删除不可靠，故换成直拦 InputConnection。
 */
class TermEditText(context: Context) : EditText(context) {
    var onText: ((String) -> Unit)? = null
    var onDel: (() -> Unit)? = null
    /** DECCKM（终端 ?1）：开启时硬件方向/HOME/END 键发 ESC O 系（vim/less 期待）。 */
    var appCursorKeys = false
    private var composing = 0 // 拼音组合区长度（暂存框内，未上屏）

    init {
        // 不能设 TYPE_TEXT_VARIATION_VISIBLE_PASSWORD：多数中文输入法会据此锁定英文键盘并禁用拼音候选
        setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        textSize = 1f
        setTextColor(android.graphics.Color.TRANSPARENT)
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        isCursorVisible = false
        isLongClickable = false // 不抢外层终端行的长按复制
    }

    /** 组合区落定上屏（finishComposingText 用：拼音按原文进 PTY）。 */
    private fun flushComposing() {
        if (composing <= 0) return
        composing = 0
        val pending = text?.toString().orEmpty()
        setText("")
        if (pending.isNotEmpty()) send(pending)
    }

    /** 丢弃组合区不上屏（commitText 用）。 */
    private fun dropComposing() {
        if (composing <= 0) return
        composing = 0
        setText("")
    }

    private fun send(t: CharSequence) = onText?.invoke(t.toString().replace('\n', '\r'))

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(ic, true) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                // 选候选是「替换」语义——IME 已用汉字顶掉组合区里的拼音，
                // 框里的暂存拼音不该发（原来先 flushComposing 把拼音也发出去，
                // 终端收到 "ni你"）。清掉暂存，只发最终提交文本。
                dropComposing()
                send(text) // 不落框：框恒空，退格才与命令行对齐
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                composing = text.length // 拼音暂存框内，由 IME 增删
                return super.setComposingText(text, newCursorPosition)
            }

            override fun finishComposingText(): Boolean {
                val r = super.finishComposingText()
                flushComposing() // 点功能键/失焦等触发：拼音按原文上屏
                return r
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (composing > 0) {
                    val r = super.deleteSurroundingText(beforeLength, afterLength)
                    // 组合区被退格删空后同步清零 composing，否则后续普通退格永远不再发往 PTY
                    composing = (text?.length ?: 0).coerceAtMost((composing - beforeLength).coerceAtLeast(0))
                    return r
                }
                repeat(beforeLength.coerceAtLeast(0)) { onDel?.invoke() }
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (composing > 0) {
                    val r = super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                    composing = (text?.length ?: 0).coerceAtMost((composing - beforeLength).coerceAtLeast(0))
                    return r
                }
                repeat(beforeLength.coerceAtLeast(0)) { onDel?.invoke() }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        if (composing <= 0) {
                            onDel?.invoke()
                            return true
                        }
                        // 拼音组合态转发给父类删除组合字符，并同步刷新剩余长度
                        val r = super.sendKeyEvent(event)
                        composing = text?.length ?: 0
                        return r
                    }
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        flushComposing(); send("\r"); return true
                    }
                    KeyEvent.KEYCODE_TAB -> { send("\t"); return true }
                }
                return super.sendKeyEvent(event)
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                flushComposing(); send("\r") // imeOptions 回车（actionGo/done 等）
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // 系统键（返回/音量/静音/相机/菜单…）放行：原来末尾一律 return true，
        // 终端获焦时返回键退不出页面、音量键调不了音量
        if (event?.isSystem == true) return super.onKeyDown(keyCode, event)
        when (keyCode) { // 硬件键盘（蓝牙/adb keyevent）不经 IME 直达；补全
            KeyEvent.KEYCODE_DEL -> { onDel?.invoke(); return true }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                flushComposing(); send("\r"); return true
            }
            KeyEvent.KEYCODE_TAB -> { send("\t"); return true }
            KeyEvent.KEYCODE_ESCAPE -> { send("\u001b"); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { send(if (appCursorKeys) "\u001bOA" else "\u001b[A"); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { send(if (appCursorKeys) "\u001bOB" else "\u001b[B"); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { send(if (appCursorKeys) "\u001bOD" else "\u001b[D"); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { send(if (appCursorKeys) "\u001bOC" else "\u001b[C"); return true }
            KeyEvent.KEYCODE_MOVE_HOME -> { send(if (appCursorKeys) "\u001bOH" else "\u001b[H"); return true }
            KeyEvent.KEYCODE_MOVE_END -> { send(if (appCursorKeys) "\u001bOF" else "\u001b[F"); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { send("\u001b[5~"); return true }
            KeyEvent.KEYCODE_PAGE_DOWN -> { send("\u001b[6~"); return true }
        }
        val c = event?.unicodeChar ?: 0
        when {
            // Ctrl 组合：多数 KeyCharacterMap 已把 Ctrl+字母折成控制码（0x01..0x1A），
            // 没折的手动折；其它 Ctrl 组合无标准映射，吞掉
            event?.isCtrlPressed == true -> when {
                c in 0x01..0x1A -> send(c.toChar().toString())
                c >= 0x20 -> Character.toChars(c).firstOrNull()?.lowercaseChar()
                    ?.takeIf { it in 'a'..'z' }?.let { send((it - 'a' + 1).toChar().toString()) }
            }
            // unicodeChar 已带 Shift 效果（大写/符号），不用 hasNoModifiers 卡；
            // Alt 加 ESC 前缀（xterm meta 语义）
            c >= 0x20 -> {
                if (event?.isAltPressed == true) send("\u001b")
                send(String(Character.toChars(c)))
            }
            // 其余（IME 杂音等）吞掉，不给默认行为留落框机会
        }
        return true
    }
}

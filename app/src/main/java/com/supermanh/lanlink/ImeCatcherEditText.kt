package com.supermanh.lanlink

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * Bộ bắt bàn phím ảo Android hỗ trợ gõ tiếng Việt (Telex/VNI Gboard, Samsung Keyboard),
 * Emoji, vuốt chữ, xóa lùi (Backspace) và Enter theo thời gian thực sang PC.
 */
class ImeCatcherEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatEditText(context, attrs) {

    companion object {
        private const val SENTINEL = "\u200B\u200B"
    }

    var onSendText: ((String) -> Unit)? = null
    var onSendVk: ((Int) -> Unit)? = null

    private var internalEdit = false
    private var synced = ""

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isSingleLine = false
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        resetBuffer()

        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (internalEdit || s == null) return
                val cur = s.toString()
                if (!cur.startsWith(SENTINEL)) {
                    // Người dùng vừa bấm Backspace xóa lùi khi đầu dòng đang trống
                    val delCount = (SENTINEL.length - cur.takeWhile { it == '\u200B' }.length).coerceAtLeast(1)
                    if (synced.isNotEmpty()) {
                        for (i in 0 until synced.length) onSendVk?.invoke(0x08)
                        synced = ""
                    } else {
                        repeat(delCount) { onSendVk?.invoke(0x08) }
                    }
                    val tail = cur.replace("\u200B", "")
                    resetBuffer()
                    if (tail.isNotEmpty()) {
                        handleTail(tail)
                    }
                    return
                }
                val body = cur.substring(SENTINEL.length)
                if (body.contains('\n')) {
                    val parts = body.split('\n')
                    for (i in parts.indices) {
                        syncDiff(parts[i])
                        if (i < parts.lastIndex) {
                            onSendVk?.invoke(0x0D)
                            synced = ""
                        }
                    }
                    val lastPart = parts.last()
                    if (lastPart.isEmpty()) {
                        resetBuffer()
                    } else {
                        internalEdit = true
                        setText(SENTINEL + lastPart)
                        setSelection(text?.length ?: SENTINEL.length)
                        internalEdit = false
                    }
                    return
                }
                syncDiff(body)
                // Khi gõ dấu cách xong và bộ đệm đã dài, dọn gọn để nhẹ bộ nhớ mà không ngắt từ tiếng Việt đang gõ
                if (body.length > 64 && body.endsWith(' ')) {
                    resetBuffer()
                }
            }
        })
    }

    private fun handleTail(tail: String) {
        onSendText?.invoke(tail)
    }

    private fun syncDiff(newBody: String) {
        if (newBody == synced) return
        var cp = 0
        val minLen = minOf(synced.length, newBody.length)
        while (cp < minLen && synced[cp] == newBody[cp]) {
            cp++
        }
        val backspaces = synced.length - cp
        for (i in 0 until backspaces) {
            onSendVk?.invoke(0x08)
        }
        val added = newBody.substring(cp)
        if (added.isNotEmpty()) {
            onSendText?.invoke(added)
        }
        synced = newBody
    }

    fun resetBuffer() {
        internalEdit = true
        synced = ""
        setText(SENTINEL)
        setSelection(SENTINEL.length)
        internalEdit = false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                if (synced.isEmpty()) {
                    onSendVk?.invoke(0x08)
                    resetBuffer()
                    return true
                }
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                onSendVk?.invoke(0x0D)
                resetBuffer()
                return true
            }
            KeyEvent.KEYCODE_ESCAPE -> {
                onSendVk?.invoke(0x1B)
                return true
            }
            KeyEvent.KEYCODE_TAB -> {
                onSendVk?.invoke(0x09)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> { onSendVk?.invoke(0x25); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { onSendVk?.invoke(0x26); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { onSendVk?.invoke(0x27); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { onSendVk?.invoke(0x28); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (synced.isEmpty() && beforeLength > 0 && afterLength == 0) {
                    repeat(beforeLength) { onSendVk?.invoke(0x08) }
                    resetBuffer()
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }
        }
    }
}

package com.supermanh.lanlink

import android.util.SparseIntArray
import android.view.InputDevice
import android.view.KeyEvent

/**
 * Bảng ánh xạ đầy đủ bàn phím vật lý gắn ngoài (USB / Bluetooth / Bao da phím máy tính bảng)
 * sang mã phím Windows Virtual-Key (VK_*) với độ trễ 0ms.
 */
object HwKeyMap {
    private val map = SparseIntArray(140)

    init {
        // Chữ cái A..Z -> 0x41..0x5A
        for (i in 0..25) {
            map.put(KeyEvent.KEYCODE_A + i, 0x41 + i)
        }
        // Hàng số 0..9 -> 0x30..0x39
        for (i in 0..9) {
            map.put(KeyEvent.KEYCODE_0 + i, 0x30 + i)
            map.put(KeyEvent.KEYCODE_NUMPAD_0 + i, 0x60 + i)
        }
        // Hàng F1..F12 -> 0x70..0x7B
        for (i in 0..11) {
            map.put(KeyEvent.KEYCODE_F1 + i, 0x70 + i)
        }

        // Phím điều khiển & biên tập
        map.put(KeyEvent.KEYCODE_ESCAPE, 0x1B)
        map.put(KeyEvent.KEYCODE_TAB, 0x09)
        map.put(KeyEvent.KEYCODE_CAPS_LOCK, 0x14)
        map.put(KeyEvent.KEYCODE_SHIFT_LEFT, 0xA0)
        map.put(KeyEvent.KEYCODE_SHIFT_RIGHT, 0xA1)
        map.put(KeyEvent.KEYCODE_CTRL_LEFT, 0xA2)
        map.put(KeyEvent.KEYCODE_CTRL_RIGHT, 0xA3)
        map.put(KeyEvent.KEYCODE_ALT_LEFT, 0xA4)
        map.put(KeyEvent.KEYCODE_ALT_RIGHT, 0xA5)
        map.put(KeyEvent.KEYCODE_META_LEFT, 0x5B)   // Phím Windows / Command / Search trên phím rời
        map.put(KeyEvent.KEYCODE_META_RIGHT, 0x5C)
        map.put(KeyEvent.KEYCODE_MENU, 0x5D)        // Phím chuột phải trên bàn phím
        map.put(KeyEvent.KEYCODE_SPACE, 0x20)
        map.put(KeyEvent.KEYCODE_ENTER, 0x0D)
        map.put(KeyEvent.KEYCODE_NUMPAD_ENTER, 0x0D)
        map.put(KeyEvent.KEYCODE_DEL, 0x08)         // Backspace
        map.put(KeyEvent.KEYCODE_FORWARD_DEL, 0x2E) // Delete
        map.put(KeyEvent.KEYCODE_INSERT, 0x2D)
        map.put(KeyEvent.KEYCODE_HOME, 0x24)
        map.put(KeyEvent.KEYCODE_MOVE_HOME, 0x24)
        map.put(KeyEvent.KEYCODE_END, 0x23)
        map.put(KeyEvent.KEYCODE_MOVE_END, 0x23)
        map.put(KeyEvent.KEYCODE_PAGE_UP, 0x21)
        map.put(KeyEvent.KEYCODE_PAGE_DOWN, 0x22)

        // Mũi tên điều hướng
        map.put(KeyEvent.KEYCODE_DPAD_LEFT, 0x25)
        map.put(KeyEvent.KEYCODE_DPAD_UP, 0x26)
        map.put(KeyEvent.KEYCODE_DPAD_RIGHT, 0x27)
        map.put(KeyEvent.KEYCODE_DPAD_DOWN, 0x28)

        // Cụm Numpad & hệ thống
        map.put(KeyEvent.KEYCODE_NUM_LOCK, 0x90)
        map.put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 0x6F)
        map.put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 0x6A)
        map.put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 0x6D)
        map.put(KeyEvent.KEYCODE_NUMPAD_ADD, 0x6B)
        map.put(KeyEvent.KEYCODE_NUMPAD_DOT, 0x6E)
        map.put(KeyEvent.KEYCODE_SYSRQ, 0x2C)       // PrintScreen
        map.put(KeyEvent.KEYCODE_SCROLL_LOCK, 0x91)
        map.put(KeyEvent.KEYCODE_BREAK, 0x13)       // Pause/Break

        // Dấu câu & ký hiệu chuẩn bàn phím PC ANSI
        map.put(KeyEvent.KEYCODE_GRAVE, 0xC0)          // ` ~
        map.put(KeyEvent.KEYCODE_MINUS, 0xBD)          // - _
        map.put(KeyEvent.KEYCODE_EQUALS, 0xBB)         // = +
        map.put(KeyEvent.KEYCODE_LEFT_BRACKET, 0xDB)   // [ {
        map.put(KeyEvent.KEYCODE_RIGHT_BRACKET, 0xDD)  // ] }
        map.put(KeyEvent.KEYCODE_BACKSLASH, 0xDC)      // \ |
        map.put(KeyEvent.KEYCODE_SEMICOLON, 0xBA)      // ; :
        map.put(KeyEvent.KEYCODE_APOSTROPHE, 0xDE)     // ' "
        map.put(KeyEvent.KEYCODE_COMMA, 0xBC)          // , <
        map.put(KeyEvent.KEYCODE_PERIOD, 0xBE)         // . >
        map.put(KeyEvent.KEYCODE_SLASH, 0xBF)          // / ?
    }

    fun isHardwareKey(ev: KeyEvent): Boolean {
        if ((ev.flags and KeyEvent.FLAG_SOFT_KEYBOARD) != 0) return false
        if (ev.deviceId <= 0) return false
        val src = ev.source
        return (src and InputDevice.SOURCE_KEYBOARD) != 0 || (src and InputDevice.SOURCE_DPAD) != 0
    }

    fun toWindowsVk(keyCode: Int): Int {
        return map.get(keyCode, 0)
    }
}

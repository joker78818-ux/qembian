package org.qembian.phonen70

import android.view.KeyEvent

/** One key of the N70's keypad: what the drawn key says, the QEMU key code name it sends (the
 *  names nokia6630_keys.h's RM84_KEYS uses, as QMP/input-send-event spells them: every literal
 *  here is checked against that header by tests/androidn70_app_test.py), its width in drawing
 *  units, and how SoftKeyController treats it. */
enum class KeyKind { NORMAL, MODIFIER, CAPS }

data class SoftKey(val label: String, val qcode: String, val weight: Float = 1f, val kind: KeyKind = KeyKind.NORMAL)

/** The N70 keypad and joystick, as the desktop window draws it (eka1/tools/ngage_phone.py's
 *  RM84_BUTTONS = the 6630's BB5 rows plus the N70's two extra matrix keys): softkeys and Menu
 *  (F5), Call/End, the joystick with Select, C (clear) and Edit (pencil, F6), the digit rows
 *  (* = kp_multiply, # = f8), and the extra row — Camera (F10, 0xE3 [V run: opens the viewfinder])
 *  and the two unidentified keys 0xBA/0xAA (F11/F9 [I which physical keys]). */
val KEY_ROWS: List<List<SoftKey>> = listOf(
    listOf(
        SoftKey("Left soft", qcode = "f1"), SoftKey("Menu", qcode = "f5"),
        SoftKey("Right soft", qcode = "f2"),
    ),
    listOf(
        SoftKey("Call", qcode = "f3"), SoftKey("▲", qcode = "up"), SoftKey("End", qcode = "f4"),
    ),
    listOf(
        SoftKey("◀", qcode = "left"), SoftKey("Select", qcode = "ret"), SoftKey("▶", qcode = "right"),
    ),
    listOf(
        SoftKey("C", qcode = "backspace"), SoftKey("▼", qcode = "down"), SoftKey("Edit", qcode = "f6"),
    ),
    listOf(
        SoftKey("1", qcode = "1"), SoftKey("2 (abc)", qcode = "2"), SoftKey("3 (def)", qcode = "3"),
    ),
    listOf(
        SoftKey("4 (ghi)", qcode = "4"), SoftKey("5 (jkl)", qcode = "5"), SoftKey("6 (mno)", qcode = "6"),
    ),
    listOf(
        SoftKey("7 (pqrs)", qcode = "7"), SoftKey("8 (tuv)", qcode = "8"), SoftKey("9 (wxyz)", qcode = "9"),
    ),
    listOf(
        SoftKey("*", qcode = "kp_multiply"), SoftKey("0", qcode = "0"), SoftKey("#", qcode = "f8"),
    ),
    listOf(
        SoftKey("Camera", qcode = "f10"), SoftKey("Key BA", qcode = "f11"), SoftKey("Key AA", qcode = "f9"),
    ),
)

/** Turns drawn-key press/release into the key events to send. The N70 keypad has no modifier
 *  keys; the latch/pulse behaviour is kept from the 9210 app's controller (a tap on a MODIFIER
 *  key holds it until the next ordinary key, CAPS pulses) so the two apps share the shape.
 *  [emit] sends one key event. */
class SoftKeyController(private val emit: (String, Boolean) -> Unit) {
    private val latched = mutableSetOf<String>()

    fun press(key: SoftKey) {
        when (key.kind) {
            KeyKind.CAPS -> {
                emit(key.qcode, true)
                emit(key.qcode, false)
            }
            KeyKind.MODIFIER -> if (latched.remove(key.qcode)) {
                emit(key.qcode, false)
            } else {
                latched.add(key.qcode)
                emit(key.qcode, true)
            }
            KeyKind.NORMAL -> emit(key.qcode, true)
        }
    }

    fun release(key: SoftKey) {
        if (key.kind != KeyKind.NORMAL) return
        emit(key.qcode, false)
        for (m in latched.toList()) {
            latched.remove(m)
            emit(m, false)
        }
    }

    /** Modifier keys a latch currently holds down (the keyboard view paints them pressed). */
    fun isLatched(qcode: String) = qcode in latched
}

/** A hardware (USB/Bluetooth) keyboard key to the QEMU key code name the N70's table uses
 *  (nokia6630_keys.h RM84_KEYS), or null when the key is not the N70's (volume, back, F12):
 *  the desktop window's RM84_KEYS host map (eka1/tools/ngage_phone.py) — digits and numpad
 *  digits, F1-F11, arrows/Enter joystick, Esc = End, * and # by their Android key codes.
 *  Key auto-repeat is the caller's concern (MainActivity forwards only the first down). */
object KeyMap {
    fun androidKeyToQcode(keyCode: Int): String? = when (keyCode) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
            ('0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)).toString()
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F11 ->
            "f${keyCode - KeyEvent.KEYCODE_F1 + 1}"
        KeyEvent.KEYCODE_DPAD_UP -> "up"
        KeyEvent.KEYCODE_DPAD_DOWN -> "down"
        KeyEvent.KEYCODE_DPAD_LEFT -> "left"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "ret"
        KeyEvent.KEYCODE_NUMPAD_ENTER -> "kp_enter"
        KeyEvent.KEYCODE_DEL -> "backspace"
        KeyEvent.KEYCODE_ESCAPE -> "esc"
        KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> "kp_multiply"
        KeyEvent.KEYCODE_POUND, KeyEvent.KEYCODE_NUMPAD_DIVIDE -> "f8"
        else -> null
    }
}

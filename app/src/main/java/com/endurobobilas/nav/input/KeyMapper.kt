package com.endurobobilas.nav.input

import android.content.SharedPreferences
import android.view.KeyEvent

enum class KeyAction(val label: String, val repeatable: Boolean) {
    TRIP_PLUS("Trip +", true),
    TRIP_MINUS("Trip −", true),
    RESET_TRIP1("Reset trip", false),
    ZOOM_IN("Zoom in", false),
    ZOOM_OUT("Zoom out", false),
    RECENTER("Center on me", false),
    TOGGLE_HEADING("North-up / heading-up", false),
    TOGGLE_NIGHT("Day / night", false),
}

/**
 * Maps hardware key codes (Bluetooth handlebar remotes act as keyboards or
 * media buttons) to app actions. The user can re-learn any button.
 */
class KeyMapper(private val prefs: SharedPreferences) {

    private val map = HashMap<Int, KeyAction>()

    init { load() }

    fun actionFor(code: Int): KeyAction? = map[code]
    fun keysFor(a: KeyAction): List<Int> = map.filterValues { it == a }.keys.sorted()

    fun assign(code: Int, a: KeyAction) { map[code] = a; save() }
    fun clear(a: KeyAction) { map.entries.removeAll { it.value == a }; save() }
    fun resetDefaults() { map.clear(); map.putAll(DEFAULTS); save() }

    private fun load() {
        val s = prefs.getString("keymap", null)
        if (s == null) { map.putAll(DEFAULTS); return }
        for (e in s.split(',')) {
            val parts = e.split(':')
            if (parts.size != 2) continue
            val code = parts[0].toIntOrNull() ?: continue
            val a = runCatching { KeyAction.valueOf(parts[1]) }.getOrNull() ?: continue
            map[code] = a
        }
    }

    private fun save() {
        prefs.edit().putString("keymap", map.entries.joinToString(",") { "${it.key}:${it.value.name}" }).apply()
    }

    companion object {
        fun keyName(code: Int): String = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")

        val DEFAULTS = mapOf(
            KeyEvent.KEYCODE_VOLUME_UP to KeyAction.TRIP_PLUS,
            KeyEvent.KEYCODE_VOLUME_DOWN to KeyAction.TRIP_MINUS,
            KeyEvent.KEYCODE_DPAD_UP to KeyAction.TRIP_PLUS,
            KeyEvent.KEYCODE_DPAD_DOWN to KeyAction.TRIP_MINUS,
            KeyEvent.KEYCODE_DPAD_RIGHT to KeyAction.ZOOM_IN,
            KeyEvent.KEYCODE_DPAD_LEFT to KeyAction.ZOOM_OUT,
            KeyEvent.KEYCODE_DPAD_CENTER to KeyAction.RECENTER,
            KeyEvent.KEYCODE_ENTER to KeyAction.RECENTER,
            KeyEvent.KEYCODE_MEDIA_NEXT to KeyAction.ZOOM_IN,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS to KeyAction.ZOOM_OUT,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to KeyAction.RECENTER,
            KeyEvent.KEYCODE_PAGE_UP to KeyAction.ZOOM_IN,
            KeyEvent.KEYCODE_PAGE_DOWN to KeyAction.ZOOM_OUT,
        )
    }
}

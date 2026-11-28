package com.pingguard.app.data

import android.content.Context

/** Pengaturan pembatas trafik latar: sakelar + daftar game yang dikecualikan dari terowongan. */
class ShapingSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("shaping", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_ENABLED, value).apply() }

    /** Nama paket game; game ini tidak lewat terowongan, jadi lalu lintasnya tidak pernah dibatasi. */
    var games: Set<String>
        get() = HashSet(prefs.getStringSet(KEY_GAMES, emptySet()) ?: emptySet())
        set(value) { prefs.edit().putStringSet(KEY_GAMES, HashSet(value)).apply() }

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_GAMES = "games"
    }
}

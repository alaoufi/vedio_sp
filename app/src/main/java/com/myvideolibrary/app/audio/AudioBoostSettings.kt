package com.myvideolibrary.app.audio

import android.content.Context

/**
 * "Audio boost" preference for downloads. Stored in its own SharedPreferences
 * file (not the Room database), so adding it needs no schema change/migration.
 * Defaults to [BoostLevel.DEFAULT] (medium) — enabled out of the box.
 */
object AudioBoostSettings {
    private const val PREFS = "audio_boost"
    private const val KEY_LEVEL = "level"

    fun level(context: Context): BoostLevel =
        BoostLevel.fromId(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LEVEL, BoostLevel.DEFAULT.id)
        )

    fun setLevel(context: Context, level: BoostLevel) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LEVEL, level.id).apply()
    }
}

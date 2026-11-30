package com.starlit.vrun.xposed.config

import android.content.Context
import android.content.SharedPreferences

object ConfigKeys {
    const val PREFS = "vrun_xposed"
    const val ENABLED = "enabled"
    const val PACE = "paceSecPerKm"
    const val LOOP = "loop"
    const val ROUTE = "route"
    const val REV = "rev"
    const val PAUSED = "paused"
}

data class ModuleConfig(
    val enabled: Boolean = true,
    val paceSecPerKm: Int = 330,
    val loop: Boolean = true,
    val routeJson: String = "",
    val rev: Int = 0,
    val paused: Boolean = false,
)

class ConfigStore(private val prefs: SharedPreferences) {

    fun read(): ModuleConfig {
        val pace = prefs.getInt(ConfigKeys.PACE, DEFAULT_PACE).coerceIn(MIN_PACE, MAX_PACE)
        return ModuleConfig(
            enabled = prefs.getBoolean(ConfigKeys.ENABLED, true),
            paceSecPerKm = pace,
            loop = prefs.getBoolean(ConfigKeys.LOOP, true),
            routeJson = prefs.getString(ConfigKeys.ROUTE, "") ?: "",
            rev = prefs.getInt(ConfigKeys.REV, 0),
            paused = prefs.getBoolean(ConfigKeys.PAUSED, false),
        )
    }

    fun write(config: ModuleConfig) {
        prefs.edit()
            .putBoolean(ConfigKeys.ENABLED, config.enabled)
            .putInt(ConfigKeys.PACE, config.paceSecPerKm.coerceIn(MIN_PACE, MAX_PACE))
            .putBoolean(ConfigKeys.LOOP, config.loop)
            .putString(ConfigKeys.ROUTE, config.routeJson)
            .putInt(ConfigKeys.REV, config.rev)
            .putBoolean(ConfigKeys.PAUSED, config.paused)
            .commit()
    }

    companion object {
        const val DEFAULT_PACE = 330
        const val MIN_PACE = 120
        const val MAX_PACE = 900

        fun local(context: Context): ConfigStore =
            ConfigStore(context.getSharedPreferences(ConfigKeys.PREFS, Context.MODE_PRIVATE))
    }
}

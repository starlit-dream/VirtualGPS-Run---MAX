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

    /** 坐标模式：0=自动（地图点 GCJ-02 → WGS-84），1=原样，2=反向（WGS-84 → GCJ-02）。 */
    const val COORD_MODE = "coordMode"

    /** 可选的起点（首个路线点，WGS-84），路线为空时 hook 端就停在这里。 */
    const val ORIGIN_LAT = "originLat"
    const val ORIGIN_LNG = "originLng"
}

data class ModuleConfig(
    val enabled: Boolean = true,
    val paceSecPerKm: Int = 330,
    val loop: Boolean = true,
    val routeJson: String = "",
    val rev: Int = 0,
    val paused: Boolean = false,
    val originLat: Double? = null,
    val originLng: Double? = null,
    val coordMode: Int = 0,
) {
    /** 起点是否完整可用。 */
    val hasOrigin: Boolean get() = originLat != null && originLng != null
}

class ConfigStore(private val prefs: SharedPreferences) {

    fun read(): ModuleConfig {
        val pace = prefs.getInt(ConfigKeys.PACE, DEFAULT_PACE).coerceIn(MIN_PACE, MAX_PACE)
        // SharedPreferences 没有 double 类型：起点按 IEEE-754 原始位模式存成 long。
        // 缺省 0L 的位模式正好是 0.0，作为“没有配置起点”的哨兵，避免依赖 prefs.contains
        // （远程 prefs 实现有差异）；NaN 同样视为未设置。
        val rawOriginLat = readOrigin(ConfigKeys.ORIGIN_LAT)
        val rawOriginLng = readOrigin(ConfigKeys.ORIGIN_LNG)
        val hasOrigin = rawOriginLat != null && rawOriginLng != null
        return ModuleConfig(
            enabled = prefs.getBoolean(ConfigKeys.ENABLED, true),
            paceSecPerKm = pace,
            loop = prefs.getBoolean(ConfigKeys.LOOP, true),
            routeJson = prefs.getString(ConfigKeys.ROUTE, "") ?: "",
            rev = prefs.getInt(ConfigKeys.REV, 0),
            paused = prefs.getBoolean(ConfigKeys.PAUSED, false),
            originLat = if (hasOrigin) rawOriginLat else null,
            originLng = if (hasOrigin) rawOriginLng else null,
            coordMode = prefs.getInt(ConfigKeys.COORD_MODE, 0).coerceIn(0, 2),
        )
    }

    fun write(config: ModuleConfig) {
        val editor = prefs.edit()
            .putBoolean(ConfigKeys.ENABLED, config.enabled)
            .putInt(ConfigKeys.PACE, config.paceSecPerKm.coerceIn(MIN_PACE, MAX_PACE))
            .putBoolean(ConfigKeys.LOOP, config.loop)
            .putString(ConfigKeys.ROUTE, config.routeJson)
            .putInt(ConfigKeys.REV, config.rev)
            .putBoolean(ConfigKeys.PAUSED, config.paused)
            .putInt(ConfigKeys.COORD_MODE, config.coordMode.coerceIn(0, 2))
        val originLat = config.originLat
        val originLng = config.originLng
        if (originLat != null && originLng != null) {
            editor
                .putLong(ConfigKeys.ORIGIN_LAT, originLat.toRawBits())
                .putLong(ConfigKeys.ORIGIN_LNG, originLng.toRawBits())
        } else {
            editor
                .remove(ConfigKeys.ORIGIN_LAT)
                .remove(ConfigKeys.ORIGIN_LNG)
        }
        editor.commit()
    }

    /** 读回用 [Double.toRawBits] 写入的起点；未设置（0L / NaN）返回 null。 */
    private fun readOrigin(key: String): Double? {
        val bits = prefs.getLong(key, 0L)
        if (bits == 0L) return null
        val value = Double.fromBits(bits)
        return if (value.isNaN()) null else value
    }

    companion object {
        const val DEFAULT_PACE = 330
        const val MIN_PACE = 120
        const val MAX_PACE = 900

        /**
         * 在 LSPosed 激活环境下优先尝试 MODE_WORLD_READABLE，使 remote prefs 兜底通道
         * 也能读到前端最新写入；未激活或系统拒绝时安全回退到 MODE_PRIVATE。
         */
        @Suppress("DEPRECATION")
        fun openLocalPrefs(context: Context): SharedPreferences {
            val appCtx = context.applicationContext
            return try {
                appCtx.getSharedPreferences(ConfigKeys.PREFS, Context.MODE_WORLD_READABLE)
            } catch (_: SecurityException) {
                appCtx.getSharedPreferences(ConfigKeys.PREFS, Context.MODE_PRIVATE)
            }
        }

        fun local(context: Context): ConfigStore = ConfigStore(openLocalPrefs(context))
    }
}

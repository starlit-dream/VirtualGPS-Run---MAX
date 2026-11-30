package com.virtualrun.app.xposed

import android.content.Context
import android.util.Log
import com.starlit.vrun.xposed.config.ConfigKeys
import com.starlit.vrun.xposed.config.ConfigStore
import com.starlit.vrun.xposed.config.ModuleConfig
import org.json.JSONArray

/**
 * 前端写入 `SharedPreferences("vrun_xposed")`。
 *
 * 单 APK 化后，前端与 hook 端通过 libxposed `getRemotePreferences("vrun_xposed")`
 * 共享同一份 prefs；每次修改都递增 [ConfigKeys.REV]，hook 端据此感知变化。
 */
class XposedConfigWriter(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(ConfigKeys.PREFS, Context.MODE_PRIVATE)
    private val store = ConfigStore(prefs)

    fun read(): ModuleConfig = store.read()

    fun write(
        enabled: Boolean? = null,
        paceSecPerKm: Int? = null,
        loop: Boolean? = null,
        routeJson: String? = null,
        paused: Boolean? = null,
        originLat: Double? = null,
        originLng: Double? = null,
        coordMode: Int? = null,
    ): ModuleConfig {
        val current = store.read()
        val next = ModuleConfig(
            enabled = enabled ?: current.enabled,
            paceSecPerKm = paceSecPerKm ?: current.paceSecPerKm,
            loop = loop ?: current.loop,
            routeJson = routeJson ?: current.routeJson,
            rev = current.rev + 1,
            paused = paused ?: current.paused,
            originLat = originLat ?: current.originLat,
            originLng = originLng ?: current.originLng,
            coordMode = (coordMode ?: current.coordMode).coerceIn(0, 2),
        )
        store.write(next)
        logWrite(next)
        return next
    }

    /** 与 hook 端 `cfg src=... rev=N route=K` 直接对照，便于排查写入是否到达。 */
    private fun logWrite(config: ModuleConfig) {
        var count = -1
        var first = "-"
        try {
            val arr = JSONArray(config.routeJson)
            count = arr.length()
            if (count > 0) {
                val p = arr.getJSONObject(0)
                first = "${p.getDouble("lat")},${p.getDouble("lng")}"
            }
        } catch (_: Throwable) {
            count = -1
            first = "-"
        }
        Log.i(
            WRITE_TAG,
            "write rev=${config.rev} route=$count first=$first " +
                "paused=${config.paused} enabled=${config.enabled}",
        )
    }

    companion object {
        private const val WRITE_TAG = "VRunApp"
    }
}

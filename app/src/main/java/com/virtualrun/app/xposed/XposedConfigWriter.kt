package com.virtualrun.app.xposed

import android.content.Context
import com.starlit.vrun.xposed.config.ConfigKeys
import com.starlit.vrun.xposed.config.ConfigStore
import com.starlit.vrun.xposed.config.ModuleConfig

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
        )
        store.write(next)
        return next
    }
}

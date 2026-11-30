package com.starlit.vrun.xposed.config

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.virtualrun.app.xposedcfg.ConfigProvider
import org.json.JSONObject

/**
 * 配置来源抽象。目标进程里可能有两种通道：
 *
 * - [ProviderSource]：直接 `ContentResolver.call` 前端 App 的 [ConfigProvider]，拿到实时快照；
 * - [PrefsSource]：libxposed `getRemotePreferences("vrun_xposed")`，可能只是装载时的快照。
 *
 * `read()` 返回 `null` 表示“该通道当前不可用”，调用方（[LiveConfig]）据此降级。
 */
interface ConfigSource {
    /** 日志里用的通道名：`provider` / `prefs`。 */
    val name: String

    fun read(): ModuleConfig?
}

/** 兜底通道：libxposed 远程 prefs（原有行为）。 */
class PrefsSource(private val prefs: android.content.SharedPreferences?) : ConfigSource {

    override val name: String = "prefs"

    override fun read(): ModuleConfig? {
        val p = prefs ?: return null
        return try {
            ConfigStore(p).read()
        } catch (_: Throwable) {
            null
        }
    }
}

/** 主通道：跨进程调用前端 App 的 ContentProvider。 */
class ProviderSource private constructor() : ConfigSource {

    override val name: String = "provider"

    /** 目标进程启动早期可能还拿不到 Context，这里惰性解析并缓存成功的那一个。 */
    private var resolver: ContentResolver? = null

    override fun read(): ModuleConfig? {
        val contentResolver = resolver
            ?: AppContextResolver.resolve()?.contentResolver?.also { resolver = it }
            ?: return null
        val reply = contentResolver.call(URI, ConfigProvider.METHOD_SNAPSHOT, null, null) ?: return null
        val json = reply.getString(ConfigProvider.KEY_CONFIG) ?: return null
        return parse(json)
    }

    companion object {
        private val URI: Uri = Uri.parse("content://${ConfigProvider.AUTHORITY}")

        fun create(): ProviderSource = ProviderSource()

        /** 日志用：provider 的 authority（不含 scheme）。 */
        fun uriDescription(): String = ConfigProvider.AUTHORITY

        /** 把快照 JSON 还原成 [ModuleConfig]；缺少 rev 或解析失败返回 null（按“通道不可用”处理）。 */
        fun parse(json: String): ModuleConfig? {
            return try {
                val o = JSONObject(json)
                // 真实快照一定带 rev；没有就当快照有问题，不能让默认值覆盖掉既有配置。
                if (!o.has("rev")) return null
                val lat = if (o.has("originLat") && !o.isNull("originLat")) o.getDouble("originLat") else null
                val lng = if (o.has("originLng") && !o.isNull("originLng")) o.getDouble("originLng") else null
                val hasOrigin = lat != null && lng != null
                ModuleConfig(
                    enabled = o.optBoolean("enabled", true),
                    paceSecPerKm = o.optInt("paceSecPerKm", ConfigStore.DEFAULT_PACE)
                        .coerceIn(ConfigStore.MIN_PACE, ConfigStore.MAX_PACE),
                    loop = o.optBoolean("loop", true),
                    routeJson = o.optString("route", ""),
                    rev = o.optInt("rev", 0),
                    paused = o.optBoolean("paused", false),
                    originLat = if (hasOrigin) lat else null,
                    originLng = if (hasOrigin) lng else null,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

/**
 * 在目标进程里取一个能拿到 ContentResolver 的 Context。
 *
 * 优先 hook 所在的 Application；拿不到就退到 system context（能调用导出的 provider 即可，
 * 不需要它属于当前 uid）。两者都拿不到时 caller 只用 [PrefsSource]。
 */
object AppContextResolver {

    fun resolve(): Context? = currentApplication() ?: systemContext()

    private fun currentApplication(): Context? {
        return try {
            Class.forName("android.app.AndroidAppHelper")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    private fun systemContext(): Context? {
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val current = activityThread.getMethod("currentActivityThread").invoke(null)
                ?: return null
            val method = activityThread.getMethod("getSystemContext").apply { isAccessible = true }
            method.invoke(current) as? Context
        } catch (_: Throwable) {
            null
        }
    }
}

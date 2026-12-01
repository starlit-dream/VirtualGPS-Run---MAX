package com.starlit.vrun.xposed.config

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.util.Log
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
    @Volatile
    private var resolver: ContentResolver? = null

    /** 同一条失败原因只打一次日志，避免 10s 一次的静默重试刷屏；成功后再重置。 */
    private var lastFailure: String? = null

    @Synchronized
    override fun read(): ModuleConfig? {
        val contentResolver = resolver ?: resolveResolver() ?: return null
        // 不自己拼 callingPackage：系统会按当前进程的真实 uid/包名填写，
        // 只有用目标应用自己的 Context 时才能和调用者身份匹配。
        val reply = try {
            contentResolver.call(URI, ConfigProvider.METHOD_SNAPSHOT, null, null)
        } catch (t: Throwable) {
            // 可能这次拿到的是 system context（Application 还没创建），
            // 或者受 Android 11+ 包可见性限制找不到 authority：丢掉缓存以便下次重试。
            resolver = null
            val hint = if (t is IllegalArgumentException || t is SecurityException) {
                " (Android 11+ 包可见性可能拦截了外部 provider，已降级到 remote prefs)"
            } else {
                ""
            }
            logFailure("provider call$hint", t)
            return null
        } ?: run {
            resolver = null
            logFailure("provider call returned null", null)
            return null
        }
        lastFailure = null
        val json = reply.getString(ConfigProvider.KEY_CONFIG) ?: run {
            resolver = null
            logFailure("provider reply has no ${ConfigProvider.KEY_CONFIG}", null)
            return null
        }
        return parse(json)
    }

    private fun resolveResolver(): ContentResolver? {
        return try {
            AppContextResolver.resolve()?.contentResolver?.also { resolver = it }
        } catch (t: Throwable) {
            logFailure("resolve context", t)
            null
        }
    }

    private fun logFailure(stage: String, t: Throwable?) {
        val detail = if (t != null) {
            "${t.javaClass.name}: ${t.message}"
        } else {
            "no exception"
        }
        if (lastFailure == detail) return
        lastFailure = detail
        if (t != null) {
            Log.w(TAG, "$stage failed: $detail", t)
        } else {
            Log.w(TAG, "$stage failed: $detail")
        }
    }

    companion object {
        private const val TAG = "VgpsXposed"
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
                    coordMode = o.optInt(ConfigKeys.COORD_MODE, 0).coerceIn(0, 2),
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
 * 顺序很重要：ContentProvider 的 callingPackage / uid 由发起调用的 Context 所属进程决定。
 * 系统 context 的包名是 `android`，uid 也不是目标应用，会被 ActivityManager 以
 * “Given calling package android does not match caller's uid” 直接拒绝。因此：
 *
 * 1. Xposed/LSPosed 的 `android.app.AndroidAppHelper.currentApplication()`（目标应用自己的
 *    Application，包名/uid 天然匹配）；
 * 2. 反射 `ActivityThread.currentApplication()`；
 * 3. 最后才退到 `ActivityThread.getSystemContext()`；只有这一种情况下允许 provider 失败
 *    （system context 的调用者身份不正确）。
 */
object AppContextResolver {

    private const val TAG = "VgpsXposed"

    fun resolve(): Context? = appHelperApplication() ?: activityThreadApplication() ?: systemContext()

    /** 第 1 级：Xposed 框架注入的 AndroidAppHelper（SDK 里没有，只能反射）。 */
    private fun appHelperApplication(): Context? {
        return try {
            Class.forName("android.app.AndroidAppHelper")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    /** 第 2 级：直接问 ActivityThread 当前进程的 Application。 */
    private fun activityThreadApplication(): Context? {
        return try {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    /** 第 3 级：system context。它不属于目标应用，provider 调用可能因身份不匹配失败。 */
    private fun systemContext(): Context? {
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val current = activityThread.getMethod("currentActivityThread").invoke(null)
                ?: return null
            val method = activityThread.getMethod("getSystemContext").apply { isAccessible = true }
            method.invoke(current) as? Context
        } catch (t: Throwable) {
            Log.w(TAG, "get system context failed: ${t.javaClass.name}: ${t.message}", t)
            null
        }
    }
}

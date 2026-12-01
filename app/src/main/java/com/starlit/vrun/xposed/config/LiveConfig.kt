package com.starlit.vrun.xposed.config

import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import com.starlit.vrun.xposed.Diagnostics
import com.starlit.vrun.xposed.engine.GeoPoint
import com.starlit.vrun.xposed.engine.RouteEngine
import com.starlit.vrun.xposed.engine.RouteJson
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 前端 App 与 hook 进程之间的实时配置通道。
 *
 * 读配置有两条通道（见 [ConfigSource]）：
 *
 * 1. [ProviderSource]：直接 `ContentResolver.call` 前端 App 的
 *    `com.virtualrun.app.xposedcfg.ConfigProvider`，每次拿到的都是调用时刻的实时快照；
 * 2. [PrefsSource]：`getRemotePreferences("vrun_xposed")`，作为兜底。
 *
 * 异步非阻塞刷新：
 *
 * - 运行期 [refresh] 将跨进程 Binder 调用投递到独立守护线程异步执行，绝不阻塞目标 App 的
 *   定位或传感器回调线程；即使前端 App 被系统短暂冻结，目标 App 仍按内存中的路线引擎平滑推进；
 * - 只有 rev 或字段真正变化时才更新引擎：若路线和闭环模式未变（例如运行中调配速或暂停/恢复），
 *   则保留当前已跑距离无缝续跑，避免被瞬间拉回起点。
 */
class LiveConfig(
    private val prefs: SharedPreferences?,
) {
    companion object {
        private const val REFRESH_INTERVAL_NANOS = 500_000_000L
        private const val PROVIDER_CALL_INTERVAL_NANOS = 1_000_000_000L
        private const val PROVIDER_RETRY_INTERVAL_NANOS = 10_000_000_000L
        private const val CONFIG_SUMMARY_INTERVAL_MS = 5_000L
        private const val NO_ROUTE_WARN_INTERVAL_MS = 1_000L
        private const val TAG = "VgpsXposed"
    }

    private val lock = Any()

    private val prefsSource: ConfigSource = PrefsSource(prefs)
    private val providerSource: ConfigSource = ProviderSource.create()
    private val refreshInFlight = AtomicBoolean(false)
    private val refreshExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vgps-cfg-refresh").apply { isDaemon = true }
    }

    /** 当前实际生效的通道名（`provider` / `prefs`），只用于日志。 */
    private var sourceName: String = prefsSource.name
    private var providerUsable = true
    private var providerDowngradeLogged = false
    private var providerRetryAtNanos = 0L
    private var lastProviderCallAtNanos = Long.MIN_VALUE

    private var lastCheckedNanos = Long.MIN_VALUE
    private var lastRev = Int.MIN_VALUE
    private var config = ModuleConfig()

    /** 当前路线是否为空（没有路线时不做任何位移）。 */
    private var routeEmpty = true
    private var routePointCount = 0

    /** 没有路线时的固定起点；null 表示配置里也没有起点，按 0,0 处理。 */
    private var holdOrigin: GeoPoint? = null

    private var lastNoRouteWarnAtMs = Long.MIN_VALUE
    private var lastConfigSummaryAtMs = Long.MIN_VALUE
    private var routeEngine = buildEngine(config, SystemClock.elapsedRealtimeNanos(), 0.0)

    private var frozenPosition: GeoPoint? = null
    private var frozenHeadingDeg = 0.0
    private var lastDistanceM = 0.0

    init {
        Log.i(
            TAG,
            "config channels: provider=${ProviderSource.uriDescription()} + prefs=${ConfigKeys.PREFS}",
        )
        // 初始化阶段先同步读一次本地/远程 prefs 作为立即可用基线，再异步触发一次 provider 拉取。
        refreshFromPrefsOnly(SystemClock.elapsedRealtimeNanos())
        refresh()
        logConfigSummary()
    }

    /** 供日志诊断：当前配置的摘要。 */
    fun describe(): String {
        var c = ModuleConfig()
        var empty = true
        var origin: GeoPoint? = null
        var src = prefsSource.name
        var points = 0
        synchronized(lock) {
            c = config
            empty = routeEmpty
            origin = holdOrigin
            src = sourceName
            points = routePointCount
        }
        val first = try {
            val a = org.json.JSONArray(c.routeJson)
            if (a.length() > 0) {
                val o = a.getJSONObject(0)
                "${o.optDouble("lat")},${o.optDouble("lng")}"
            } else "-"
        } catch (_: Throwable) {
            "-"
        }
        val hold = if (empty) {
            origin?.let { "${it.lat},${it.lng}" } ?: "0.0,0.0(fallback)"
        } else {
            "-"
        }
        return "src=$src enabled=${c.enabled} pace=${c.paceSecPerKm} loop=${c.loop} " +
            "rev=${c.rev} paused=${c.paused} coord=${c.coordMode} route=$points first=$first hold=$hold"
    }

    fun isEnabled(): Boolean {
        refresh()
        return synchronized(lock) { config.enabled }
    }

    fun isPaused(): Boolean = synchronized(lock) { config.paused }

    fun paceSecPerKm(): Int = synchronized(lock) { config.paceSecPerKm }

    /** 当前是否有可用路线。没有路线时位置固定在起点，速度与步数都应为 0。 */
    fun hasRoute(): Boolean = synchronized(lock) { !routeEmpty }

    /**
     * 非阻塞轻量节流：最多每 500ms 触发一次后台线程刷新，绝不阻塞调用方的定位/传感器线程。
     */
    fun refresh() {
        val now = SystemClock.elapsedRealtimeNanos()
        synchronized(lock) {
            if (lastCheckedNanos != Long.MIN_VALUE &&
                now - lastCheckedNanos < REFRESH_INTERVAL_NANOS
            ) {
                return
            }
            lastCheckedNanos = now
        }
        if (!refreshInFlight.compareAndSet(false, true)) return
        try {
            refreshExecutor.execute {
                try {
                    performRefresh(SystemClock.elapsedRealtimeNanos())
                } catch (t: Throwable) {
                    Log.w(TAG, "async config refresh failed: ${t.message}")
                } finally {
                    refreshInFlight.set(false)
                }
            }
        } catch (_: Throwable) {
            refreshInFlight.set(false)
        }
    }

    private fun performRefresh(now: Long) {
        if (providerDue(now)) {
            val fromProvider = try {
                providerSource.read()
            } catch (t: Throwable) {
                markProviderDown(t.message ?: t.javaClass.simpleName)
                null
            }
            if (fromProvider != null) {
                synchronized(lock) { sourceName = providerSource.name }
                applyIfChanged(fromProvider, now)
                return
            }
            markProviderDown("read() returned null")
        } else if (synchronized(lock) { providerUsable }) {
            return
        }

        refreshFromPrefsOnly(now)
    }

    private fun refreshFromPrefsOnly(now: Long) {
        synchronized(lock) { sourceName = prefsSource.name }
        val rev = try {
            prefs?.getInt(ConfigKeys.REV, 0) ?: 0
        } catch (_: Throwable) {
            0
        }
        val appliedRev = synchronized(lock) { lastRev }
        if (rev == appliedRev) return
        if (appliedRev != Int.MIN_VALUE && rev < appliedRev) {
            Diagnostics.event("prefs-stale", "prefs rev=$rev < applied rev=$appliedRev，跳过过期快照")
            return
        }

        val fromPrefs = prefsSource.read() ?: ModuleConfig()
        applyIfChanged(fromPrefs, now)
    }

    /**
     * 合成当前位置/朝向/速度。paused 时位置停在最后一次非暂停状态的位置，速度恒为 0。
     * 路线为空时位置停在起点，速度恒为 0。
     */
    fun stateAt(elapsedNanos: Long): RouteEngine.RouteState {
        refresh()
        logConfigSummary()
        val (engine, cfg) = synchronized(lock) { routeEngine to config }
        warnIfNoRoute(cfg)
        val routeState = engine.stateAt(elapsedNanos)

        if (!cfg.paused) {
            synchronized(lock) {
                frozenPosition = routeState.position
                frozenHeadingDeg = routeState.headingDeg
                lastDistanceM = routeState.distanceM
            }
            return routeState
        }

        val (position, heading, dist) = synchronized(lock) {
            Triple(frozenPosition ?: routeState.position, frozenHeadingDeg, lastDistanceM)
        }
        return RouteEngine.RouteState(
            elapsedNanos = elapsedNanos,
            position = position,
            headingDeg = heading,
            speedMps = 0.0,
            lap = 0,
            distanceM = dist,
        )
    }

    /** 本轮是否该发起一次 provider 调用（正常 1s 一次，降级后 10s 静默重试）。 */
    private fun providerDue(nowNanos: Long): Boolean {
        var due = false
        synchronized(lock) {
            if (!providerUsable) {
                if (nowNanos - providerRetryAtNanos >= PROVIDER_RETRY_INTERVAL_NANOS) {
                    providerUsable = true
                    lastProviderCallAtNanos = nowNanos
                    due = true
                }
            } else if (lastProviderCallAtNanos == Long.MIN_VALUE ||
                nowNanos - lastProviderCallAtNanos >= PROVIDER_CALL_INTERVAL_NANOS
            ) {
                lastProviderCallAtNanos = nowNanos
                due = true
            }
        }
        return due
    }

    /** provider 不可用 → 标记降级；降级日志只打一次。 */
    private fun markProviderDown(reason: String) {
        var shouldLog = false
        synchronized(lock) {
            if (providerUsable) {
                providerUsable = false
                providerRetryAtNanos = SystemClock.elapsedRealtimeNanos()
                if (!providerDowngradeLogged) {
                    providerDowngradeLogged = true
                    shouldLog = true
                }
            }
        }
        if (shouldLog) {
            Log.w(TAG, "config provider 不可用（$reason），降级到 remote prefs，之后静默重试")
        }
    }

    /**
     * 配置变化才应用：
     * - 若路线和闭环标志没变（例如运行中调配速、暂停后恢复、切换开关），
     *   保留当前已跑距离无缝续跑，避免被瞬间拉回起点；
     * - 若路线或闭环标志变化，则从新路线起点（distance=0）重新开始。
     */
    private fun applyIfChanged(cfg: ModuleConfig, nowNanos: Long) {
        var changed = false
        synchronized(lock) {
            if (cfg == config) {
                lastRev = cfg.rev
                return
            }
            changed = true
            val prev = config
            val sameRoute = prev.routeJson == cfg.routeJson && prev.loop == cfg.loop
            val resumeDistance = if (sameRoute && !routeEmpty) {
                if (!prev.paused) {
                    routeEngine.stateAt(nowNanos).distanceM
                } else {
                    lastDistanceM
                }
            } else {
                0.0
            }
            if (!sameRoute) {
                frozenPosition = null
                frozenHeadingDeg = 0.0
            }
            lastDistanceM = resumeDistance
            lastRev = cfg.rev
            config = cfg
            routeEngine = buildEngine(cfg, nowNanos, resumeDistance)
        }
        if (changed) {
            logConfigSummary()
        }
    }

    /**
     * 配置摘要单独打一条（5 秒节流，走 `VgpsXposed` tag）：
     * `cfg src=provider rev=12 route=42 enabled=true ...`
     */
    private fun logConfigSummary() {
        val now = SystemClock.elapsedRealtime()
        val shouldLog = synchronized(lock) {
            if (lastConfigSummaryAtMs != Long.MIN_VALUE &&
                now - lastConfigSummaryAtMs < CONFIG_SUMMARY_INTERVAL_MS
            ) {
                false
            } else {
                lastConfigSummaryAtMs = now
                true
            }
        }
        if (!shouldLog) return

        var cfg = ModuleConfig()
        var points = 0
        var src = prefsSource.name
        var empty = true
        var origin: GeoPoint? = null
        synchronized(lock) {
            cfg = config
            points = routePointCount
            src = sourceName
            empty = routeEmpty
            origin = holdOrigin
        }
        val originText = if (empty) {
            origin?.let { "${it.lat},${it.lng}" } ?: "none"
        } else {
            "-"
        }
        Log.i(
            TAG,
            "cfg src=$src rev=${cfg.rev} route=$points enabled=${cfg.enabled} " +
                "pace=${cfg.paceSecPerKm} loop=${cfg.loop} paused=${cfg.paused} " +
                "coord=${cfg.coordMode} origin=$originText",
        )
    }

    /**
     * 启用状态下路线为空时，每秒最多一条 WARN：注入仍在跑，但位置不会移动。
     * 配置里也没有起点时额外说明按 0,0 兜底。
     */
    private fun warnIfNoRoute(cfg: ModuleConfig) {
        var origin: GeoPoint? = null
        var shouldLog = false
        synchronized(lock) {
            if (cfg.enabled && routeEmpty) {
                val now = SystemClock.elapsedRealtime()
                if (lastNoRouteWarnAtMs == Long.MIN_VALUE ||
                    now - lastNoRouteWarnAtMs >= NO_ROUTE_WARN_INTERVAL_MS
                ) {
                    lastNoRouteWarnAtMs = now
                    origin = holdOrigin
                    shouldLog = true
                }
            }
        }
        if (!shouldLog) return
        val hold = origin
        val message = if (hold != null) {
            "no route configured, holding at origin ${hold.lat},${hold.lng} — 没有路线，注入不会移动"
        } else {
            "no route configured, holding at origin 0.0,0.0 — 没有路线，注入已停用（配置里也没有起点）"
        }
        Log.w(TAG, message)
    }

    private fun buildEngine(
        cfg: ModuleConfig,
        startNanos: Long,
        initialDistanceM: Double,
    ): RouteEngine {
        val route = RouteJson.parse(cfg.routeJson)
        val origin = if (route.isEmpty() && cfg.hasOrigin) {
            GeoPoint(cfg.originLat!!, cfg.originLng!!)
        } else {
            null
        }
        routeEmpty = route.isEmpty()
        routePointCount = route.size
        holdOrigin = origin
        return RouteEngine(
            route = route,
            loop = cfg.loop,
            paceSecPerKm = cfg.paceSecPerKm,
            startNanos = startNanos,
            holdOrigin = origin,
            initialDistanceM = if (route.isEmpty()) 0.0 else initialDistanceM,
        )
    }
}

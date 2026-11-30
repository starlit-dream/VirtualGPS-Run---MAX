package com.starlit.vrun.xposed.config

import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import com.starlit.vrun.xposed.engine.GeoPoint
import com.starlit.vrun.xposed.engine.RouteEngine
import com.starlit.vrun.xposed.engine.RouteJson

/**
 * 前端 App 与 hook 进程之间的实时配置通道。
 *
 * 前端每次修改都会写入 SharedPreferences 并把 [ConfigKeys.REV] 加一。这里持有
 * `getRemotePreferences("vrun_xposed")` 返回的引用，并记住上次读到的 rev：
 *
 * - 每次 [stateAt]（位置与传感器合成）最多每 500ms 读一次 rev；
 * - 只有 rev 变化时才重新读全部字段并重建 [RouteEngine]；
 * - 重建时以当前 [SystemClock.elapsedRealtimeNanos] 为时间起点，避免把开机以来的
 *   elapsedRealtime 当成路线时间，也不会把路线时钟拨回 0；
 * - `paused=true` 时冻结位置与朝向，速度置 0；
 * - 路线为空时不移动：位置固定在起点（`originLat`/`originLng`，缺省 0,0），
 *   并且每秒最多打一条 WARN 提示用户"没有路线，注入不会移动"。
 */
class LiveConfig(
    private val prefs: SharedPreferences?,
) {
    companion object {
        private const val REFRESH_INTERVAL_NANOS = 500_000_000L
        private const val NO_ROUTE_WARN_INTERVAL_MS = 1_000L
        private const val TAG = "VgpsXposed"
    }

    private val lock = Any()

    private var lastCheckedNanos = Long.MIN_VALUE
    private var lastRev = Int.MIN_VALUE
    private var config = ModuleConfig()

    /** 当前路线是否为空（没有路线时不做任何位移）。 */
    private var routeEmpty = true

    /** 没有路线时的固定起点；null 表示配置里也没有起点，按 0,0 处理。 */
    private var holdOrigin: GeoPoint? = null

    private var lastNoRouteWarnAtMs = Long.MIN_VALUE
    private var routeEngine = buildEngine(config, SystemClock.elapsedRealtimeNanos())

    private var frozenPosition: GeoPoint? = null
    private var frozenHeadingDeg = 0.0

    init {
        refresh()
    }

    /** 供日志诊断：当前配置的摘要。 */
    fun describe(): String {
        var c = ModuleConfig()
        var empty = true
        var origin: GeoPoint? = null
        synchronized(lock) {
            c = config
            empty = routeEmpty
            origin = holdOrigin
        }
        val count = try {
            org.json.JSONArray(c.routeJson).length()
        } catch (_: Throwable) {
            0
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
        return "enabled=${c.enabled} pace=${c.paceSecPerKm} loop=${c.loop} rev=${c.rev} " +
            "paused=${c.paused} route=$count first=$first hold=$hold"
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
     * 轻量节流：最多每 500ms 读一次 rev（只读一个 int），rev 变化才读全量配置并重建引擎。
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

        val rev = try {
            prefs?.getInt(ConfigKeys.REV, 0) ?: 0
        } catch (_: Throwable) {
            0
        }

        synchronized(lock) {
            if (rev == lastRev) return
            lastRev = rev
            config = try {
                prefs?.let { ConfigStore(it).read() } ?: ModuleConfig()
            } catch (_: Throwable) {
                ModuleConfig()
            }
            routeEngine = buildEngine(config, SystemClock.elapsedRealtimeNanos())
        }
    }

    /**
     * 合成当前位置/朝向/速度。paused 时位置停在最后一次非暂停状态的位置，速度恒为 0。
     * 路线为空时位置停在起点，速度恒为 0。
     */
    fun stateAt(elapsedNanos: Long): RouteEngine.RouteState {
        refresh()
        val (engine, cfg) = synchronized(lock) { routeEngine to config }
        warnIfNoRoute(cfg)
        val routeState = engine.stateAt(elapsedNanos)

        if (!cfg.paused) {
            synchronized(lock) {
                frozenPosition = routeState.position
                frozenHeadingDeg = routeState.headingDeg
            }
            return routeState
        }

        val position = synchronized(lock) { frozenPosition } ?: routeState.position
        val heading = synchronized(lock) { frozenHeadingDeg }
        return RouteEngine.RouteState(
            elapsedNanos = elapsedNanos,
            position = position,
            headingDeg = heading,
            speedMps = 0.0,
            lap = 0,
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

    private fun buildEngine(cfg: ModuleConfig, startNanos: Long): RouteEngine {
        val route = RouteJson.parse(cfg.routeJson)
        val origin = if (route.isEmpty() && cfg.hasOrigin) {
            GeoPoint(cfg.originLat!!, cfg.originLng!!)
        } else {
            null
        }
        routeEmpty = route.isEmpty()
        holdOrigin = origin
        return RouteEngine(
            route = route,
            loop = cfg.loop,
            paceSecPerKm = cfg.paceSecPerKm,
            startNanos = startNanos,
            holdOrigin = origin,
        )
    }
}

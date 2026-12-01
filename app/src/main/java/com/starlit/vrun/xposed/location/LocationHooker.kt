package com.starlit.vrun.xposed.location

import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.starlit.vrun.xposed.Diagnostics
import com.starlit.vrun.xposed.config.LiveConfig
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.Executor
import java.util.function.Consumer

/**
 * 进程内 LocationManager hook。
 *
 * - getLastKnownLocation / getCurrentLocation：直接返回合成 Location（不调用原方法），
 *   覆盖全部同名重载，并按调用方传入的 Executor 派发异步回调；
 * - requestSingleUpdate 全部重载：拦截真实单次定位，异步回调合成 Location；
 * - requestLocationUpdates 全部重载：拦截注册，改由 [LocationFeeder] 周期性回调合成
 *   Location；PendingIntent 重载阻断真实注册；
 * - removeUpdates 全部重载：停止对应 listener 的 [LocationFeeder]，避免内存泄漏与幽灵回调；
 * - GNSS / NMEA / GPS 状态回调：启用时阻断真实硬件卫星状态与 NMEA 报文，防止泄漏真实经纬度；
 * - isProviderEnabled：gps/network/fused 恒返回 true。
 *
 * 配置由 [LiveConfig] 实时提供；`enabled=false` 时所有 hook 走原方法，且已启动的 feeder
 * 也会暂停推送合成位置。
 */
class LocationHooker(
    private val module: XposedModule,
    private val liveConfig: LiveConfig,
) {
    companion object {
        private const val TAG = "VgpsXposedLocation"
        private const val FEED_INTERVAL_MS = 1000L

        private val GNSS_BLOCKED_METHODS = setOf(
            "addNmeaListener",
            "registerGnssStatusCallback",
            "addGpsStatusListener",
            "registerGnssMeasurementsCallback",
            "registerGnssNavigationMessageCallback",
        )
    }

    private val locationFactory = LocationFactory(liveConfig)
    private val feeders = mutableListOf<LocationFeeder>()

    fun install() {
        val clazz = LocationManager::class.java
        hookGetLastKnown(clazz)
        hookGetCurrent(clazz)
        hookRequestSingleUpdate(clazz)
        hookRequestUpdates(clazz)
        hookRemoveUpdates(clazz)
        hookGnssAndNmea(clazz)
        hookIsProviderEnabled(clazz)
    }

    private fun hookGetLastKnown(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name != "getLastKnownLocation") continue
            val types = method.parameterTypes
            if (types.isEmpty() || types[0] != String::class.java) continue
            module.hook(method).intercept { chain ->
                if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                Diagnostics.hit("getLastKnownLocation")
                val provider = chain.args.firstOrNull() as? String ?: LocationManager.GPS_PROVIDER
                locationFactory.mockLocation(provider, SystemClock.elapsedRealtimeNanos())
            }
            deoptimize(method)
        }
    }

    private fun hookGetCurrent(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name != "getCurrentLocation") continue
            val types = method.parameterTypes
            if (types.isEmpty() || types[0] != String::class.java) continue
            module.hook(method).intercept { chain ->
                if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                val args = chain.args
                val provider = args.firstOrNull() as? String ?: LocationManager.GPS_PROVIDER
                val executor = args.firstOrNull { it is Executor } as? Executor
                @Suppress("UNCHECKED_CAST")
                val consumer = args.lastOrNull() as? Consumer<Location>
                val loc = locationFactory.mockLocation(provider, SystemClock.elapsedRealtimeNanos())
                if (consumer != null) {
                    if (executor != null) {
                        executor.execute { consumer.accept(loc) }
                    } else {
                        consumer.accept(loc)
                    }
                }
                null
            }
            deoptimize(method)
        }
    }

    private fun hookRequestSingleUpdate(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name != "requestSingleUpdate") continue
            module.hook(method).intercept { chain ->
                if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                val args = chain.args
                val provider = (args.firstOrNull { it is String } as? String)
                    ?: LocationManager.GPS_PROVIDER
                val listener = args.firstOrNull { it is LocationListener } as? LocationListener
                val looper = args.firstOrNull { it is Looper } as? Looper
                if (listener != null) {
                    Diagnostics.hit("requestSingleUpdate")
                    val handler = Handler(looper ?: Looper.getMainLooper())
                    handler.post {
                        try {
                            val loc = locationFactory.mockLocation(
                                provider,
                                SystemClock.elapsedRealtimeNanos(),
                            )
                            listener.onLocationChanged(loc)
                        } catch (t: Throwable) {
                            Log.w(TAG, "single update callback failed: ${t.message}")
                        }
                    }
                }
                // 阻断真实单次定位（含 PendingIntent 重载），避免泄漏真实坐标。
                null
            }
            deoptimize(method)
        }
    }

    private fun hookRequestUpdates(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name != "requestLocationUpdates") continue
            module.hook(method).intercept { chain ->
                if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                val args = chain.args
                val provider = extractProvider(args)
                val listener = args.firstOrNull { it is LocationListener } as? LocationListener
                val executor = args.firstOrNull { it is Executor } as? Executor
                val looper = args.firstOrNull { it is Looper } as? Looper

                if (listener != null) {
                    Diagnostics.hit("requestLocationUpdates")
                    try {
                        stopFeedersFor(listener)
                        val feeder = LocationFeeder(provider, listener, executor, looper)
                        synchronized(feeders) {
                            feeders += feeder
                        }
                        feeder.start()
                    } catch (t: Throwable) {
                        Log.w(TAG, "start location feeder failed: ${t.message}")
                    }
                }
                // 不调用原方法，避免泄漏真实位置。PendingIntent 重载同样阻断。
                null
            }
        }
    }

    private fun hookRemoveUpdates(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name != "removeUpdates") continue
            module.hook(method).intercept { chain ->
                val listener = chain.args.firstOrNull { it is LocationListener } as? LocationListener
                if (listener != null) {
                    stopFeedersFor(listener)
                }
                chain.proceed()
            }
            deoptimize(method)
        }
    }

    /** 阻断硬件 GNSS / NMEA / GPS 状态监听，避免 NMEA 报文或卫星状态泄漏真实位置。 */
    private fun hookGnssAndNmea(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name !in GNSS_BLOCKED_METHODS) continue
            val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                method.returnType == java.lang.Boolean::class.java
            try {
                module.hook(method).intercept { chain ->
                    if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                    Diagnostics.hit("block:${method.name}")
                    if (returnsBoolean) true else null
                }
                deoptimize(method)
            } catch (t: Throwable) {
                Log.w(TAG, "hook ${method.name} failed: ${t.message}")
            }
        }
    }

    private fun hookIsProviderEnabled(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name != "isProviderEnabled") continue
            val types = method.parameterTypes
            if (types.size != 1 || types[0] != String::class.java) continue
            module.hook(method).intercept { chain ->
                if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                val provider = chain.args.firstOrNull() as? String
                if (
                    provider == LocationManager.GPS_PROVIDER ||
                    provider == LocationManager.NETWORK_PROVIDER ||
                    provider == LocationManager.FUSED_PROVIDER
                ) {
                    true
                } else {
                    chain.proceed()
                }
            }
            deoptimize(method)
        }
    }

    private fun stopFeedersFor(listener: LocationListener) {
        val toStop = mutableListOf<LocationFeeder>()
        synchronized(feeders) {
            val iter = feeders.iterator()
            while (iter.hasNext()) {
                val f = iter.next()
                if (f.listener === listener) {
                    toStop += f
                    iter.remove()
                }
            }
        }
        toStop.forEach { it.stop() }
    }

    private fun extractProvider(args: List<Any?>): String {
        (args.firstOrNull { it is String } as? String)?.let { return it }
        val request = args.firstOrNull { it?.javaClass?.name == "android.location.LocationRequest" }
        if (request != null) {
            try {
                val m = request.javaClass.getMethod("getProvider")
                (m.invoke(request) as? String)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        return LocationManager.FUSED_PROVIDER
    }

    private fun deoptimize(method: Method) {
        try {
            module.deoptimize(method)
        } catch (_: Throwable) {
        }
    }

    private inner class LocationFeeder(
        private val provider: String,
        val listener: LocationListener,
        private val executor: Executor?,
        looper: Looper?,
    ) : Runnable {
        private val handler = Handler(looper ?: Looper.getMainLooper())

        @Volatile
        private var stopped = false

        fun start() {
            handler.post(this)
        }

        fun stop() {
            stopped = true
            handler.removeCallbacks(this)
        }

        override fun run() {
            if (stopped) return
            if (!liveConfig.isEnabled()) {
                handler.postDelayed(this, FEED_INTERVAL_MS)
                return
            }
            try {
                Diagnostics.hit("feed:$provider")
                val loc = locationFactory.mockLocation(provider, SystemClock.elapsedRealtimeNanos())
                Diagnostics.event(
                    "feed",
                    "$provider lat=${"%.6f".format(loc.latitude)} lng=${"%.6f".format(loc.longitude)} " +
                        "spd=${"%.2f".format(loc.speed)} acc=${"%.2f".format(loc.accuracy)}",
                )
                if (executor != null) {
                    executor.execute {
                        if (!stopped) listener.onLocationChanged(loc)
                    }
                } else {
                    listener.onLocationChanged(loc)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "feed location failed: ${t.message}")
            }
            if (!stopped) {
                handler.postDelayed(this, FEED_INTERVAL_MS)
            }
        }
    }
}

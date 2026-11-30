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
 * - getLastKnownLocation / getCurrentLocation：直接返回合成 Location（不调用原方法）。
 * - requestLocationUpdates 全部重载：拦截注册，改由 [LocationFeeder] 周期性回调合成
 *   Location；PendingIntent 重载只阻断真实注册（无法安全注入 location extra，见文档）。
 * - isProviderEnabled：gps/network/fused 恒返回 true。
 *
 * 配置由 [LiveConfig] 实时提供；`enabled=false` 时所有 hook 走原方法。
 */
class LocationHooker(
    private val module: XposedModule,
    private val liveConfig: LiveConfig,
) {
    companion object {
        private const val TAG = "VgpsXposedLocation"
        private const val FEED_INTERVAL_MS = 1000L
    }

    private val locationFactory = LocationFactory(liveConfig)
    private val feeders = mutableListOf<LocationFeeder>()

    fun install() {
        val clazz = LocationManager::class.java
        hookGetLastKnown(clazz)
        hookGetCurrent(clazz)
        hookRequestUpdates(clazz)
        hookIsProviderEnabled(clazz)
    }

    private fun hookGetLastKnown(clazz: Class<*>) {
        val method = findMethod(clazz, "getLastKnownLocation") ?: return
        module.hook(method).intercept { chain ->
            if (!liveConfig.isEnabled()) return@intercept chain.proceed()
            Diagnostics.hit("getLastKnownLocation")
            val provider = chain.args.firstOrNull() as? String ?: LocationManager.GPS_PROVIDER
            locationFactory.mockLocation(provider, SystemClock.elapsedRealtimeNanos())
        }
        deoptimize(method)
    }

    private fun hookGetCurrent(clazz: Class<*>) {
        for (method in clazz.methods) {
            if (method.name != "getCurrentLocation") continue
            val types = method.parameterTypes
            if (types.isEmpty() || types[0] != String::class.java) continue
            module.hook(method).intercept { chain ->
                if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                val provider = chain.args.firstOrNull() as? String ?: LocationManager.GPS_PROVIDER
                val consumer = chain.args.lastOrNull() as? Consumer<Location>
                val loc = locationFactory.mockLocation(provider, SystemClock.elapsedRealtimeNanos())
                consumer?.accept(loc)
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
                        val feeder = LocationFeeder(provider, listener, executor, looper)
                        feeders += feeder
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

    private fun hookIsProviderEnabled(clazz: Class<*>) {
        val method = findMethod(clazz, "isProviderEnabled") ?: return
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

    private fun findMethod(clazz: Class<*>, name: String): Method? {
        for (method in clazz.methods) {
            if (method.name == name) {
                return method
            }
        }
        return null
    }

    private fun deoptimize(method: Method) {
        try {
            module.deoptimize(method)
        } catch (_: Throwable) {
        }
    }

    private inner class LocationFeeder(
        private val provider: String,
        private val listener: LocationListener,
        private val executor: Executor?,
        looper: Looper?,
    ) : Runnable {
        private val handler = Handler(looper ?: Looper.getMainLooper())
        private var stopped = false

        fun start() {
            handler.post(this)
        }

        override fun run() {
            if (stopped) return
            try {
                Diagnostics.hit("feed:$provider")
                val loc = locationFactory.mockLocation(provider, SystemClock.elapsedRealtimeNanos())
                Diagnostics.event(
                    "feed",
                    "$provider lat=${"%.6f".format(loc.latitude)} lng=${"%.6f".format(loc.longitude)} " +
                        "spd=${"%.2f".format(loc.speed)} acc=${loc.accuracy}",
                )
                if (executor != null) {
                    executor.execute { listener.onLocationChanged(loc) }
                } else {
                    listener.onLocationChanged(loc)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "feed location failed: ${t.message}")
            }
            handler.postDelayed(this, FEED_INTERVAL_MS)
        }
    }
}

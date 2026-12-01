package com.starlit.vrun.xposed.location

import android.app.PendingIntent
import android.content.Intent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.starlit.vrun.xposed.Diagnostics
import com.starlit.vrun.xposed.config.AppContextResolver
import com.starlit.vrun.xposed.config.LiveConfig
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.Executor
import java.util.function.Consumer
import kotlin.random.Random

/**
 * 进程内 LocationManager hook。
 *
 * - getLastKnownLocation / getCurrentLocation：直接返回合成 Location（不调用原方法），
 *   覆盖全部同名重载，并按调用方传入的 Executor 派发异步回调；
 * - requestSingleUpdate 全部重载：拦截真实单次定位，异步回调合成 Location（支持 Listener 与 PendingIntent）；
 * - requestLocationUpdates 全部重载：拦截注册，改由独立时钟线程周期性回调合成 Location
 *   （支持 Listener 与 PendingIntent）；
 * - removeUpdates 全部重载：停止对应 listener / PendingIntent 的推送器，避免泄漏与幽灵回调；
 * - registerGnssStatusCallback / unregisterGnssStatusCallback：伪造周期性虚拟卫星状态回调，
 *   防止国内定位 SDK 因长期收不到卫星状态而判定 GPS 丢失并降级到网络/真实定位；
 * - 其余 NMEA / 原始测量 / 旧 GpsStatus 回调：阻断真实硬件上报；
 * - isProviderEnabled：gps/network/fused 恒返回 true。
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
            "addGpsStatusListener",
            "registerGnssMeasurementsCallback",
            "registerGnssNavigationMessageCallback",
        )
    }

    private val locationFactory = LocationFactory(liveConfig)
    private val clockThread = HandlerThread("vgps-loc-clock").apply {
        isDaemon = true
        start()
    }
    private val clockHandler = Handler(clockThread.looper)

    private val feeders = mutableListOf<LocationFeeder>()
    private val pendingFeeders = mutableListOf<PendingIntentFeeder>()
    private val gnssFeeders = mutableListOf<GnssStatusFeeder>()

    fun install() {
        val clazz = LocationManager::class.java
        hookGetLastKnown(clazz)
        hookGetCurrent(clazz)
        hookRequestSingleUpdate(clazz)
        hookRequestUpdates(clazz)
        hookRemoveUpdates(clazz)
        hookGnssStatus(clazz)
        hookGnssAndNmeaBlock(clazz)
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
                val pendingIntent = args.firstOrNull { it is PendingIntent } as? PendingIntent
                val looper = args.firstOrNull { it is Looper } as? Looper
                if (listener != null) {
                    Diagnostics.hit("requestSingleUpdate:listener")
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
                } else if (pendingIntent != null) {
                    Diagnostics.hit("requestSingleUpdate:pi")
                    clockHandler.post {
                        sendToPendingIntent(pendingIntent, provider)
                    }
                }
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
                val pendingIntent = args.firstOrNull { it is PendingIntent } as? PendingIntent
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
                } else if (pendingIntent != null) {
                    Diagnostics.hit("requestLocationUpdates:pi")
                    try {
                        stopPendingFeedersFor(pendingIntent)
                        val feeder = PendingIntentFeeder(provider, pendingIntent)
                        synchronized(pendingFeeders) {
                            pendingFeeders += feeder
                        }
                        feeder.start()
                    } catch (t: Throwable) {
                        Log.w(TAG, "start pendingIntent feeder failed: ${t.message}")
                    }
                }
                // 不调用原方法，避免泄漏真实位置。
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
                val pi = chain.args.firstOrNull { it is PendingIntent } as? PendingIntent
                if (pi != null) {
                    stopPendingFeedersFor(pi)
                }
                chain.proceed()
            }
            deoptimize(method)
        }
    }

    /**
     * 拦截 GnssStatus.Callback 注册并伪造周期性卫星状态回调：
     * 国内定位 SDK 依赖卫星数与 onFirstFix 判断 GPS 是否可用，
     * 静默吞掉会导致 SDK 超时判定室内/无信号并降级到网络定位。
     */
    private fun hookGnssStatus(clazz: Class<*>) {
        for (method in clazz.methods) {
            when (method.name) {
                "registerGnssStatusCallback" -> {
                    val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                        method.returnType == java.lang.Boolean::class.java
                    try {
                        module.hook(method).intercept { chain ->
                            if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                            val args = chain.args
                            val callback = args.firstOrNull { it is GnssStatus.Callback } as? GnssStatus.Callback
                            val executor = args.firstOrNull { it is Executor } as? Executor
                            val handler = args.firstOrNull { it is Handler } as? Handler
                            if (callback != null) {
                                Diagnostics.hit("fake:registerGnssStatusCallback")
                                stopGnssFeedersFor(callback)
                                val feeder = GnssStatusFeeder(callback, executor, handler)
                                synchronized(gnssFeeders) {
                                    gnssFeeders += feeder
                                }
                                feeder.start()
                            }
                            if (returnsBoolean) true else null
                        }
                        deoptimize(method)
                    } catch (t: Throwable) {
                        Log.w(TAG, "hook registerGnssStatusCallback failed: ${t.message}")
                    }
                }
                "unregisterGnssStatusCallback" -> {
                    try {
                        module.hook(method).intercept { chain ->
                            val callback = chain.args.firstOrNull { it is GnssStatus.Callback } as? GnssStatus.Callback
                            if (callback != null) {
                                stopGnssFeedersFor(callback)
                            }
                            chain.proceed()
                        }
                        deoptimize(method)
                    } catch (t: Throwable) {
                        Log.w(TAG, "hook unregisterGnssStatusCallback failed: ${t.message}")
                    }
                }
            }
        }
    }

    /** 阻断 NMEA / 原始 GNSS 测量 / 旧 GpsStatus 监听，避免直接泄漏真实经纬度。 */
    private fun hookGnssAndNmeaBlock(clazz: Class<*>) {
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

    private fun sendToPendingIntent(pendingIntent: PendingIntent, provider: String): Boolean {
        val ctx = AppContextResolver.resolve() ?: return true
        return try {
            val loc = locationFactory.mockLocation(provider, SystemClock.elapsedRealtimeNanos())
            val fillIn = Intent().putExtra(LocationManager.KEY_LOCATION_CHANGED, loc)
            pendingIntent.send(ctx, 0, fillIn)
            Diagnostics.hit("feed:pi:$provider")
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        } catch (t: Throwable) {
            Log.w(TAG, "send pendingIntent location failed: ${t.message}")
            true
        }
    }

    private fun buildFakeGnssStatus(): GnssStatus? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val builder = GnssStatus.Builder()
            // 构造 8 颗 GPS + 4 颗北斗稳定在用卫星，带轻微信噪比抖动。
            val gpsSvids = intArrayOf(2, 5, 7, 10, 13, 18, 23, 29)
            gpsSvids.forEachIndexed { idx, svid ->
                val cn0 = (35.0f + (idx % 4) * 2.5f + Random.nextFloat() * 2.0f)
                val elev = 22.0f + (idx * 7) % 58
                val azim = (idx * 45.0f) % 360.0f
                builder.addSatellite(
                    GnssStatus.CONSTELLATION_GPS,
                    svid,
                    cn0,
                    elev,
                    azim,
                    true,
                    true,
                    true,
                    false,
                    0f,
                    false,
                    0f,
                )
            }
            val bdsSvids = intArrayOf(6, 9, 14, 21)
            bdsSvids.forEachIndexed { idx, svid ->
                val cn0 = (36.5f + (idx % 3) * 2.0f + Random.nextFloat() * 1.8f)
                val elev = 30.0f + idx * 12f
                val azim = (30.0f + idx * 85.0f) % 360.0f
                builder.addSatellite(
                    GnssStatus.CONSTELLATION_BEIDOU,
                    svid,
                    cn0,
                    elev,
                    azim,
                    true,
                    true,
                    true,
                    false,
                    0f,
                    false,
                    0f,
                )
            }
            return builder.build()
        }
        return null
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

    private fun stopPendingFeedersFor(pi: PendingIntent) {
        val toStop = mutableListOf<PendingIntentFeeder>()
        synchronized(pendingFeeders) {
            val iter = pendingFeeders.iterator()
            while (iter.hasNext()) {
                val f = iter.next()
                if (f.pendingIntent == pi) {
                    toStop += f
                    iter.remove()
                }
            }
        }
        toStop.forEach { it.stop() }
    }

    private fun stopGnssFeedersFor(callback: GnssStatus.Callback) {
        val toStop = mutableListOf<GnssStatusFeeder>()
        synchronized(gnssFeeders) {
            val iter = gnssFeeders.iterator()
            while (iter.hasNext()) {
                val f = iter.next()
                if (f.callback === callback) {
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
        private val deliveryHandler = if (executor == null) Handler(looper ?: Looper.getMainLooper()) else null

        @Volatile
        private var stopped = false

        fun start() {
            clockHandler.post(this)
        }

        fun stop() {
            stopped = true
            clockHandler.removeCallbacks(this)
        }

        override fun run() {
            if (stopped) return
            if (!liveConfig.isEnabled()) {
                clockHandler.postDelayed(this, FEED_INTERVAL_MS)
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
                    deliveryHandler?.post {
                        if (!stopped) listener.onLocationChanged(loc)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "feed location failed: ${t.message}")
            }
            if (!stopped) {
                clockHandler.postDelayed(this, FEED_INTERVAL_MS)
            }
        }
    }

    private inner class PendingIntentFeeder(
        private val provider: String,
        val pendingIntent: PendingIntent,
    ) : Runnable {
        @Volatile
        private var stopped = false

        fun start() {
            clockHandler.post(this)
        }

        fun stop() {
            stopped = true
            clockHandler.removeCallbacks(this)
        }

        override fun run() {
            if (stopped) return
            if (!liveConfig.isEnabled()) {
                clockHandler.postDelayed(this, FEED_INTERVAL_MS)
                return
            }
            val alive = sendToPendingIntent(pendingIntent, provider)
            if (!alive) {
                stop()
                synchronized(pendingFeeders) { pendingFeeders.remove(this) }
                return
            }
            if (!stopped) {
                clockHandler.postDelayed(this, FEED_INTERVAL_MS)
            }
        }
    }

    private inner class GnssStatusFeeder(
        val callback: GnssStatus.Callback,
        private val executor: Executor?,
        handler: Handler?,
    ) : Runnable {
        private val deliveryHandler = if (executor == null) (handler ?: Handler(Looper.getMainLooper())) else null

        @Volatile
        private var stopped = false
        private var startedNotified = false

        fun start() {
            clockHandler.post(this)
        }

        fun stop() {
            stopped = true
            clockHandler.removeCallbacks(this)
        }

        override fun run() {
            if (stopped) return
            if (!liveConfig.isEnabled()) {
                clockHandler.postDelayed(this, FEED_INTERVAL_MS)
                return
            }
            val firstTime = !startedNotified
            startedNotified = true
            val fakeStatus = buildFakeGnssStatus()
            val deliver = Runnable {
                if (stopped) return@Runnable
                try {
                    if (firstTime) {
                        callback.onStarted()
                        callback.onFirstFix(650)
                    }
                    if (fakeStatus != null) {
                        callback.onSatelliteStatusChanged(fakeStatus)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "deliver fake gnss status failed: ${t.message}")
                }
            }
            if (executor != null) {
                executor.execute(deliver)
            } else {
                deliveryHandler?.post(deliver)
            }
            if (!stopped) {
                clockHandler.postDelayed(this, FEED_INTERVAL_MS)
            }
        }
    }
}

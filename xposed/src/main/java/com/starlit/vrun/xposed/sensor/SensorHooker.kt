package com.starlit.vrun.xposed.sensor

import android.hardware.Sensor
import android.os.SystemClock
import android.util.Log
import com.starlit.vrun.xposed.config.ModuleConfig
import com.starlit.vrun.xposed.engine.MotionSynth
import com.starlit.vrun.xposed.engine.RouteEngine
import com.starlit.vrun.xposed.engine.RouteJson
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * hook SystemSensorManager$SensorEventQueue.dispatchSensorEvent(int, float[], int, long)。
 * 在 before 阶段按 handle 对应的 sensor type 覆写 values，并把事件时间戳替换为
 * 严格递增的 SystemClock.elapsedRealtimeNanos()。
 */
class SensorHooker(
    private val module: XposedModule,
    config: ModuleConfig,
) {
    companion object {
        private const val TAG = "VgpsXposedSensor"
        private const val QUEUE_CLASS = "android.hardware.SystemSensorManager\$SensorEventQueue"
    }

    private val routeEngine = RouteEngine(RouteJson.parse(config.routeJson), config.loop, config.paceSecPerKm)
    private val motionSynth = MotionSynth(routeEngine, config.paceSecPerKm)

    private var sensorTypeMap: SensorTypeMap? = null
    private var lastTimestampNanos = Long.MIN_VALUE

    fun install() {
        val queueClass = try {
            Class.forName(QUEUE_CLASS)
        } catch (t: Throwable) {
            Log.w(TAG, "SensorEventQueue class not found: ${t.message}")
            return
        }

        val method = findDispatchMethod(queueClass)
        if (method == null) {
            Log.w(TAG, "dispatchSensorEvent method not found")
            return
        }

        module.hook(method).intercept { chain ->
            val args = chain.args
            if (args.size < 4) return@intercept chain.proceed()

            val handle = args[0] as? Int ?: return@intercept chain.proceed()
            val queue = chain.thisObject ?: return@intercept chain.proceed()

            val map = sensorTypeMap ?: SensorTypeMap(queue).also { sensorTypeMap = it }
            val type = map.typeForHandle(handle)
            if (type !in SensorTypeMap.COVERED_TYPES) return@intercept chain.proceed()

            val values = args[1] as? FloatArray ?: return@intercept chain.proceed()
            // 传感器事件时间戳本身就是单调的（HAL 保证），沿用它做时间基准，
            // 不要改写成 elapsedRealtimeNanos()：目标应用常用它跟 System.nanoTime 做校正。
            val now = args[3] as? Long ?: monotonicNow()
            val frame = motionSynth.synthesize(now)

            when (type) {
                Sensor.TYPE_ACCELEROMETER -> copyInto(values, frame.accel)
                Sensor.TYPE_GYROSCOPE -> copyInto(values, frame.gyro)
                Sensor.TYPE_ROTATION_VECTOR -> copyInto(values, frame.rotationVector)
                Sensor.TYPE_STEP_DETECTOR -> {
                    // 硬件只在真的走了一步时才回调；没到步就丢掉这条事件，
                    // 写成 0 等于告诉应用"检测器存在但永远不触发"，更反常。
                    if (!frame.stepDetected) return@intercept null
                    if (values.isNotEmpty()) values[0] = 1f
                }
                Sensor.TYPE_STEP_COUNTER -> {
                    if (values.isNotEmpty()) values[0] = frame.stepCounter.toFloat()
                }
            }

            chain.proceed(args[0], args[1], args[2], args[3])
        }
    }

    private fun monotonicNow(): Long {
        var now = SystemClock.elapsedRealtimeNanos()
        if (now <= lastTimestampNanos) {
            now = lastTimestampNanos + 1
        }
        lastTimestampNanos = now
        return now
    }

    private fun copyInto(dst: FloatArray, src: FloatArray) {
        val n = minOf(dst.size, src.size)
        for (i in 0 until n) {
            dst[i] = src[i]
        }
    }

    private fun findDispatchMethod(clazz: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            for (method in c.declaredMethods) {
                if (method.name == "dispatchSensorEvent" && matchesSignature(method)) {
                    method.isAccessible = true
                    return method
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun matchesSignature(method: Method): Boolean {
        val types = method.parameterTypes
        return types.size == 4 &&
            types[0] == Int::class.javaPrimitiveType &&
            types[1] == FloatArray::class.java &&
            types[2] == Int::class.javaPrimitiveType &&
            types[3] == Long::class.javaPrimitiveType
    }
}

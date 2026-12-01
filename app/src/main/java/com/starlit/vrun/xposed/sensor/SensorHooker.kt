package com.starlit.vrun.xposed.sensor

import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.starlit.vrun.xposed.Diagnostics
import com.starlit.vrun.xposed.config.LiveConfig
import com.starlit.vrun.xposed.engine.MotionSynth
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * hook SystemSensorManager$SensorEventQueue.dispatchSensorEvent(int, float[], int, long)。
 *
 * - 连续传感器（加速度计/重力/线性加速度/陀螺仪/旋转矢量/游戏旋转矢量）：在 before 阶段覆写 values；
 * - 步数传感器（STEP_DETECTOR / STEP_COUNTER）：
 *   1. 手机静止时硬件不会触发事件，因此额外监听 BaseEventQueue.addSensor/removeSensor/dispose，
 *      由独立时钟线程按合成步频主动向已注册的 SensorEventQueue 派发步数事件；
 *   2. 传入 dispatchSensorEvent 的 values 数组固定分配 16 长度（对齐 AOSP SystemSensorManager
 *      的 System.arraycopy 长度要求，避免 ArrayIndexOutOfBoundsException）；
 *   3. STEP_COUNTER 在硬件基数（若曾观测到）之上单调累加，避免数值回退被目标 App 丢弃。
 */
class SensorHooker(
    private val module: XposedModule,
    private val liveConfig: LiveConfig,
) {
    companion object {
        private const val TAG = "VgpsXposedSensor"
        private const val QUEUE_CLASS = "android.hardware.SystemSensorManager\$SensorEventQueue"
        private const val BASE_QUEUE_CLASS = "android.hardware.SystemSensorManager\$BaseEventQueue"
        private const val STEP_TICK_MS = 80L

        /** AOSP SensorEventQueue.dispatchSensorEvent 内部按 t.values.length（最大 16）执行 arraycopy。 */
        private const val EVENT_VALUES_LEN = 16
    }

    private data class StepReg(val handle: Int, val type: Int, var initialSent: Boolean = false)

    private val motionSynth = MotionSynth(liveConfig)
    private val sensorTypeMap = SensorTypeMap()

    /** 防止主动派发步数事件再次进入 dispatchSensorEvent 的拦截逻辑。 */
    private val inSyntheticDispatch = ThreadLocal<Boolean>()

    private val stepLock = Any()
    private val stepQueues = WeakHashMap<Any, MutableMap<Int, StepReg>>()
    private val stepClockThread = HandlerThread("vgps-step-clock").apply {
        isDaemon = true
        start()
    }
    private val stepHandler = Handler(stepClockThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var stepTickerRunning = false
    private var lastDispatchedStepCounter = -1
    private var stepCounterBase = 1000
    private var dispatchMethodRef: Method? = null

    private val stepTicker = object : Runnable {
        override fun run() {
            val snapshot: List<Pair<Any, List<StepReg>>>
            synchronized(stepLock) {
                if (stepQueues.isEmpty()) {
                    stepTickerRunning = false
                    return
                }
                snapshot = stepQueues.entries.map { (q, regs) -> q to regs.values.toList() }
            }

            val dispatch = dispatchMethodRef
            if (dispatch != null && liveConfig.isEnabled()) {
                val now = SystemClock.elapsedRealtimeNanos()
                val running = !liveConfig.isPaused() && liveConfig.hasRoute()
                val stepped = if (running) motionSynth.consumeStepDetection(now) else false
                val synthCount = motionSynth.currentStepCounter(now)
                val totalCount = stepCounterBase + synthCount
                val counterChanged = running && totalCount != lastDispatchedStepCounter
                val needsInitial = snapshot.any { (_, regs) ->
                    regs.any { it.type == Sensor.TYPE_STEP_COUNTER && !it.initialSent }
                }
                if (stepped || counterChanged || needsInitial) {
                    if (counterChanged || needsInitial) {
                        lastDispatchedStepCounter = totalCount
                    }
                    dispatchSyntheticSteps(dispatch, snapshot, now, stepped, counterChanged, totalCount)
                }
            }

            synchronized(stepLock) {
                if (stepQueues.isNotEmpty()) {
                    stepHandler.postDelayed(this, STEP_TICK_MS)
                } else {
                    stepTickerRunning = false
                }
            }
        }
    }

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
        dispatchMethodRef = method

        module.hook(method).intercept { chain ->
            if (inSyntheticDispatch.get() == true) return@intercept chain.proceed()
            if (!liveConfig.isEnabled()) return@intercept chain.proceed()

            val args = chain.args
            if (args.size < 4) return@intercept chain.proceed()

            val handle = args[0] as? Int ?: return@intercept chain.proceed()
            val queue = chain.thisObject ?: return@intercept chain.proceed()

            val type = sensorTypeMap.typeForHandle(queue, handle)
            if (type !in SensorTypeMap.COVERED_TYPES) return@intercept chain.proceed()

            val values = args[1] as? FloatArray ?: return@intercept chain.proceed()
            val now = SystemClock.elapsedRealtimeNanos()
            Diagnostics.hit("sensor:$type")

            when (type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    val frame = motionSynth.synthesize(now)
                    copyInto(values, frame.accel)
                }
                Sensor.TYPE_GRAVITY -> {
                    val frame = motionSynth.synthesize(now)
                    copyInto(values, frame.gravity)
                }
                Sensor.TYPE_LINEAR_ACCELERATION -> {
                    val frame = motionSynth.synthesize(now)
                    copyInto(values, frame.linearAccel)
                }
                Sensor.TYPE_GYROSCOPE -> {
                    val frame = motionSynth.synthesize(now)
                    copyInto(values, frame.gyro)
                }
                Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                    val frame = motionSynth.synthesize(now)
                    copyInto(values, frame.rotationVector)
                }
                Sensor.TYPE_STEP_DETECTOR -> {
                    if (!motionSynth.consumeStepDetection(now)) return@intercept null
                    if (values.isNotEmpty()) values[0] = 1f
                }
                Sensor.TYPE_STEP_COUNTER -> {
                    if (values.isNotEmpty()) {
                        val hwVal = values[0].toInt()
                        if (hwVal > stepCounterBase) {
                            stepCounterBase = hwVal
                        }
                        val total = stepCounterBase + motionSynth.currentStepCounter(now)
                        lastDispatchedStepCounter = total
                        values[0] = total.toFloat()
                    }
                }
            }

            chain.proceed(args.toTypedArray())
        }

        hookStepRegistrations(queueClass)
    }

    /** 跟踪目标 App 对步数传感器的注册/注销，在手机静止时主动合成并回调步数事件。 */
    private fun hookStepRegistrations(queueClass: Class<*>) {
        val baseClass = try {
            Class.forName(BASE_QUEUE_CLASS)
        } catch (_: Throwable) {
            queueClass.superclass ?: return
        }

        for (m in baseClass.declaredMethods) {
            when (m.name) {
                "addSensor" -> {
                    val types = m.parameterTypes
                    if (types.isNotEmpty() && types[0] == Sensor::class.java) {
                        try {
                            m.isAccessible = true
                            module.hook(m).intercept { chain ->
                                val result = chain.proceed()
                                val queue = chain.thisObject
                                val sensor = chain.args.firstOrNull() as? Sensor
                                if (queue != null && sensor != null && isStepSensor(sensor.type)) {
                                    registerStepSensor(queue, sensor)
                                }
                                result
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "hook addSensor failed: ${t.message}")
                        }
                    }
                }
                "removeSensor" -> {
                    val types = m.parameterTypes
                    if (types.isNotEmpty() && types[0] == Sensor::class.java) {
                        try {
                            m.isAccessible = true
                            module.hook(m).intercept { chain ->
                                val queue = chain.thisObject
                                val sensor = chain.args.firstOrNull() as? Sensor
                                if (queue != null && sensor != null && isStepSensor(sensor.type)) {
                                    unregisterStepSensor(queue, sensor)
                                }
                                chain.proceed()
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "hook removeSensor failed: ${t.message}")
                        }
                    }
                }
                "removeAllSensors", "dispose" -> {
                    if (m.parameterTypes.isEmpty()) {
                        try {
                            m.isAccessible = true
                            module.hook(m).intercept { chain ->
                                val queue = chain.thisObject
                                if (queue != null) {
                                    unregisterQueue(queue)
                                }
                                chain.proceed()
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "hook ${m.name} failed: ${t.message}")
                        }
                    }
                }
            }
        }
    }

    private fun isStepSensor(type: Int): Boolean =
        type == Sensor.TYPE_STEP_DETECTOR || type == Sensor.TYPE_STEP_COUNTER

    private fun registerStepSensor(queue: Any, sensor: Sensor) {
        val handle = SensorTypeMap.sensorHandle(sensor)
        if (handle < 0) return
        Diagnostics.hit("step:register:${sensor.type}")
        synchronized(stepLock) {
            val map = stepQueues.getOrPut(queue) { HashMap() }
            map[handle] = StepReg(handle, sensor.type, initialSent = false)
            if (!stepTickerRunning) {
                stepTickerRunning = true
                stepHandler.postDelayed(stepTicker, STEP_TICK_MS)
            }
        }
    }

    private fun unregisterStepSensor(queue: Any, sensor: Sensor) {
        val handle = SensorTypeMap.sensorHandle(sensor)
        synchronized(stepLock) {
            val map = stepQueues[queue] ?: return
            map.remove(handle)
            if (map.isEmpty()) {
                stepQueues.remove(queue)
            }
        }
    }

    private fun unregisterQueue(queue: Any) {
        synchronized(stepLock) {
            stepQueues.remove(queue)
        }
    }

    private fun dispatchSyntheticSteps(
        dispatch: Method,
        snapshot: List<Pair<Any, List<StepReg>>>,
        nowNanos: Long,
        stepped: Boolean,
        counterChanged: Boolean,
        totalCount: Int,
    ) {
        mainHandler.post {
            inSyntheticDispatch.set(true)
            try {
                for ((queue, regs) in snapshot) {
                    for (reg in regs) {
                        when (reg.type) {
                            Sensor.TYPE_STEP_DETECTOR -> if (stepped) {
                                Diagnostics.hit("sensor:synth_step_detector")
                                val buf = FloatArray(EVENT_VALUES_LEN).apply { this[0] = 1f }
                                dispatch.invoke(
                                    queue,
                                    reg.handle,
                                    buf,
                                    SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                                    nowNanos,
                                )
                            }
                            Sensor.TYPE_STEP_COUNTER -> if (counterChanged || !reg.initialSent) {
                                reg.initialSent = true
                                Diagnostics.hit("sensor:synth_step_counter")
                                val buf = FloatArray(EVENT_VALUES_LEN).apply { this[0] = totalCount.toFloat() }
                                dispatch.invoke(
                                    queue,
                                    reg.handle,
                                    buf,
                                    SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                                    nowNanos,
                                )
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "dispatch synthetic step failed: ${t.message}")
            } finally {
                inSyntheticDispatch.set(false)
            }
        }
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

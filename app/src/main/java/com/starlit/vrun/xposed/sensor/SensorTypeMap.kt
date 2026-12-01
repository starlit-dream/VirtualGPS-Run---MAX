package com.starlit.vrun.xposed.sensor

import android.hardware.Sensor
import android.util.SparseArray
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap

/**
 * handle -> sensor type 映射（线程安全，支持多个 SensorEventQueue）。
 *
 * 优先从 SystemSensorManager$SensorEventQueue 反射拿到：
 * 1. BaseEventQueue.mSensors（SparseArray，key 本身就是 handle）；
 * 2. BaseEventQueue.mManager -> SensorManager.getSensorList(TYPE_ALL)，
 *    再用 Sensor.getHandle() / mHandle 反射取 handle。
 *
 * 若完全拿不到 handle，则退回用 type 作为索引（仅覆盖我们关心的传感器类型）。
 */
class SensorTypeMap {

    private val handleToType = ConcurrentHashMap<Int, Int>()

    fun typeForHandle(queue: Any, handle: Int): Int {
        handleToType[handle]?.let { return it }
        scan(queue)
        handleToType[handle]?.let { return it }
        if (handleToType.isNotEmpty()) {
            return UNKNOWN
        }
        // 兜底：把 handle 直接当 type 索引。
        return if (handle in COVERED_TYPES) handle else UNKNOWN
    }

    private fun scan(queue: Any) {
        // 方式 1：BaseEventQueue.mSensors
        try {
            val sparse = findField(queue.javaClass, "mSensors")?.get(queue) as? SparseArray<*>
            if (sparse != null) {
                for (i in 0 until sparse.size()) {
                    val key = sparse.keyAt(i)
                    val sensor = sparse.valueAt(i) as? Sensor ?: continue
                    handleToType[key] = sensor.type
                }
            }
        } catch (_: Throwable) {
        }

        // 方式 2：BaseEventQueue.mManager -> getSensorList(TYPE_ALL)
        try {
            val manager = findField(queue.javaClass, "mManager")?.get(queue) ?: return
            val getList = manager.javaClass.getMethod("getSensorList", Int::class.javaPrimitiveType)
            val list = getList.invoke(manager, Sensor.TYPE_ALL) as? List<*>
            list?.forEach { item ->
                val sensor = item as? Sensor ?: return@forEach
                val type = sensor.type
                val handle = sensorHandle(sensor)
                if (handle >= 0) {
                    handleToType[handle] = type
                } else {
                    handleToType.putIfAbsent(type, type)
                }
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val UNKNOWN = -1
        val COVERED_TYPES = setOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GRAVITY,
            Sensor.TYPE_LINEAR_ACCELERATION,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_STEP_DETECTOR,
            Sensor.TYPE_STEP_COUNTER,
        )

        fun sensorHandle(sensor: Sensor): Int {
            try {
                val method = Sensor::class.java.getDeclaredMethod("getHandle")
                method.isAccessible = true
                return method.invoke(sensor) as Int
            } catch (_: Throwable) {
            }
            try {
                val field = findField(Sensor::class.java, "mHandle")
                return (field?.get(sensor) as? Int) ?: -1
            } catch (_: Throwable) {
            }
            try {
                val method = Sensor::class.java.getDeclaredMethod("getId")
                method.isAccessible = true
                return method.invoke(sensor) as Int
            } catch (_: Throwable) {
            }
            return -1
        }

        private fun findField(clazz: Class<*>, name: String): Field? {
            var c: Class<*>? = clazz
            while (c != null) {
                try {
                    val field = c.getDeclaredField(name)
                    field.isAccessible = true
                    return field
                } catch (_: NoSuchFieldException) {
                }
                c = c.superclass
            }
            return null
        }
    }
}

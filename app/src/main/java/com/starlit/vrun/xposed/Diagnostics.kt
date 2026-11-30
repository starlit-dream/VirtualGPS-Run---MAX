package com.starlit.vrun.xposed

import android.util.Log

/**
 * 轻量打点，只用来判断 hook 到底有没有被调用。
 *
 * 目标进程里没法弹 UI，也没法写自己的文件（写进去是目标应用的目录），所以统一走
 * logcat：`adb logcat -s VgpsXposed VgpsXposedLocation VgpsXposedSensor`。
 * 同一个 tag 最多每 10 秒打一次，避免 1Hz 的定位回调刷屏。
 */
object Diagnostics {
    private const val TAG = "VgpsXposedStats"
    private const val INTERVAL_MS = 10_000L

    private val counters = HashMap<String, Int>()
    private val lastLogAt = HashMap<String, Long>()

    fun hit(name: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val count: Int
        val shouldLog: Boolean
        synchronized(counters) {
            val c = (counters[name] ?: 0) + 1
            counters[name] = c
            count = c
            val last = lastLogAt[name] ?: 0L
            shouldLog = count == 1 || now - last >= INTERVAL_MS
            if (shouldLog) lastLogAt[name] = now
        }
        if (shouldLog) {
            Log.i(TAG, "$name hits=$count")
        }
    }

    fun event(name: String, detail: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val shouldLog = synchronized(lastLogAt) {
            val last = lastLogAt["event:$name"] ?: 0L
            if (now - last >= INTERVAL_MS) {
                lastLogAt["event:$name"] = now
                true
            } else {
                false
            }
        }
        if (shouldLog) Log.i(TAG, "$name $detail")
    }
}

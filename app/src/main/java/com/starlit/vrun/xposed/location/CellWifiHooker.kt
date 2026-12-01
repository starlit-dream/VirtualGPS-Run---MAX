package com.starlit.vrun.xposed.location

import android.net.wifi.WifiManager
import android.telephony.TelephonyManager
import android.util.Log
import com.starlit.vrun.xposed.Diagnostics
import com.starlit.vrun.xposed.config.LiveConfig
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.concurrent.Executor

/**
 * 阻断国内定位 SDK（高德/百度/腾讯等）通过周边 Wi-Fi BSSID 与基站信息反查真实位置。
 *
 * 仅拦截扫描与基站查询接口（不破坏正常的 Wi-Fi 网络连接状态查询），
 * `enabled=false` 时全部放行原方法。
 */
class CellWifiHooker(
    private val module: XposedModule,
    private val liveConfig: LiveConfig,
) {
    companion object {
        private const val TAG = "VgpsXposedCellWifi"
    }

    fun install() {
        hookWifiScanResults()
        hookTelephonyCellInfo()
    }

    private fun hookWifiScanResults() {
        val clazz = WifiManager::class.java
        for (method in clazz.methods) {
            if (method.name != "getScanResults" || method.parameterTypes.isNotEmpty()) continue
            try {
                module.hook(method).intercept { chain ->
                    if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                    Diagnostics.hit("block:wifiScanResults")
                    Collections.emptyList<Any>()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "hook WifiManager.getScanResults failed: ${t.message}")
            }
        }
    }

    private fun hookTelephonyCellInfo() {
        val clazz = TelephonyManager::class.java
        for (method in clazz.methods) {
            when (method.name) {
                "getAllCellInfo", "getNeighboringCellInfo" -> {
                    if (method.parameterTypes.isNotEmpty()) continue
                    try {
                        module.hook(method).intercept { chain ->
                            if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                            Diagnostics.hit("block:${method.name}")
                            Collections.emptyList<Any>()
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "hook TelephonyManager.${method.name} failed: ${t.message}")
                    }
                }
                "getCellLocation" -> {
                    if (method.parameterTypes.isNotEmpty()) continue
                    try {
                        module.hook(method).intercept { chain ->
                            if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                            Diagnostics.hit("block:getCellLocation")
                            null
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "hook TelephonyManager.getCellLocation failed: ${t.message}")
                    }
                }
                "requestCellInfoUpdate" -> {
                    if (method.parameterTypes.size < 2) continue
                    try {
                        module.hook(method).intercept { chain ->
                            if (!liveConfig.isEnabled()) return@intercept chain.proceed()
                            Diagnostics.hit("block:requestCellInfoUpdate")
                            val args = chain.args
                            val executor = args.firstOrNull { it is Executor } as? Executor
                            val callback = args.lastOrNull()
                            if (callback != null) {
                                val deliver = Runnable {
                                    try {
                                        val onCellInfo = callback.javaClass.getMethod(
                                            "onCellInfo",
                                            List::class.java,
                                        )
                                        onCellInfo.invoke(callback, Collections.emptyList<Any>())
                                    } catch (_: Throwable) {
                                    }
                                }
                                if (executor != null) executor.execute(deliver) else deliver.run()
                            }
                            null
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "hook TelephonyManager.requestCellInfoUpdate failed: ${t.message}")
                    }
                }
            }
        }
    }
}

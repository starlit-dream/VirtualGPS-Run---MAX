package com.starlit.vrun.xposed

import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.starlit.vrun.xposed.config.ConfigKeys
import com.starlit.vrun.xposed.config.LiveConfig
import com.starlit.vrun.xposed.location.CellWifiHooker
import com.starlit.vrun.xposed.location.LocationHooker
import com.starlit.vrun.xposed.sensor.SensorHooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * 现代 libxposed 模块入口（META-INF/xposed/java_init.list 引用此类）。
 * 模块与前端同包（com.virtualrun.app），但会跳过自身包，避免 hook 自己。
 */
class XposedEntry : XposedModule() {

    companion object {
        private const val TAG = "VgpsXposed"
    }

    private var selfPackageName: String? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        log(Log.INFO, TAG, "onModuleLoaded process=${param.processName} system=${param.isSystemServer}")
        selfPackageName = try {
            moduleApplicationInfo.packageName
        } catch (_: Throwable) {
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (!param.isFirstPackage) return

        val pkg = param.packageName
        try {
            if (isSkippedPackage(pkg)) {
                log(Log.INFO, TAG, "skip package=$pkg")
                return
            }

            // 无论启动时 enabled 是否为 true，都安装 hook；
            // 各 hook 内部通过 liveConfig.isEnabled() 实时决定是否放行原方法，
            // 这样前端开启/关闭开关可热生效，无需强杀重启目标应用。
            val liveConfig = LiveConfig(remotePrefs())
            log(Log.INFO, TAG, "hook package=$pkg " + liveConfig.describe())

            LocationHooker(this, liveConfig).install()
            CellWifiHooker(this, liveConfig).install()
            SensorHooker(this, liveConfig).install()
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "install hooks failed for $pkg", t)
        }
    }

    private fun remotePrefs(): SharedPreferences? {
        return try {
            getRemotePreferences(ConfigKeys.PREFS)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "remote prefs unavailable, use defaults: ${t.message}")
            null
        }
    }

    private fun isSkippedPackage(pkg: String): Boolean {
        // android 系统包自身。
        if (pkg == "android" || pkg.startsWith("android.")) return true
        // 本模块自身包名（单 APK 化后即 com.virtualrun.app）。
        val self = selfPackageName ?: moduleApplicationInfo.packageName
        if (pkg == self) return true
        return false
    }
}

package com.starlit.vrun.xposed

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.starlit.vrun.xposed.config.ConfigKeys
import com.starlit.vrun.xposed.config.ConfigStore
import com.starlit.vrun.xposed.config.ModuleConfig
import com.starlit.vrun.xposed.location.LocationHooker
import com.starlit.vrun.xposed.sensor.SensorHooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * 现代 libxposed 模块入口（META-INF/xposed/java_init.list 引用此类）。
 * 默认作用域为“所有应用”，但跳过 android 系统包自身与本模块自身包名。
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

            val config = loadConfig()
            if (!config.enabled) {
                log(Log.INFO, TAG, "module disabled, skip package=$pkg")
                return
            }
            log(Log.INFO, TAG, "hook package=$pkg pace=${config.paceSecPerKm} loop=${config.loop}")

            LocationHooker(this, config).install()
            SensorHooker(this, config).install()
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "install hooks failed for $pkg", t)
        }
    }

    private fun isSkippedPackage(pkg: String): Boolean {
        // android 系统包自身。
        if (pkg == "android" || pkg.startsWith("android.")) return true
        // 本模块自身包名。
        val self = selfPackageName ?: moduleApplicationInfo.packageName
        if (pkg == self) return true
        return false
    }

    private fun loadConfig(): ModuleConfig {
        return try {
            ConfigStore(getRemotePreferences(ConfigKeys.PREFS)).read()
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "remote prefs unavailable, use defaults: ${t.message}")
            ModuleConfig()
        }
    }
}

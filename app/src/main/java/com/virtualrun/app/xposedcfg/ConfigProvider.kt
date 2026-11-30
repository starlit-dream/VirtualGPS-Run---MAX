package com.virtualrun.app.xposedcfg

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.starlit.vrun.xposed.config.ConfigStore
import com.starlit.vrun.xposed.config.ModuleConfig
import org.json.JSONObject

/**
 * 前端 App 暴露给目标进程里 hook 的第二条配置通道。
 *
 * libxposed 的 `getRemotePreferences("vrun_xposed")` 在某些实现里拿到的是模块装载时的
 * 快照，前端之后写入的新值可能读不到；这里改成由目标进程直接 `ContentResolver.call`
 * 本 Provider，每次调用都重新读一遍 SharedPreferences（与 [ConfigStore] 共用
 * `"vrun_xposed"`，不新开文件），因此拿到的一定是调用时刻的实时值。
 *
 * 只实现 [call]，不对外暴露 query/insert/update/delete（返回 null / 0，不抛异常）。
 * 没有设置 permission，`exported="true"`：目标进程与前端是不同 uid，必须允许外部调用。
 */
class ConfigProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            METHOD_PING -> Bundle().apply {
                putBoolean(KEY_OK, true)
            }

            METHOD_SNAPSHOT -> {
                val json = readSnapshotJson()
                if (json == null) {
                    // 读不到就不要给默认值，否则 hook 端会把“空配置”当成真实配置。
                    Bundle().apply { putBoolean(KEY_OK, false) }
                } else {
                    Bundle().apply {
                        putBoolean(KEY_OK, true)
                        putString(KEY_CONFIG, json)
                    }
                }
            }

            else -> Bundle().apply {
                putBoolean(KEY_OK, false)
            }
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    /** 每次调用都重新读一遍 prefs，不做任何缓存；读失败返回 null。 */
    private fun readSnapshotJson(): String? {
        val ctx = context ?: return null
        return try {
            snapshotJson(ConfigStore.local(ctx).read())
        } catch (t: Throwable) {
            Log.w(TAG, "read snapshot failed: ${t.message}")
            null
        }
    }

    companion object {
        const val AUTHORITY = "com.virtualrun.app.xposedcfg"
        const val METHOD_PING = "ping"
        const val METHOD_SNAPSHOT = "snapshot"
        const val KEY_OK = "ok"
        const val KEY_CONFIG = "config"

        private const val TAG = "VgpsXposedCfg"

        fun uri(): Uri = Uri.parse("content://$AUTHORITY")

        /** 配置 → 快照 JSON。`route` 本身是一段 JSON 字符串，作为字符串字段嵌套。 */
        fun snapshotJson(config: ModuleConfig): String {
            val json = JSONObject()
                .put("enabled", config.enabled)
                .put("paceSecPerKm", config.paceSecPerKm)
                .put("loop", config.loop)
                .put("paused", config.paused)
                .put("rev", config.rev)
                .put("coordMode", config.coordMode)
                .put("route", config.routeJson)
            val lat = config.originLat
            val lng = config.originLng
            if (lat != null && lng != null) {
                json.put("originLat", lat)
                json.put("originLng", lng)
            }
            return json.toString()
        }

        /** 前端卡片用：确认 provider 是否真的能被外部（目标进程）调用。 */
        fun ping(context: Context): Boolean {
            return try {
                val reply = context.applicationContext.contentResolver
                    .call(uri(), METHOD_PING, null, null)
                reply?.getBoolean(KEY_OK) == true
            } catch (t: Throwable) {
                Log.w(TAG, "ping failed: ${t.message}")
                false
            }
        }
    }
}

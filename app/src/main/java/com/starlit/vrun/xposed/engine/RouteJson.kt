package com.starlit.vrun.xposed.engine

import android.util.Log
import org.json.JSONArray

object RouteJson {

    private const val TAG = "VgpsXposedRoute"

    /**
     * 解析配置里的路线 JSON。格式：
     * [{"lat":31.2304,"lng":121.4737}, ...]
     * 兼容 latitude/longitude 键名；解析失败或点数不足时退回内置矩形示例路线。
     */
    fun parse(json: String?): List<GeoPoint> {
        if (json.isNullOrBlank()) {
            Log.w(TAG, "route is empty in config, fallback to built-in demo route (Shanghai)")
            return defaultRoute()
        }
        return try {
            val arr = JSONArray(json)
            val points = ArrayList<GeoPoint>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val lat = if (obj.has("lat")) obj.getDouble("lat") else obj.getDouble("latitude")
                val lng = if (obj.has("lng")) obj.getDouble("lng") else obj.getDouble("longitude")
                points.add(GeoPoint(lat, lng))
            }
            if (points.size < 2) {
                Log.w(TAG, "route has ${points.size} points, fallback to built-in demo route")
                defaultRoute()
            } else {
                Log.i(TAG, "route loaded: ${points.size} points, first=${points.first()}")
                points
            }
        } catch (t: Throwable) {
            Log.w(TAG, "route json invalid (${t.message}), fallback to built-in demo route")
            defaultRoute()
        }
    }

    fun defaultRoute(): List<GeoPoint> = listOf(
        GeoPoint(31.2304, 121.4737),
        GeoPoint(31.2314, 121.4737),
        GeoPoint(31.2314, 121.4750),
        GeoPoint(31.2304, 121.4750),
    )
}

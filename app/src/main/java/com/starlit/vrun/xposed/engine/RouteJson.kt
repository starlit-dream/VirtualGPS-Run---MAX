package com.starlit.vrun.xposed.engine

import android.util.Log
import org.json.JSONArray

object RouteJson {

    private const val TAG = "VgpsXposedRoute"

    /**
     * 解析配置里的路线 JSON。格式：
     * [{"lat":31.2304,"lng":121.4737}, ...]
     * 兼容 latitude/longitude 键名。没有配置、解析失败或点数不足时返回空列表，
     * 由上层决定怎么处理（当前是停在起点不动，见 RouteEngine）。
     */
    fun parse(json: String?): List<GeoPoint> {
        if (json.isNullOrBlank()) {
            Log.w(TAG, "route is empty in config, no route configured")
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
                Log.w(TAG, "route has ${points.size} points (need >=2), no route configured")
                defaultRoute()
            } else {
                Log.i(TAG, "route loaded: ${points.size} points, first=${points.first()}")
                points
            }
        } catch (t: Throwable) {
            Log.w(TAG, "route json invalid (${t.message}), no route configured")
            defaultRoute()
        }
    }

    /**
     * 没有可用路线时返回空列表：不再凭空注入任何演示路线，
     * 否则用户会以为"定位错了"。
     */
    fun defaultRoute(): List<GeoPoint> = emptyList()
}

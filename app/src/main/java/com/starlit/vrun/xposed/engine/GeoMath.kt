package com.starlit.vrun.xposed.engine

import kotlin.math.cos
import kotlin.math.sqrt

data class GeoPoint(val lat: Double, val lng: Double)

data class PlanarPoint(val x: Double, val y: Double) {
    operator fun plus(o: PlanarPoint): PlanarPoint = PlanarPoint(x + o.x, y + o.y)
    operator fun minus(o: PlanarPoint): PlanarPoint = PlanarPoint(x - o.x, y - o.y)
    operator fun times(s: Double): PlanarPoint = PlanarPoint(x * s, y * s)
    operator fun div(s: Double): PlanarPoint = PlanarPoint(x / s, y / s)

    fun length(): Double = sqrt(x * x + y * y)

    fun normalized(): PlanarPoint {
        val len = length()
        return if (len < 1e-12) PlanarPoint(0.0, 0.0) else this / len
    }
}

/**
 * 小范围路线几何工具。把经纬度投影到以路线首点为原点的局部平面（米），
 * 足以满足跑步路线这种公里级场景的精度要求。
 */
object GeoMath {
    const val EARTH_RADIUS_M = 6371000.0

    fun toPlanar(point: GeoPoint, origin: GeoPoint): PlanarPoint {
        val latRad = Math.toRadians(origin.lat)
        val x = Math.toRadians(point.lng - origin.lng) * EARTH_RADIUS_M * cos(latRad)
        val y = Math.toRadians(point.lat - origin.lat) * EARTH_RADIUS_M
        return PlanarPoint(x, y)
    }

    fun toGeo(point: PlanarPoint, origin: GeoPoint): GeoPoint {
        val latRad = Math.toRadians(origin.lat)
        val lng = origin.lng + Math.toDegrees(point.x / (EARTH_RADIUS_M * cos(latRad)))
        val lat = origin.lat + Math.toDegrees(point.y / EARTH_RADIUS_M)
        return GeoPoint(lat, lng)
    }

    fun bearingDeg(a: PlanarPoint, b: PlanarPoint): Double {
        val dx = b.x - a.x
        val dy = b.y - a.y
        return (Math.toDegrees(Math.atan2(dx, dy)) + 360.0) % 360.0
    }
}

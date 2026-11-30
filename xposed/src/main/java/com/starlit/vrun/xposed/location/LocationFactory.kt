package com.starlit.vrun.xposed.location

import android.location.Location
import com.starlit.vrun.xposed.engine.RouteEngine
import kotlin.math.sin

/**
 * 用运动合成引擎构造 Location 对象。
 * provider 名称由调用方传入并原样保留；isMock / isFromMockProvider 恒为 false。
 */
class LocationFactory(private val routeEngine: RouteEngine) {

    fun mockLocation(provider: String, elapsedNanos: Long): Location {
        val state = routeEngine.stateAt(elapsedNanos)
        val loc = Location(provider)
        loc.latitude = state.position.lat
        loc.longitude = state.position.lng
        loc.altitude = 8.0 + 0.4 * sin(elapsedNanos / 1e9 * 2.0)
        loc.bearing = state.headingDeg.toFloat()
        loc.speed = state.speedMps.toFloat()
        loc.accuracy = 3.0f
        loc.time = System.currentTimeMillis()
        loc.elapsedRealtimeNanos = elapsedNanos
        forceNotMock(loc)
        return loc
    }

    private fun forceNotMock(loc: Location) {
        try {
            val clazz = Location::class.java
            runCatching {
                val f = clazz.getDeclaredField("mIsMock")
                f.isAccessible = true
                f.setBoolean(loc, false)
            }
            runCatching {
                val f = clazz.getDeclaredField("mIsFromMockProvider")
                f.isAccessible = true
                f.setBoolean(loc, false)
            }
        } catch (_: Throwable) {
        }
    }
}

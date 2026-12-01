package com.starlit.vrun.xposed.location

import android.location.Location
import android.os.Build
import android.os.Bundle
import com.starlit.vrun.xposed.config.LiveConfig
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 用运动合成引擎构造 Location 对象。
 *
 * - provider 名称由调用方传入并原样保留；isMock / isFromMockProvider 恒为 false；
 * - 精度、海拔、卫星数、信噪比以及 API 26+ 速度/方向/垂直精度采用连续均值回归演化，
 *   避免固定常数特征被风控识别。
 */
class LocationFactory(private val liveConfig: LiveConfig) {

    private var horizontalAccuracyMeters = 2.6f
    private var altitudeMeters = 42.0
    private var verticalAccuracyMetersState = 3.6f
    private var speedAccuracyMetersPerSecondState = 0.25f
    private var bearingAccuracyDegreesState = 2.9f
    private var meanCn0State = 38.5f
    private var satelliteCount = 12
    private var lastSampleMs = 0L
    private var lastSatelliteChangeMs = 0L

    @Synchronized
    fun mockLocation(provider: String, elapsedNanos: Long): Location {
        val state = liveConfig.stateAt(elapsedNanos)
        val nowMs = elapsedNanos / 1_000_000L
        val dtSec = if (lastSampleMs == 0L) 0f else ((nowMs - lastSampleMs) / 1000f).coerceIn(0f, 5f)
        lastSampleMs = nowMs
        evolveMetadata(nowMs, dtSec)

        val loc = Location(provider)
        loc.latitude = state.position.lat
        loc.longitude = state.position.lng
        loc.altitude = altitudeMeters
        loc.bearing = state.headingDeg.toFloat()
        loc.speed = state.speedMps.toFloat()
        loc.accuracy = horizontalAccuracyMeters
        loc.time = System.currentTimeMillis()
        loc.elapsedRealtimeNanos = elapsedNanos

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            loc.verticalAccuracyMeters = verticalAccuracyMetersState
            loc.speedAccuracyMetersPerSecond = speedAccuracyMetersPerSecondState
            loc.bearingAccuracyDegrees = bearingAccuracyDegreesState
        }

        // 不少国内定位 SDK 用 extras 里的卫星数与信噪比判断"GPS 信号弱"，动态演化更贴近真实芯片。
        val maxCn0 = (meanCn0State + 5.5f + Random.nextFloat() * 2.5f).coerceAtMost(49.0f)
        loc.extras = Bundle().apply {
            putInt("satellites", satelliteCount)
            putFloat("meanCn0", meanCn0State)
            putFloat("maxCn0", maxCn0)
        }
        forceNotMock(loc)
        return loc
    }

    private fun evolveMetadata(nowMs: Long, dtSec: Float) {
        if (dtSec <= 0f) return
        horizontalAccuracyMeters = evolveValue(horizontalAccuracyMeters, 2.8f, 0.10f, 0.16f, 1.7f, 5.2f, dtSec)
        altitudeMeters = evolveValue(altitudeMeters.toFloat(), 42.0f, 0.025f, 0.15f, 36.0f, 48.0f, dtSec).toDouble()
        verticalAccuracyMetersState = evolveValue(verticalAccuracyMetersState, 3.8f, 0.08f, 0.20f, 2.4f, 6.8f, dtSec)
        speedAccuracyMetersPerSecondState = evolveValue(
            speedAccuracyMetersPerSecondState, 0.26f, 0.12f, 0.02f, 0.12f, 0.50f, dtSec
        )
        bearingAccuracyDegreesState = evolveValue(bearingAccuracyDegreesState, 3.2f, 0.08f, 0.22f, 1.6f, 7.5f, dtSec)
        meanCn0State = evolveValue(meanCn0State, 38.5f, 0.08f, 0.35f, 33.5f, 43.0f, dtSec)

        if (nowMs - lastSatelliteChangeMs >= 5_000L) {
            lastSatelliteChangeMs = nowMs
            satelliteCount = (satelliteCount + Random.nextInt(-1, 2)).coerceIn(8, 16)
        }
    }

    private fun evolveValue(
        current: Float,
        target: Float,
        meanReversion: Float,
        noiseScale: Float,
        minimum: Float,
        maximum: Float,
        dtSec: Float,
    ): Float {
        val retention = (1.0 - meanReversion.toDouble()).pow(dtSec.toDouble())
        val denom = 1.0 - (1.0 - meanReversion) * (1.0 - meanReversion)
        val noiseFactor = if (denom > 1e-9) sqrt(((1.0 - retention * retention) / denom).coerceAtLeast(0.0)) else 1.0
        val u1 = Random.nextDouble().coerceAtLeast(1e-12)
        val u2 = Random.nextDouble()
        val gaussian = sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
        val next = current + (target - current) * (1.0 - retention).toFloat() +
            (gaussian * noiseScale * noiseFactor).toFloat()
        return next.coerceIn(minimum, maximum)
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

package com.starlit.vrun.xposed.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * 折线路线引擎：
 * 1. 全顶点（含闭环首尾端点接缝）自适应二次贝塞尔曲线化，消除生硬拐角与换圈尖角；
 * 2. 全路线约 2.5 米等距重采样，并预计算各点局部曲率用于弯道自然降速；
 * 3. 多尺度速度浮动（起跑加速 + 短/中/长周期配速浮动 + 弯道降速），距离严格单调递增；
 * 4. 闭环时每圈给一个有界平滑偏移，避免每圈轨迹完全重合，同时不会随圈数无限漂移。
 *
 * 路线为空时不做任何插值：位置固定在 [holdOrigin]（没有配置起点时用 0,0），
 * 速度恒为 0，由上层负责提示用户。
 */
class RouteEngine(
    route: List<GeoPoint>,
    private val loop: Boolean,
    private val paceSecPerKm: Int,
    private val startNanos: Long = 0L,
    holdOrigin: GeoPoint? = null,
    private val initialDistanceM: Double = 0.0,
) {
    companion object {
        private const val RESAMPLE_STEP_M = 2.5
        private const val MAX_CORNER_CUT_M = 12.0
        private const val MIN_CORNER_CUT_M = 0.4
        private const val LAP_OFFSET_X_M = 1.2
        private const val LAP_OFFSET_Y_M = 0.8
        private const val START_RAMP_SEC = 3.0
    }

    data class RouteState(
        val elapsedNanos: Long,
        val position: GeoPoint,
        val headingDeg: Double,
        val speedMps: Double,
        val lap: Int,
        val distanceM: Double = 0.0,
    )

    private val origin: GeoPoint
    private val sampled: List<PlanarPoint>
    private val cum: DoubleArray
    private val curvatures: DoubleArray
    private val totalM: Double

    /** 随机初相，避免每次开跑的速度起伏曲线完全一致。 */
    private val p1 = Random.nextDouble(0.0, 2.0 * PI)
    private val p2 = Random.nextDouble(0.0, 2.0 * PI)
    private val p3 = Random.nextDouble(0.0, 2.0 * PI)
    private val p4 = Random.nextDouble(0.0, 2.0 * PI)

    /** 增量积分状态，确保带弯道降速与多尺度浮动的速度曲线与位移严格自洽。 */
    private val progressLock = Any()
    private var integratedNanos: Long = startNanos
    private var integratedDistanceM: Double = initialDistanceM.coerceAtLeast(0.0)
    private var lastComputedSpeedMps: Double = 0.0

    /** 没有路线时的固定位置；非 null 表示当前处于"原地不动"状态。 */
    private val holdPoint: GeoPoint?

    init {
        if (route.isEmpty()) {
            holdPoint = holdOrigin ?: GeoPoint(0.0, 0.0)
            origin = holdPoint
            sampled = emptyList()
            cum = DoubleArray(0)
            curvatures = DoubleArray(0)
            totalM = 0.0
        } else {
            holdPoint = null
            origin = route.first()
            val planar = route.map { GeoMath.toPlanar(it, origin) }
            val curved = curvePolyline(planar, loop)
            sampled = resample(curved, RESAMPLE_STEP_M)
            cum = cumulative(sampled)
            curvatures = computeCurvatures(sampled, loop)
            totalM = if (cum.isEmpty()) 0.0 else cum[cum.size - 1]
        }
    }

    /** 没有路线时位置固定在起点、速度为 0。 */
    val isHolding: Boolean get() = holdPoint != null

    fun stateAt(elapsedNanos: Long): RouteState {
        holdPoint?.let { hold ->
            return RouteState(
                elapsedNanos = elapsedNanos,
                position = hold,
                headingDeg = 0.0,
                speedMps = 0.0,
                lap = 0,
                distanceM = 0.0,
            )
        }

        val baseSpeed = 1000.0 / paceSecPerKm.coerceIn(120, 900)
        val (distance, speed) = synchronized(progressLock) {
            val clampedNow = max(elapsedNanos, integratedNanos)
            val dtTotal = (clampedNow - integratedNanos) / 1e9
            if (dtTotal > 0.0) {
                // 按不大于 0.5s 的子步长积分，兼顾长时间跳变与高频查询的平滑性。
                val steps = max(1, ceil(dtTotal / 0.5).toInt()).coerceAtMost(240)
                val stepDt = dtTotal / steps
                var simNanos = integratedNanos
                for (i in 0 until steps) {
                    val midSec = ((simNanos - startNanos).coerceAtLeast(0L) / 1e9) + stepDt * 0.5
                    val curD = if (loop && totalM > 0.0) integratedDistanceM % totalM else integratedDistanceM.coerceAtMost(totalM)
                    val v = speedAt(midSec, baseSpeed, curD)
                    integratedDistanceM += v * stepDt
                    lastComputedSpeedMps = v
                    simNanos += (stepDt * 1e9).toLong()
                }
                integratedNanos = clampedNow
            } else if (lastComputedSpeedMps == 0.0) {
                val tSec = (clampedNow - startNanos).coerceAtLeast(0L) / 1e9
                val curD = if (loop && totalM > 0.0) integratedDistanceM % totalM else integratedDistanceM.coerceAtMost(totalM)
                lastComputedSpeedMps = speedAt(tSec, baseSpeed, curD)
            }
            integratedDistanceM to lastComputedSpeedMps
        }

        // 非闭环：跑完全程后停在终点。
        if (!loop && distance >= totalM) {
            val last = sampled.lastOrNull() ?: PlanarPoint(0.0, 0.0)
            val heading = if (sampled.size >= 2) {
                GeoMath.bearingDeg(sampled[sampled.size - 2], last)
            } else {
                0.0
            }
            return RouteState(
                elapsedNanos = elapsedNanos,
                position = GeoMath.toGeo(last, origin),
                headingDeg = heading,
                speedMps = 0.0,
                lap = 0,
                distanceM = totalM,
            )
        }

        val lap = if (loop && totalM > 0.0) (distance / totalM).toInt() else 0
        val d = if (loop) {
            if (totalM <= 0.0) 0.0 else distance % totalM
        } else {
            distance.coerceAtMost(totalM)
        }
        val (pt, heading) = pointAt(d)
        // 用连续圈数的有界正弦偏移替代线性累加，既避免每圈完全重合，
        // 又保证多圈后始终留在赛道 ±1.2m 范围内且换圈无瞬移跳变。
        val offsetPt = if (loop && totalM > 0.0) {
            val continuousLap = distance / totalM
            val ox = LAP_OFFSET_X_M * sin(continuousLap * 1.7)
            val oy = LAP_OFFSET_Y_M * sin(continuousLap * 1.3)
            PlanarPoint(pt.x + ox, pt.y + oy)
        } else {
            pt
        }
        return RouteState(
            elapsedNanos = elapsedNanos,
            position = GeoMath.toGeo(offsetPt, origin),
            headingDeg = heading,
            speedMps = speed.coerceAtLeast(0.0),
            lap = lap,
            distanceM = distance,
        )
    }

    /**
     * 多尺度自然速度模型：
     * - 起跑前 3 秒柔和加速（从 55% 平滑过渡到 100%，续跑时不重复起跑）；
     * - 短周期步伐/呼吸波动（~4.3s、~11s）+ 中长周期自然配速起伏（~43s、~107s），总体约 ±10%；
     * - 弯道曲率降速（急弯最多降速约 18%，直道自动恢复）。
     */
    private fun speedAt(tSec: Double, baseSpeed: Double, distOnLap: Double): Double {
        val ramp = if (initialDistanceM > 1.0 || tSec >= START_RAMP_SEC) {
            1.0
        } else {
            val u = (tSec / START_RAMP_SEC).coerceIn(0.0, 1.0)
            0.55 + 0.45 * (u * u * (3.0 - 2.0 * u))
        }

        val wave = 1.0 +
            0.032 * sin(2.0 * PI * tSec / 11.3 + p1) +
            0.018 * sin(2.0 * PI * tSec / 4.3 + p2) +
            0.042 * sin(2.0 * PI * tSec / 43.0 + p3) +
            0.030 * sin(2.0 * PI * tSec / 107.0 + p4)

        val turnPenalty = (curvatureAt(distOnLap) * 0.20).coerceIn(0.0, 0.18)
        return (baseSpeed * ramp * wave * (1.0 - turnPenalty)).coerceAtLeast(baseSpeed * 0.5)
    }

    private fun curvatureAt(d: Double): Double {
        if (curvatures.isEmpty() || cum.size < 2) return 0.0
        val dist = d.coerceIn(0.0, totalM)
        var lo = 0
        var hi = cum.size - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) / 2
            if (cum[mid] <= dist) lo = mid else hi = mid
        }
        val segLen = cum[hi] - cum[lo]
        val frac = if (segLen <= 1e-12) 0.0 else (dist - cum[lo]) / segLen
        return curvatures[lo] + (curvatures[hi] - curvatures[lo]) * frac
    }

    private fun pointAt(d: Double): Pair<PlanarPoint, Double> {
        if (sampled.isEmpty()) return PlanarPoint(0.0, 0.0) to 0.0
        if (sampled.size == 1) return sampled[0] to 0.0

        val dist = d.coerceIn(0.0, totalM)
        if (dist <= 0.0) return sampled[0] to GeoMath.bearingDeg(sampled[0], sampled[1])
        if (dist >= totalM) {
            return sampled.last() to GeoMath.bearingDeg(sampled[sampled.size - 2], sampled.last())
        }

        var lo = 0
        var hi = cum.size - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) / 2
            if (cum[mid] <= dist) lo = mid else hi = mid
        }
        val segLen = cum[hi] - cum[lo]
        val frac = if (segLen <= 1e-12) 0.0 else (dist - cum[lo]) / segLen
        val p0 = sampled[lo]
        val p1 = sampled[hi]
        val pt = PlanarPoint(p0.x + (p1.x - p0.x) * frac, p0.y + (p1.y - p0.y) * frac)
        return pt to GeoMath.bearingDeg(p0, p1)
    }

    /**
     * 路线顶点与端点曲线化：
     * - 闭环路线先去除首尾重合点，将包含起点/终点接缝在内的所有顶点按环形做自适应二次贝塞尔圆滑，
     *   再回到曲线首点闭合，彻底消除首尾接缝的尖角；
     * - 非闭环路线对所有中间顶点做自适应二次贝塞尔曲线化，并在相邻折线段较短时自动缩放切距，
     *   保证曲线绝不自交或偏离原始道路。
     */
    private fun curvePolyline(rawPts: List<PlanarPoint>, isLoop: Boolean): List<PlanarPoint> {
        val pts = deduplicateConsecutive(rawPts)
        if (pts.size < 2) return pts

        if (isLoop) {
            val ring = if (pts.size >= 3 && (pts.last() - pts.first()).length() < 0.5) {
                pts.dropLast(1)
            } else {
                pts
            }
            if (ring.size < 3) return closeLoop(ring)

            val out = ArrayList<PlanarPoint>()
            val n = ring.size
            for (i in 0 until n) {
                val prev = ring[(i - 1 + n) % n]
                val curr = ring[i]
                val next = ring[(i + 1) % n]
                appendBezierCorner(out, prev, curr, next)
            }
            if (out.isNotEmpty() && (out.last() - out.first()).length() > 1e-6) {
                out.add(out.first())
            }
            return out
        }

        if (pts.size == 2) return pts
        val out = ArrayList<PlanarPoint>()
        out.add(pts.first())
        for (i in 1 until pts.size - 1) {
            appendBezierCorner(out, pts[i - 1], pts[i], pts[i + 1])
        }
        out.add(pts.last())
        return out
    }

    /** 在顶点 b 处按前后段长与转角大小自适应切出切点 t1/t2，用二次贝塞尔曲线平滑过渡。 */
    private fun appendBezierCorner(
        out: MutableList<PlanarPoint>,
        a: PlanarPoint,
        b: PlanarPoint,
        c: PlanarPoint,
    ) {
        val segIn = b - a
        val segOut = c - b
        val lenIn = segIn.length()
        val lenOut = segOut.length()
        if (lenIn < 1e-6 || lenOut < 1e-6) {
            out.add(b)
            return
        }

        val u1 = segIn / lenIn
        val u2 = segOut / lenOut
        val dot = (u1.x * u2.x + u1.y * u2.y).coerceIn(-1.0, 1.0)
        // 几乎共线时无需插入额外弧段
        if (dot > 0.9995) {
            out.add(b)
            return
        }

        val turnAngle = acos(dot) // 0..PI，越大转弯越急
        val adaptiveCut = (MAX_CORNER_CUT_M * (0.45 + 0.55 * (turnAngle / PI)))
            .coerceAtMost(min(lenIn, lenOut) * 0.42)
        if (adaptiveCut < MIN_CORNER_CUT_M) {
            out.add(b)
            return
        }

        val t1 = b - u1 * adaptiveCut
        val t2 = b + u2 * adaptiveCut
        val approxArcLen = adaptiveCut * 2.0
        val steps = max(4, ceil(approxArcLen / 0.8).toInt()).coerceAtMost(24)

        for (k in 0..steps) {
            val s = k.toDouble() / steps
            val inv = 1.0 - s
            val px = inv * inv * t1.x + 2.0 * inv * s * b.x + s * s * t2.x
            val py = inv * inv * t1.y + 2.0 * inv * s * b.y + s * s * t2.y
            val pt = PlanarPoint(px, py)
            if (out.isEmpty() || (out.last() - pt).length() > 1e-6) {
                out.add(pt)
            }
        }
    }

    private fun deduplicateConsecutive(pts: List<PlanarPoint>): List<PlanarPoint> {
        if (pts.size < 2) return pts
        val out = ArrayList<PlanarPoint>(pts.size)
        for (pt in pts) {
            if (out.isEmpty() || (out.last() - pt).length() > 1e-3) {
                out.add(pt)
            }
        }
        return out
    }

    /** 预计算每个采样点处归一化转角强度（0 = 直线，1 = 急弯），用于弯道降速。 */
    private fun computeCurvatures(pts: List<PlanarPoint>, isLoop: Boolean): DoubleArray {
        val n = pts.size
        val result = DoubleArray(n)
        if (n < 3) return result
        val window = 2
        for (i in 0 until n) {
            val prevIdx = if (isLoop) (i - window + n) % n else (i - window).coerceAtLeast(0)
            val nextIdx = if (isLoop) (i + window) % n else (i + window).coerceAtMost(n - 1)
            if (prevIdx == i || nextIdx == i) continue
            val v1 = (pts[i] - pts[prevIdx]).normalized()
            val v2 = (pts[nextIdx] - pts[i]).normalized()
            if (v1.length() < 0.5 || v2.length() < 0.5) continue
            val dot = (v1.x * v2.x + v1.y * v2.y).coerceIn(-1.0, 1.0)
            val angle = acos(dot)
            // 约 45° 以上弯道接近满降速权重
            result[i] = (angle / (PI / 4.0)).coerceIn(0.0, 1.0)
        }
        return result
    }

    private fun resample(pts: List<PlanarPoint>, step: Double): List<PlanarPoint> {
        if (pts.size < 2 || step <= 0.0) return pts
        val total = polylineLength(pts)
        if (total <= 0.0) return pts

        val out = ArrayList<PlanarPoint>()
        var d = 0.0
        while (d <= total + 1e-9) {
            out.add(pointAtDistanceOnPolyline(pts, d))
            d += step
        }
        if ((out.last() - pts.last()).length() > 1e-6) {
            out.add(pts.last())
        }
        return out
    }

    private fun pointAtDistanceOnPolyline(pts: List<PlanarPoint>, d: Double): PlanarPoint {
        if (pts.isEmpty()) return PlanarPoint(0.0, 0.0)
        if (pts.size == 1 || d <= 0.0) return pts.first()
        var remaining = d
        for (i in 0 until pts.size - 1) {
            val seg = pts[i + 1] - pts[i]
            val len = seg.length()
            if (len <= 1e-12) continue
            if (remaining <= len) return pts[i] + seg.normalized() * remaining
            remaining -= len
        }
        return pts.last()
    }

    private fun polylineLength(pts: List<PlanarPoint>): Double {
        var total = 0.0
        for (i in 0 until pts.size - 1) {
            total += (pts[i + 1] - pts[i]).length()
        }
        return total
    }

    private fun cumulative(pts: List<PlanarPoint>): DoubleArray {
        val c = DoubleArray(pts.size)
        var acc = 0.0
        for (i in pts.indices) {
            c[i] = acc
            if (i < pts.size - 1) {
                acc += (pts[i + 1] - pts[i]).length()
            }
        }
        return c
    }

    private fun closeLoop(pts: List<PlanarPoint>): List<PlanarPoint> {
        if (pts.size < 2) return pts
        if ((pts.last() - pts.first()).length() < 1e-9) return pts
        return pts + pts.first()
    }
}

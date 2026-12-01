package com.starlit.vrun.xposed.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 折线路线引擎：
 * 1. 顶点处用定长圆弧做圆角；
 * 2. 全路线约 3 米等距重采样；
 * 3. 闭环时每圈给一个有界平滑偏移，避免每圈轨迹完全重合，同时不会随圈数无限漂移；
 * 4. 用单调时钟推进，输出位置、朝向、速度与累计距离。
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
        private const val RESAMPLE_STEP_M = 3.0
        private const val CORNER_RADIUS_M = 3.0
        private const val LAP_OFFSET_X_M = 1.2
        private const val LAP_OFFSET_Y_M = 0.8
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
    private val totalM: Double

    /** 没有路线时的固定位置；非 null 表示当前处于"原地不动"状态。 */
    private val holdPoint: GeoPoint?

    init {
        if (route.isEmpty()) {
            holdPoint = holdOrigin ?: GeoPoint(0.0, 0.0)
            origin = holdPoint
            sampled = emptyList()
            cum = DoubleArray(0)
            totalM = 0.0
        } else {
            holdPoint = null
            origin = route.first()
            val planar = route.map { GeoMath.toPlanar(it, origin) }
            val rounded = roundedPolyline(planar, CORNER_RADIUS_M)
            val closed = if (loop) closeLoop(rounded) else rounded
            sampled = resample(closed, RESAMPLE_STEP_M)
            cum = cumulative(sampled)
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

        val t = (elapsedNanos - startNanos).coerceAtLeast(0L) / 1e9
        val baseSpeed = 1000.0 / paceSecPerKm.coerceIn(120, 900)

        // 温和的速度波动，且保证速度恒为正、距离单调递增。
        val w1 = 2.0 * PI / 9.0
        val w2 = 2.0 * PI / 3.7
        val a1 = 0.04
        val a2 = 0.02
        val speed = baseSpeed * (1.0 + a1 * sin(w1 * t) + a2 * sin(w2 * t))
        val deltaDistance = baseSpeed * (
            t
                + a1 / w1 * (1.0 - cos(w1 * t))
                + a2 / w2 * (1.0 - cos(w2 * t))
            )
        val distance = initialDistanceM.coerceAtLeast(0.0) + deltaDistance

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
        // 用连续圈数的有界正弦/余弦偏移替代线性累加，既避免每圈完全重合，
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

    private fun roundedPolyline(pts: List<PlanarPoint>, radius: Double): List<PlanarPoint> {
        if (pts.size < 3 || radius <= 0.0) return pts

        val out = ArrayList<PlanarPoint>()
        out.add(pts.first())
        for (i in 1 until pts.size - 1) {
            val a = pts[i - 1]
            val b = pts[i]
            val c = pts[i + 1]
            val segIn = b - a
            val segOut = c - b
            val lenIn = segIn.length()
            val lenOut = segOut.length()
            val r = min(radius, min(lenIn, lenOut) / 2.0)
            if (lenIn < 1e-9 || lenOut < 1e-9 || r < 0.3) {
                out.add(b)
                continue
            }

            val u1 = segIn / lenIn
            val u2 = segOut / lenOut
            val dot = u1.x * u2.x + u1.y * u2.y
            if (dot > 0.9999) {
                out.add(b)
                continue
            }

            val t1 = b - u1 * r
            val t2 = b + u2 * r
            val n1 = PlanarPoint(-u1.y, u1.x)
            val n2 = PlanarPoint(-u2.y, u2.x)
            val d = t2 - t1
            val det = n1.x * (-n2.y) - (-n2.x) * n1.y
            if (abs(det) < 1e-12) {
                out.add(b)
                continue
            }

            val s = (d.x * (-n2.y) - (-n2.x) * d.y) / det
            val center = t1 + n1 * s
            val rArc = (t1 - center).length()
            if (rArc < 1e-6) {
                out.add(b)
                continue
            }

            val startAngle = atan2(t1.y - center.y, t1.x - center.x)
            val endAngle = atan2(t2.y - center.y, t2.x - center.x)
            var sweep = endAngle - startAngle
            while (sweep > PI) sweep -= 2 * PI
            while (sweep < -PI) sweep += 2 * PI

            out.add(t1)
            val steps = max(1, ceil(abs(sweep) * rArc / 0.75).toInt())
            for (k in 1..steps) {
                val ang = startAngle + sweep * k / steps
                out.add(center + PlanarPoint(cos(ang), sin(ang)) * rArc)
            }
        }
        out.add(pts.last())
        return out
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

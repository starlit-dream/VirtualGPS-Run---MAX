package com.starlit.vrun.xposed.engine

import com.starlit.vrun.xposed.config.LiveConfig
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 多路运动信号合成器，所有通道共用同一个单调时间基准
 * （由调用方传入 SystemClock.elapsedRealtimeNanos()）。
 *
 * - 重力矢量   = 由旋转矢量四元数旋出的机体系重力分量
 * - 线性加速度 = 机体系前向/侧向加速度 + 随步频浮动的每步高斯冲击 + 噪声
 * - 加速度计   = 重力矢量 + 线性加速度（按构造与 GRAVITY / LINEAR_ACCELERATION 自洽）
 * - 陀螺仪     = 偏航角速度 + 摆臂微幅俯仰/横滚角速度 + 零偏 + 噪声
 * - 旋转矢量   = 对陀螺积分得到的四元数（同步覆盖 ROTATION_VECTOR / GAME_ROTATION_VECTOR）
 * - 步数       = 随实时速度联动并带自然步频浮动（慢周期漂移 + 步间微小随机抖动），
 *                DETECTOR 与 COUNTER 独立消费
 *
 * 线程安全：多路传感器与步数定时器可能并发调用，内部统一加锁并对 5ms 内的连续采样复用
 * 同一帧运动学状态，避免极小 dt 引发导数尖峰。
 */
class MotionSynth(
    private val liveConfig: LiveConfig,
) {
    companion object {
        private const val GRAVITY = 9.80665
        private const val PITCH_DEG = 8.0

        private val GYRO_BIAS = doubleArrayOf(0.0015, -0.0008, 0.001)

        private const val ACCEL_NOISE = 0.06
        private const val GYRO_NOISE = 0.003

        private const val STEP_IMPULSE_AMP = 3.0
        private const val STEP_IMPULSE_SIGMA_S = 0.014
        private const val STEP_IMPULSE_SUPPORT_S = 0.06

        /** 5ms 内到达的多路传感器共享同一帧运动学计算，避免 dt 趋近 0 产生导数抖动。 */
        private const val MIN_SYNTH_INTERVAL_NANOS = 5_000_000L
    }

    data class Frame(
        val elapsedNanos: Long,
        val accel: FloatArray,
        val gravity: FloatArray,
        val linearAccel: FloatArray,
        val gyro: FloatArray,
        val rotationVector: FloatArray,
        val stepDetected: Boolean,
        val stepCounter: Int,
    )

    private val random = Random.Default
    private val cadencePhase1 = random.nextDouble(0.0, 2.0 * PI)
    private val cadencePhase2 = random.nextDouble(0.0, 2.0 * PI)

    private var lastNanos: Long? = null
    private var lastFrame: Frame? = null
    private var lastHeadingDeg: Double? = null
    private var lastSpeedMps: Double? = null

    private var quat = doubleArrayOf(0.0, 0.0, 0.0, 1.0)
    private var quatInitialized = false

    private var stepCounter = 0
    private var pendingStepDetections = 0
    private var lastStepNanos = Long.MIN_VALUE
    private var nextStepIntervalNanos = 0L
    private var lastStepCenterNanos = Long.MIN_VALUE
    private var currentImpulseAmp = STEP_IMPULSE_AMP

    @Synchronized
    fun synthesize(elapsedNanos: Long): Frame {
        val state = liveConfig.stateAt(elapsedNanos)
        val paused = liveConfig.isPaused()
        val holding = !liveConfig.hasRoute()

        if (!paused && !holding) {
            advanceSteps(elapsedNanos, liveConfig.paceSecPerKm(), state.speedMps)
        }

        val cached = lastFrame
        val prevNanos = lastNanos
        if (cached != null && prevNanos != null &&
            elapsedNanos - prevNanos in 0 until MIN_SYNTH_INTERVAL_NANOS
        ) {
            return cached.copy(
                elapsedNanos = elapsedNanos,
                stepDetected = pendingStepDetections > 0,
                stepCounter = stepCounter,
            )
        }

        val dt = if (prevNanos == null) {
            0.0
        } else {
            (elapsedNanos - prevNanos).coerceAtLeast(0L) / 1e9
        }
        lastNanos = elapsedNanos

        if (paused || holding) {
            return synthesizePaused(elapsedNanos, state).also { lastFrame = it }
        }

        val headingRad = Math.toRadians(state.headingDeg)
        val yawRate = if (lastHeadingDeg != null && dt > 0.0) {
            angleDiffRad(headingRad, Math.toRadians(lastHeadingDeg!!)) / dt
        } else {
            0.0
        }
        lastHeadingDeg = state.headingDeg

        val forwardAccel = if (lastSpeedMps != null && dt > 0.0) {
            (state.speedMps - lastSpeedMps!!) / dt
        } else {
            0.0
        }
        lastSpeedMps = state.speedMps
        val lateralAccel = state.speedMps * yawRate

        val pitch = Math.toRadians(PITCH_DEG)
        // 叠加与步频联动的轻微摆臂俯仰/横滚角速度，避免直道跑步时陀螺仪几乎是一条直线。
        val stepPhase = currentStepPhase(elapsedNanos)
        val armSwingPitchRate = 0.22 * cos(stepPhase)
        val armSwingRollRate = 0.12 * sin(stepPhase * 0.5)
        val omegaBody = doubleArrayOf(
            -yawRate * sin(pitch) + armSwingRollRate,
            armSwingPitchRate,
            yawRate * cos(pitch),
        )

        if (!quatInitialized) {
            quat = fromYawPitch(headingRad, pitch)
            quatInitialized = true
        } else if (dt > 0.0) {
            integrateGyro(omegaBody, dt)
        }

        // 重力方向直接由积分出的四元数旋转得到，保证与旋转矢量自洽。
        val gravityBody = rotateVector(doubleArrayOf(0.0, 0.0, -GRAVITY), conjugate(quat))
        val stepImpulse = stepImpulseAt(elapsedNanos)

        val gravity = FloatArray(3) { i -> gravityBody[i].toFloat() }
        // 真实跑步时垂直方向（沿重力轴）产生与步频同步的连续起伏波（波峰约 +5~7 m/s²），
        // 确保使用加速度计波峰检测计步的 App 在任意采样率（20Hz~100Hz）下都能准确计步。
        val verticalBounce = currentImpulseAmp * 1.65 * sin(stepPhase) +
            currentImpulseAmp * 0.45 * sin(2.0 * stepPhase - 0.6) +
            stepImpulse * 0.5
        val linearAccel = floatArrayOf(
            (forwardAccel + 0.35 * verticalBounce + gauss(ACCEL_NOISE)).toFloat(),
            (lateralAccel + 0.45 * sin(stepPhase * 0.5) + gauss(ACCEL_NOISE)).toFloat(),
            (-verticalBounce + gauss(ACCEL_NOISE * 0.5)).toFloat(),
        )
        val accel = floatArrayOf(
            gravity[0] + linearAccel[0],
            gravity[1] + linearAccel[1],
            gravity[2] + linearAccel[2],
        )

        val gyro = FloatArray(3)
        for (i in 0 until 3) {
            gyro[i] = (omegaBody[i] + GYRO_BIAS[i] + gauss(GYRO_NOISE)).toFloat()
        }

        val rotationVector = FloatArray(4)
        for (i in 0 until 4) {
            rotationVector[i] = quat[i].toFloat()
        }

        return Frame(
            elapsedNanos = elapsedNanos,
            accel = accel,
            gravity = gravity,
            linearAccel = linearAccel,
            gyro = gyro,
            rotationVector = rotationVector,
            stepDetected = pendingStepDetections > 0,
            stepCounter = stepCounter,
        ).also { lastFrame = it }
    }

    /**
     * 专供 STEP_DETECTOR 消费：推进步频并消耗一次未派发的步数触发，
     * 避免被加速度计/陀螺仪高频回调提前吞掉。
     */
    @Synchronized
    fun consumeStepDetection(elapsedNanos: Long): Boolean {
        liveConfig.refresh()
        if (!liveConfig.isEnabled() || liveConfig.isPaused() || !liveConfig.hasRoute()) {
            pausedStepState(elapsedNanos)
            return false
        }
        val state = liveConfig.stateAt(elapsedNanos)
        advanceSteps(elapsedNanos, liveConfig.paceSecPerKm(), state.speedMps)
        if (pendingStepDetections > 0) {
            pendingStepDetections--
            return true
        }
        return false
    }

    /** 专供 STEP_COUNTER 读取当前单调累计步数。 */
    @Synchronized
    fun currentStepCounter(elapsedNanos: Long): Int {
        liveConfig.refresh()
        if (!liveConfig.isEnabled() || liveConfig.isPaused() || !liveConfig.hasRoute()) {
            pausedStepState(elapsedNanos)
            return stepCounter
        }
        val state = liveConfig.stateAt(elapsedNanos)
        advanceSteps(elapsedNanos, liveConfig.paceSecPerKm(), state.speedMps)
        return stepCounter
    }

    private fun synthesizePaused(elapsedNanos: Long, state: RouteEngine.RouteState): Frame {
        // 暂停/没有路线时冻结导数状态，恢复后不会用暂停前的大间隔计算 dt 产生加速度尖峰。
        lastHeadingDeg = null
        lastSpeedMps = null

        val pitch = Math.toRadians(PITCH_DEG)
        if (!quatInitialized) {
            quat = fromYawPitch(Math.toRadians(state.headingDeg), pitch)
            quatInitialized = true
        }
        val gravityBody = rotateVector(doubleArrayOf(0.0, 0.0, -GRAVITY), conjugate(quat))
        val gravity = FloatArray(3) { i -> gravityBody[i].toFloat() }
        val linearAccel = floatArrayOf(
            gauss(ACCEL_NOISE).toFloat(),
            gauss(ACCEL_NOISE).toFloat(),
            gauss(ACCEL_NOISE * 0.5).toFloat(),
        )
        val accel = floatArrayOf(
            gravity[0] + linearAccel[0],
            gravity[1] + linearAccel[1],
            gravity[2] + linearAccel[2],
        )

        val gyro = FloatArray(3)
        for (i in 0 until 3) {
            gyro[i] = (GYRO_BIAS[i] + gauss(GYRO_NOISE)).toFloat()
        }

        val rotationVector = FloatArray(4)
        for (i in 0 until 4) {
            rotationVector[i] = quat[i].toFloat()
        }

        pausedStepState(elapsedNanos)
        return Frame(
            elapsedNanos = elapsedNanos,
            accel = accel,
            gravity = gravity,
            linearAccel = linearAccel,
            gyro = gyro,
            rotationVector = rotationVector,
            stepDetected = false,
            stepCounter = stepCounter,
        )
    }

    private fun advanceSteps(elapsedNanos: Long, paceSecPerKm: Int, speedMps: Double) {
        if (lastStepNanos == Long.MIN_VALUE) {
            lastStepNanos = elapsedNanos
            nextStepIntervalNanos = sampleStepIntervalNanos(elapsedNanos, paceSecPerKm, speedMps)
            lastStepCenterNanos = elapsedNanos - (STEP_IMPULSE_SUPPORT_S * 1e9).toLong()
            return
        }
        if (nextStepIntervalNanos <= 0L) {
            nextStepIntervalNanos = sampleStepIntervalNanos(elapsedNanos, paceSecPerKm, speedMps)
        }

        while (elapsedNanos - lastStepNanos >= nextStepIntervalNanos) {
            lastStepNanos += nextStepIntervalNanos
            lastStepCenterNanos = lastStepNanos
            // 每步落地冲击幅度带轻微浮动，贴近左右脚发力差异。
            currentImpulseAmp = STEP_IMPULSE_AMP * (0.88 + random.nextDouble() * 0.24)
            stepCounter++
            if (pendingStepDetections < 4) {
                pendingStepDetections++
            }
            nextStepIntervalNanos = sampleStepIntervalNanos(lastStepNanos, paceSecPerKm, speedMps)
        }
    }

    private fun pausedStepState(elapsedNanos: Long) {
        // 暂停时不推进步频相位，恢复后从当前时刻重新计步，避免一次补发大量步数。
        lastStepNanos = elapsedNanos
        nextStepIntervalNanos = 0L
        lastStepCenterNanos = elapsedNanos - (STEP_IMPULSE_SUPPORT_S * 1e9).toLong()
        pendingStepDetections = 0
    }

    /**
     * 自然步频浮动模型：
     * - 基础步频由目标配速决定（约 165–182 spm）；
     * - 随当前实时速度（含起跑加速、弯道降速与配速浮动）按比例微调；
     * - 叠加慢周期生理漂移（~23s / ~67s，约 ±4.5 spm）与单步随机抖动（±2.5%）。
     */
    private fun sampleStepIntervalNanos(
        elapsedNanos: Long,
        paceSecPerKm: Int,
        speedMps: Double,
    ): Long {
        val basePaceSpeed = 1000.0 / paceSecPerKm.coerceIn(120, 900)
        val baseCadence = (182.0 - (paceSecPerKm - 180.0) * 0.10).coerceIn(162.0, 184.0)
        val speedRatio = if (basePaceSpeed > 0.1 && speedMps > 0.1) {
            (speedMps / basePaceSpeed).coerceIn(0.65, 1.25)
        } else {
            1.0
        }
        val tSec = elapsedNanos / 1e9
        val slowDriftSpm = 3.0 * sin(2.0 * PI * tSec / 23.0 + cadencePhase1) +
            1.8 * sin(2.0 * PI * tSec / 67.0 + cadencePhase2)
        // 速度变化一半体现在步频、一半体现在步幅，符合真实跑步生物力学。
        val cadenceSpm = (baseCadence * (0.5 + 0.5 * speedRatio) + slowDriftSpm)
            .coerceIn(150.0, 195.0)
        val stepJitter = (1.0 + gauss(0.015)).coerceIn(0.95, 1.05)
        return (60.0 / cadenceSpm * stepJitter * 1_000_000_000.0).toLong()
    }

    private fun currentStepPhase(elapsedNanos: Long): Double {
        if (lastStepNanos == Long.MIN_VALUE || nextStepIntervalNanos <= 0L) return 0.0
        val frac = ((elapsedNanos - lastStepNanos).toDouble() / nextStepIntervalNanos).coerceIn(0.0, 1.0)
        return 2.0 * PI * frac
    }

    private fun stepImpulseAt(elapsedNanos: Long): Double {
        if (lastStepCenterNanos == Long.MIN_VALUE) return 0.0
        val dt = (elapsedNanos - lastStepCenterNanos) / 1e9
        if (abs(dt) > STEP_IMPULSE_SUPPORT_S) return 0.0
        return currentImpulseAmp * exp(-0.5 * (dt / STEP_IMPULSE_SIGMA_S).pow(2))
    }

    private fun fromYawPitch(yaw: Double, pitch: Double): DoubleArray {
        val qz = doubleArrayOf(0.0, 0.0, sin(yaw / 2.0), cos(yaw / 2.0))
        val qy = doubleArrayOf(0.0, sin(pitch / 2.0), 0.0, cos(pitch / 2.0))
        return quatMul(qz, qy)
    }

    private fun integrateGyro(omega: DoubleArray, dt: Double) {
        val half = dt / 2.0
        val dq = normalize4(
            doubleArrayOf(omega[0] * half, omega[1] * half, omega[2] * half, 1.0),
        )
        quat = normalize4(quatMul(quat, dq))
    }

    private fun quatMul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val ax = a[0]; val ay = a[1]; val az = a[2]; val aw = a[3]
        val bx = b[0]; val by = b[1]; val bz = b[2]; val bw = b[3]
        return doubleArrayOf(
            aw * bx + ax * bw + ay * bz - az * by,
            aw * by - ax * bz + ay * bw + az * bx,
            aw * bz + ax * by - ay * bx + az * bw,
            aw * bw - ax * bx - ay * by - az * bz,
        )
    }

    private fun conjugate(q: DoubleArray): DoubleArray = doubleArrayOf(-q[0], -q[1], -q[2], q[3])

    private fun rotateVector(v: DoubleArray, q: DoubleArray): DoubleArray {
        val qv = doubleArrayOf(v[0], v[1], v[2], 0.0)
        val t = quatMul(q, qv)
        val r = quatMul(t, conjugate(q))
        return doubleArrayOf(r[0], r[1], r[2])
    }

    private fun normalize4(v: DoubleArray): DoubleArray {
        val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2] + v[3] * v[3])
        if (n < 1e-12) return doubleArrayOf(0.0, 0.0, 0.0, 1.0)
        return doubleArrayOf(v[0] / n, v[1] / n, v[2] / n, v[3] / n)
    }

    private fun angleDiffRad(a: Double, b: Double): Double {
        var d = a - b
        while (d > PI) d -= 2 * PI
        while (d < -PI) d += 2 * PI
        return d
    }

    private fun gauss(sigma: Double): Double {
        val u1 = random.nextDouble(1e-12, 1.0)
        val u2 = random.nextDouble()
        return sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2) * sigma
    }
}

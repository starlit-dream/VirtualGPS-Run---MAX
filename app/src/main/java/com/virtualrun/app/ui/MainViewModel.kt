package com.virtualrun.app.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.maps.model.LatLng
import com.starlit.vrun.xposed.config.ConfigStore
import com.virtualrun.app.algorithm.TrajectoryUtils
import com.virtualrun.app.map.CoordinateConverter
import com.virtualrun.app.model.Route
import com.virtualrun.app.service.MockLocationService
import com.virtualrun.app.xposed.XposedConfigWriter
import com.virtualrun.app.xposedcfg.ConfigProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

data class XposedStatus(
    val enabled: Boolean = false,
    val rev: Int = 0,
    val paceSecPerKm: Int = ConfigStore.DEFAULT_PACE,
    val routePointCount: Int = 0,
    /** 坐标模式：0=自动，1=原样，2=反向。 */
    val coordMode: Int = 0,
    /** 配置通道（ContentProvider）ping 结果：null = 还没检测。 */
    val providerReachable: Boolean? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val _routePoints = MutableStateFlow<List<LatLng>>(emptyList())
    val routePoints: StateFlow<List<LatLng>> = _routePoints.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _basePace = MutableStateFlow(6.0f)
    val basePace: StateFlow<Float> = _basePace.asStateFlow()

    private val _currentLocation = MutableStateFlow<LatLng?>(null)
    val currentLocation: StateFlow<LatLng?> = _currentLocation.asStateFlow()

    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    private val _lapCount = MutableStateFlow(0)
    val lapCount: StateFlow<Int> = _lapCount.asStateFlow()

    private val _isLoopMode = MutableStateFlow(false)
    val isLoopMode: StateFlow<Boolean> = _isLoopMode.asStateFlow()

    private val _speed = MutableStateFlow(0f)
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _xposedStatus = MutableStateFlow(XposedStatus())
    val xposedStatus: StateFlow<XposedStatus> = _xposedStatus.asStateFlow()

    private val xposedWriter by lazy { XposedConfigWriter(getApplication<Application>()) }

    /** Xposed 模式下的界面进度协程。不走前台服务，也就不需要模拟位置权限。 */
    private var uiTickerJob: Job? = null

    init {
        val config = xposedWriter.read()
        _xposedStatus.value = XposedStatus(
            enabled = config.enabled,
            rev = config.rev,
            paceSecPerKm = config.paceSecPerKm,
            routePointCount = countRoutePoints(config.routeJson),
            coordMode = config.coordMode,
        )
        refreshProviderStatus()
    }

    /**
     * 检测配置通道（[ConfigProvider]）能否被外部调用。
     * 目标进程里的 hook 就是走这条通道读实时配置，所以这里 ping 通了基本可以确认通道可用。
     */
    fun refreshProviderStatus() {
        viewModelScope.launch {
            val reachable = withContext(Dispatchers.IO) {
                ConfigProvider.ping(getApplication<Application>())
            }
            _xposedStatus.update { it.copy(providerReachable = reachable) }
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == MockLocationService.BROADCAST_ACTION_STATE_UPDATE) {
                val hasLocation = intent.getBooleanExtra(MockLocationService.BROADCAST_EXTRA_HAS_LOCATION, true)
                val prog = intent.getFloatExtra(MockLocationService.BROADCAST_EXTRA_PROGRESS, 0f)
                val lap = intent.getIntExtra(MockLocationService.BROADCAST_EXTRA_LAP, 0)
                val spd = intent.getFloatExtra(MockLocationService.BROADCAST_EXTRA_SPEED, 0f)
                val completed = intent.getBooleanExtra(MockLocationService.BROADCAST_EXTRA_COMPLETED, false)
                val running = intent.getBooleanExtra(MockLocationService.BROADCAST_EXTRA_RUNNING, !completed)

                if (hasLocation) {
                    val lat = intent.getDoubleExtra(MockLocationService.BROADCAST_EXTRA_LAT, 0.0)
                    val lng = intent.getDoubleExtra(MockLocationService.BROADCAST_EXTRA_LNG, 0.0)
                    _currentLocation.value = LatLng(lat, lng)
                    _progress.value = prog
                    _lapCount.value = lap
                    _speed.value = spd
                }

                val restoredPoints = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(MockLocationService.EXTRA_ROUTE_POINTS, LatLng::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(MockLocationService.EXTRA_ROUTE_POINTS)
                }
                restoredPoints?.let { _routePoints.value = it }
                if (intent.hasExtra(MockLocationService.EXTRA_PACE)) {
                    _basePace.value = intent.getFloatExtra(MockLocationService.EXTRA_PACE, _basePace.value)
                }
                if (intent.hasExtra(MockLocationService.EXTRA_IS_LOOP)) {
                    _isLoopMode.value = intent.getBooleanExtra(MockLocationService.EXTRA_IS_LOOP, false)
                }

                _isRunning.value = running

                if (completed) {
                    _speed.value = 0f
                    _isRunning.value = false
                }
            }
        }
    }

    fun registerReceiver(context: Context) {
        val filter = IntentFilter(MockLocationService.BROADCAST_ACTION_STATE_UPDATE)
        ContextCompat.registerReceiver(
            context,
            stateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun unregisterReceiver(context: Context) {
        try {
            context.unregisterReceiver(stateReceiver)
        } catch (e: Exception) {
            Log.e("MainViewModel", "Error unregistering receiver", e)
        }
    }

    fun addRoutePoint(latLng: LatLng) {
        val currentPoints = _routePoints.value

        // 检查点击的是否是起点，如果是，则闭合曲线进入循环模式
        if (currentPoints.size >= 3) {
            val start = currentPoints[0]
            val distanceToStart = TrajectoryUtils.calculateDistance(latLng, start)

            // 点击距离起点小于 25 米认为是想闭合
            if (distanceToStart < 25f) {
                val last = currentPoints.last()
                // 只有最后一点和起点还没重合时才闭合
                if (TrajectoryUtils.calculateDistance(last, start) > 5f) {
                    _routePoints.value = currentPoints + start
                    _isLoopMode.value = true
                    syncXposed(loop = true, routeJson = buildRouteJson(_routePoints.value))
                    return
                }
            }
        }

        val isFirstPoint = currentPoints.isEmpty()
        _routePoints.value = currentPoints + latLng
        _isLoopMode.value = false
        // 第一个点就是用户的当前位置：作为“没有路线时”的固定起点写入配置。
        // 地图点击是 GCJ-02，注入端用 WGS-84。
        val origin = if (isFirstPoint) {
            CoordinateConverter.gcj02ToWgs84(latLng.latitude, latLng.longitude)
        } else {
            null
        }
        syncXposed(
            loop = false,
            routeJson = buildRouteJson(_routePoints.value),
            originLat = origin?.first,
            originLng = origin?.second,
        )
    }

    /**
     * 手动闭环：将最后一个点连接到起点，形成循环路线
     */
    fun closeLoop() {
        val currentPoints = _routePoints.value
        if (currentPoints.size < 3) return
        val start = currentPoints[0]
        val last = currentPoints.last()
        // 只有最后一点和起点还没重合时才闭合
        if (TrajectoryUtils.calculateDistance(last, start) > 1f) {
            _routePoints.value = currentPoints + start
            _isLoopMode.value = true
            syncXposed(loop = true, routeJson = buildRouteJson(_routePoints.value))
            Log.d("MainViewModel", "路线已闭环，进入循环模式")
        }
    }

    fun clearRoute() {
        _routePoints.value = emptyList()
        _progress.value = 0f
        _lapCount.value = 0
        _isLoopMode.value = false
        _currentLocation.value = null
        _speed.value = 0f
        syncXposed(loop = false, routeJson = "")
    }

    fun setBasePace(pace: Float, context: Context? = null) {
        _basePace.value = pace
        syncXposed(paceSecPerKm = (pace * 60f).roundToInt().coerceIn(ConfigStore.MIN_PACE, ConfigStore.MAX_PACE))
        Log.d("MainViewModel", "配速调整为: $pace 分/km")
        // 如果正在运行，实时更新服务中的配速
        if (_isRunning.value && context != null) {
            try {
                val intent = Intent(context, MockLocationService::class.java).apply {
                    action = MockLocationService.ACTION_UPDATE_PARAMS
                    putExtra(MockLocationService.EXTRA_PACE, pace)
                }
                context.startService(intent)
                Log.d("MainViewModel", "已发送配速更新到服务: $pace")
            } catch (e: Exception) {
                Log.e("MainViewModel", "发送配速更新失败", e)
            }
        }
    }

    fun setXposedEnabled(enabled: Boolean) {
        syncXposed(enabled = enabled)
    }

    /** 切换坐标模式后立即按新模式重写当前路线，hook 端下次 provider 刷新即可生效。 */
    fun setCoordMode(mode: Int) {
        val nextMode = mode.coerceIn(0, 2)
        syncXposed(
            coordMode = nextMode,
            routeJson = buildRouteJson(_routePoints.value, nextMode),
        )
    }

    /**
     * 把一个明显的位置（路线起点往北 100 米）写进配置，用于确认目标应用是否跟随。
     */
    fun sendXposedTestPoint() {
        val start = _routePoints.value.firstOrNull()
            ?: _currentLocation.value
            ?: LatLng(39.9042, 116.4074)
        val testPoint = LatLng(start.latitude + 0.0009, start.longitude)
        syncXposed(
            routeJson = buildRouteJson(listOf(start, testPoint)),
            loop = false,
            paused = false,
        )
    }

    fun startRunning(context: Context) {
        if (_routePoints.value.size < 2) return

        syncXposed(
            paused = false,
            paceSecPerKm = (_basePace.value * 60f).roundToInt().coerceIn(ConfigStore.MIN_PACE, ConfigStore.MAX_PACE),
            loop = _isLoopMode.value,
            routeJson = buildRouteJson(_routePoints.value),
        )

        // 注入模式：位置由目标进程里的 hook 产生，不经过系统 Mock Location，
        // 因此既不需要「选择模拟位置信息应用」，也不需要前台服务。
        if (_xposedStatus.value.enabled) {
            _progress.value = 0f
            _speed.value = 0f
            _lapCount.value = 0
            _isRunning.value = true
            startUiTicker()
            return
        }

        try {
            val serviceIntent = Intent(context, MockLocationService::class.java).apply {
                action = MockLocationService.ACTION_START_MOCK
                putExtra(MockLocationService.EXTRA_PACE, _basePace.value)
                putExtra(MockLocationService.EXTRA_IS_LOOP, _isLoopMode.value)
                putParcelableArrayListExtra(MockLocationService.EXTRA_ROUTE_POINTS, ArrayList(_routePoints.value))
            }
            context.startForegroundService(serviceIntent)
            _progress.value = 0f
            _currentLocation.value = null
            _speed.value = 0f
            _isRunning.value = true
            _lapCount.value = 0
        } catch (e: Exception) {
            Log.e("MainViewModel", "Error starting run", e)
            _isRunning.value = false
        }
    }

    fun stopRunning(context: Context) {
        if (!_isRunning.value) return
        _isRunning.value = false
        _speed.value = 0f
        syncXposed(paused = true)

        if (_xposedStatus.value.enabled) {
            uiTickerJob?.cancel()
            uiTickerJob = null
            return
        }
        try {
            val serviceIntent = Intent(context, MockLocationService::class.java).apply {
                action = MockLocationService.ACTION_STOP_MOCK
            }
            context.startService(serviceIntent)
        } catch (e: Exception) {
            Log.e("MainViewModel", "Error stopping service", e)
            context.stopService(Intent(context, MockLocationService::class.java))
        }
    }

    /**
     * 注入模式下的界面刷新：按路线总长和配速推一个近似进度，
     * 位置沿折线按进度插值，纯 UI 用，不影响注入给目标应用的数据。
     */
    private fun startUiTicker() {
        uiTickerJob?.cancel()
        val points = _routePoints.value
        val totalDistance = getCurrentRouteDistance().coerceAtLeast(1f)
        val speedMps = 1000f / (_basePace.value.coerceAtLeast(0.1f) * 60f)
        val durationMs = (totalDistance / speedMps * 1000f).coerceAtLeast(1000f)
        val startedAt = System.currentTimeMillis()
        val loop = _isLoopMode.value
        _speed.value = speedMps

        uiTickerJob = viewModelScope.launch {
            while (isActive && _isRunning.value) {
                val elapsedMs = (System.currentTimeMillis() - startedAt).toFloat()
                val raw = elapsedMs / durationMs
                val frac = if (loop) raw % 1f else raw.coerceIn(0f, 1f)
                _progress.value = frac
                _speed.value = speedMps
                _lapCount.value = if (loop) raw.toInt() else 0
                _currentLocation.value = interpolateAlong(points, frac)
                if (!loop && raw >= 1f) {
                    _isRunning.value = false
                    syncXposed(paused = true)
                    break
                }
                delay(500)
            }
        }
    }

    private fun interpolateAlong(points: List<LatLng>, fraction: Float): LatLng? {
        if (points.size < 2) return points.firstOrNull()
        val segments = ArrayList<Float>(points.size - 1)
        var total = 0f
        for (i in 1 until points.size) {
            val d = TrajectoryUtils.calculateDistance(points[i - 1], points[i])
            segments.add(d)
            total += d
        }
        if (total <= 0f) return points.first()
        var remaining = total * fraction.coerceIn(0f, 1f)
        for (i in 0 until segments.size) {
            val seg = segments[i]
            if (remaining <= seg || i == segments.size - 1) {
                val t = if (seg <= 0f) 0f else (remaining / seg).coerceIn(0f, 1f)
                val a = points[i]
                val b = points[i + 1]
                return LatLng(
                    a.latitude + (b.latitude - a.latitude) * t,
                    a.longitude + (b.longitude - a.longitude) * t,
                )
            }
            remaining -= seg
        }
        return points.last()
    }

    fun getCurrentRouteDistance(): Float {
        return TrajectoryUtils.calculateTotalDistance(_routePoints.value)
    }

    fun getCurrentRouteDuration(): Long {
        val distance = getCurrentRouteDistance()
        return TrajectoryUtils.calculateDuration(distance, _basePace.value)
    }

    private fun syncXposed(
        enabled: Boolean? = null,
        paceSecPerKm: Int? = null,
        loop: Boolean? = null,
        routeJson: String? = null,
        paused: Boolean? = null,
        originLat: Double? = null,
        originLng: Double? = null,
        coordMode: Int? = null,
    ) {
        val next = xposedWriter.write(
            enabled = enabled,
            paceSecPerKm = paceSecPerKm,
            loop = loop,
            routeJson = routeJson,
            paused = paused,
            originLat = originLat,
            originLng = originLng,
            coordMode = coordMode,
        )
        _xposedStatus.update {
            it.copy(
                enabled = next.enabled,
                rev = next.rev,
                paceSecPerKm = next.paceSecPerKm,
                routePointCount = countRoutePoints(next.routeJson),
                coordMode = next.coordMode,
            )
        }
    }

    private fun buildRouteJson(points: List<LatLng>, coordMode: Int = _xposedStatus.value.coordMode): String {
        if (points.isEmpty()) return ""
        val arr = JSONArray()
        points.forEach { point ->
            // 地图点击点是 GCJ-02（高德瓦片坐标系）。
            // 0=自动：GCJ-02 → WGS-84；1=原样：不转换；2=反向：WGS-84 → GCJ-02。
            val (lat, lng) = when (coordMode) {
                1 -> point.latitude to point.longitude
                2 -> CoordinateConverter.wgs84ToGcj02(point.latitude, point.longitude)
                else -> CoordinateConverter.gcj02ToWgs84(point.latitude, point.longitude)
            }
            arr.put(
                JSONObject()
                    .put("lat", lat)
                    .put("lng", lng),
            )
        }
        return arr.toString()
    }

    private fun countRoutePoints(routeJson: String): Int {
        if (routeJson.isBlank()) return 0
        return try {
            JSONArray(routeJson).length()
        } catch (_: Throwable) {
            0
        }
    }
}

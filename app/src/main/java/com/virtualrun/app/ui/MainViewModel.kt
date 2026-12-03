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
import com.virtualrun.app.model.RouteHistoryStore
import com.virtualrun.app.model.SavedRoute
import com.virtualrun.app.service.MockLocationService
import com.virtualrun.app.service.XposedKeepAliveService
import com.virtualrun.app.xposed.XposedConfigWriter
import com.virtualrun.app.xposedcfg.ConfigProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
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
    /** 配置通道（ContentProvider）本进程自检结果：null = 还没检测。 */
    val providerReachable: Boolean? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val _routePoints = MutableStateFlow<List<LatLng>>(emptyList())
    val routePoints: StateFlow<List<LatLng>> = _routePoints.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _basePace = MutableStateFlow(6.0f)
    val basePace: StateFlow<Float> = _basePace.asStateFlow()

    /** 当前定位点，统一约定为 WGS-84（由 OSMapScreen 绘制到高德底图时统一转 GCJ-02）。 */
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

    private val _savedRoutes = MutableStateFlow<List<SavedRoute>>(emptyList())
    val savedRoutes: StateFlow<List<SavedRoute>> = _savedRoutes.asStateFlow()

    /** 加载历史路线或启动恢复上次路线后，通知地图镜头聚焦到该点（GCJ-02）。 */
    private val _cameraFocusTarget = MutableStateFlow<LatLng?>(null)
    val cameraFocusTarget: StateFlow<LatLng?> = _cameraFocusTarget.asStateFlow()

    private val xposedWriter by lazy { XposedConfigWriter(getApplication<Application>()) }
    private val routeHistoryStore by lazy { RouteHistoryStore(getApplication<Application>()) }

    /** Xposed 模式下的界面进度协程。不走前台服务，也就不需要模拟位置权限。 */
    private var uiTickerJob: Job? = null

    /** 记录本次开跑实际采用的模式，避免运行中切换开关导致误操作或漏停服务。 */
    private var runningWithXposed = false

    init {
        val config = xposedWriter.read()
        _basePace.value = (config.paceSecPerKm / 60f).coerceIn(3f, 15f)
        _xposedStatus.value = XposedStatus(
            enabled = config.enabled,
            rev = config.rev,
            paceSecPerKm = config.paceSecPerKm,
            routePointCount = countRoutePoints(config.routeJson),
            coordMode = config.coordMode,
        )
        _savedRoutes.value = routeHistoryStore.loadHistory()
        routeHistoryStore.loadLastRoute()?.let { last ->
            _routePoints.value = last.points
            _isLoopMode.value = last.isLoop
            _cameraFocusTarget.value = routeCenter(last.points)
        }
        refreshProviderStatus()
    }

    fun consumeCameraFocus() {
        _cameraFocusTarget.value = null
    }

    fun saveCurrentRoute(customName: String? = null): Boolean {
        val pts = _routePoints.value
        if (pts.size < 2) return false
        _savedRoutes.value = routeHistoryStore.saveToHistory(
            points = pts,
            isLoop = _isLoopMode.value,
            paceMinPerKm = _basePace.value,
            customName = customName,
        )
        routeHistoryStore.saveLastRoute(pts, _isLoopMode.value, _basePace.value)
        return true
    }

    fun loadSavedRoute(route: SavedRoute) {
        if (_isRunning.value || route.points.size < 2) return
        _routePoints.value = route.points
        _isLoopMode.value = route.isLoop
        _progress.value = 0f
        _lapCount.value = 0
        _currentLocation.value = null
        _speed.value = 0f
        _basePace.value = route.paceMinPerKm.coerceIn(3f, 15f)
        _cameraFocusTarget.value = routeCenter(route.points)
        routeHistoryStore.saveLastRoute(route.points, route.isLoop, _basePace.value)
        val firstOrigin = convertMapPoint(route.points.first())
        syncXposed(
            loop = route.isLoop,
            paceSecPerKm = (_basePace.value * 60f).roundToInt().coerceIn(ConfigStore.MIN_PACE, ConfigStore.MAX_PACE),
            routeJson = buildRouteJson(route.points),
            paused = true,
            originLat = firstOrigin.first,
            originLng = firstOrigin.second,
        )
    }

    fun renameSavedRoute(id: String, newName: String) {
        _savedRoutes.value = routeHistoryStore.rename(id, newName)
    }

    fun deleteSavedRoute(id: String) {
        _savedRoutes.value = routeHistoryStore.delete(id)
    }

    private fun routeCenter(points: List<LatLng>): LatLng? {
        if (points.isEmpty()) return null
        val avgLat = points.map { it.latitude }.average()
        val avgLng = points.map { it.longitude }.average()
        return LatLng(avgLat, avgLng)
    }

    /**
     * 在本进程内自检 [ConfigProvider] 是否可响应。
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
                    runningWithXposed = false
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
        val pausedWhileEditing = if (_isRunning.value) null else true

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
                    routeHistoryStore.saveLastRoute(_routePoints.value, true, _basePace.value)
                    syncXposed(
                        loop = true,
                        routeJson = buildRouteJson(_routePoints.value),
                        paused = pausedWhileEditing,
                    )
                    return
                }
            }
        }

        val isFirstPoint = currentPoints.isEmpty()
        _routePoints.value = currentPoints + latLng
        _isLoopMode.value = false
        routeHistoryStore.saveLastRoute(_routePoints.value, false, _basePace.value)
        // 第一个点作为“没有路线时”的固定起点写入配置，转换规则与当前 coordMode 保持一致。
        val origin = if (isFirstPoint) {
            convertMapPoint(latLng)
        } else {
            null
        }
        syncXposed(
            loop = false,
            routeJson = buildRouteJson(_routePoints.value),
            paused = pausedWhileEditing,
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
            routeHistoryStore.saveLastRoute(_routePoints.value, true, _basePace.value)
            syncXposed(
                loop = true,
                routeJson = buildRouteJson(_routePoints.value),
                paused = if (_isRunning.value) null else true,
            )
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
        routeHistoryStore.saveLastRoute(emptyList(), false, _basePace.value)
        syncXposed(
            loop = false,
            routeJson = "",
            paused = if (_isRunning.value) null else true,
        )
    }

    fun setBasePace(pace: Float, context: Context? = null) {
        _basePace.value = pace
        syncXposed(paceSecPerKm = (pace * 60f).roundToInt().coerceIn(ConfigStore.MIN_PACE, ConfigStore.MAX_PACE))
        Log.d("MainViewModel", "配速调整为: $pace 分/km")
        // 仅在系统 MockLocationService 运行时向服务发送配速更新，Xposed 模式下不拉起前台服务。
        if (_isRunning.value && !runningWithXposed && context != null) {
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

    /** 切换坐标模式后立即按新模式重写当前路线与起点，hook 端下次刷新即可生效。 */
    fun setCoordMode(mode: Int) {
        val nextMode = mode.coerceIn(0, 2)
        val firstPoint = _routePoints.value.firstOrNull()
        val origin = firstPoint?.let { convertMapPoint(it, nextMode) }
        syncXposed(
            coordMode = nextMode,
            routeJson = buildRouteJson(_routePoints.value, nextMode),
            originLat = origin?.first,
            originLng = origin?.second,
        )
    }

    /**
     * 把一个明显的位置（路线起点往北 100 米）写进配置，用于确认目标应用是否跟随。
     * 注意：_currentLocation 统一为 WGS-84，回退使用时需先转回 GCJ-02，避免被 buildRouteJson 二次反偏。
     */
    fun sendXposedTestPoint() {
        val startGcj = _routePoints.value.firstOrNull()
            ?: _currentLocation.value?.let { wgs ->
                val gcj = CoordinateConverter.wgs84ToGcj02(wgs.latitude, wgs.longitude)
                LatLng(gcj.first, gcj.second)
            }
            ?: LatLng(39.9042, 116.4074)
        val testPoint = LatLng(startGcj.latitude + 0.0009, startGcj.longitude)
        val origin = convertMapPoint(startGcj)
        syncXposed(
            routeJson = buildRouteJson(listOf(startGcj, testPoint)),
            loop = false,
            paused = false,
            originLat = origin.first,
            originLng = origin.second,
        )
    }

    fun startRunning(context: Context) {
        if (_routePoints.value.size < 2) return

        _savedRoutes.value = routeHistoryStore.saveToHistory(
            points = _routePoints.value,
            isLoop = _isLoopMode.value,
            paceMinPerKm = _basePace.value,
        )
        routeHistoryStore.saveLastRoute(_routePoints.value, _isLoopMode.value, _basePace.value)

        val firstOrigin = convertMapPoint(_routePoints.value.first())
        syncXposed(
            paused = false,
            paceSecPerKm = (_basePace.value * 60f).roundToInt().coerceIn(ConfigStore.MIN_PACE, ConfigStore.MAX_PACE),
            loop = _isLoopMode.value,
            routeJson = buildRouteJson(_routePoints.value),
            originLat = firstOrigin.first,
            originLng = firstOrigin.second,
        )

        // 注入模式：位置由目标进程里的 hook 产生，不经过系统 Mock Location，
        // 因此既不需要「选择模拟位置信息应用」，也不需要前台服务。
        if (_xposedStatus.value.enabled) {
            runningWithXposed = true
            _progress.value = 0f
            _speed.value = 0f
            _lapCount.value = 0
            _isRunning.value = true
            XposedKeepAliveService.start(context)
            startUiTicker()
            return
        }

        try {
            runningWithXposed = false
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
        val wasXposed = runningWithXposed
        runningWithXposed = false
        _isRunning.value = false
        _speed.value = 0f
        syncXposed(paused = true)

        uiTickerJob?.cancel()
        uiTickerJob = null
        if (wasXposed) {
            XposedKeepAliveService.stop(context)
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
     * 注入模式下的界面刷新：按路线总长和实时配速积分推进进度，
     * 输出的 _currentLocation 统一转为 WGS-84，与 MockLocationService 保持同一坐标系约定，
     * 避免 OSMapScreen 再次执行 wgs84ToGcj02 造成二次偏移。
     */
    private fun startUiTicker() {
        uiTickerJob?.cancel()
        val points = _routePoints.value
        val totalDistance = getCurrentRouteDistance().coerceAtLeast(1f)
        val loop = _isLoopMode.value
        var lastTickMs = System.currentTimeMillis()
        var distanceM = 0f

        uiTickerJob = viewModelScope.launch {
            while (isActive && _isRunning.value) {
                val nowMs = System.currentTimeMillis()
                val dtSec = ((nowMs - lastTickMs).coerceAtLeast(0L)) / 1000f
                lastTickMs = nowMs

                val speedMps = 1000f / (_basePace.value.coerceAtLeast(0.1f) * 60f)
                distanceM += speedMps * dtSec
                val raw = distanceM / totalDistance
                val frac = if (loop) raw % 1f else raw.coerceIn(0f, 1f)
                _progress.value = frac
                _speed.value = speedMps
                _lapCount.value = if (loop) raw.toInt() else 0
                val gcj = interpolateAlong(points, frac)
                _currentLocation.value = gcj?.let {
                    val wgs = CoordinateConverter.gcj02ToWgs84(it.latitude, it.longitude)
                    LatLng(wgs.first, wgs.second)
                }
                if (!loop && raw >= 1f) {
                    _isRunning.value = false
                    runningWithXposed = false
                    _speed.value = 0f
                    syncXposed(paused = true)
                    XposedKeepAliveService.stop(getApplication<Application>())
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

    /**
     * 地图点击点为 GCJ-02（高德瓦片坐标系）：
     * 0=自动（GCJ-02 → WGS-84）；1=原样（不转换）；2=反向（WGS-84 → GCJ-02）。
     */
    private fun convertMapPoint(
        point: LatLng,
        coordMode: Int = _xposedStatus.value.coordMode,
    ): Pair<Double, Double> = when (coordMode) {
        1 -> point.latitude to point.longitude
        2 -> CoordinateConverter.wgs84ToGcj02(point.latitude, point.longitude)
        else -> CoordinateConverter.gcj02ToWgs84(point.latitude, point.longitude)
    }

    private fun buildRouteJson(points: List<LatLng>, coordMode: Int = _xposedStatus.value.coordMode): String {
        if (points.isEmpty()) return ""
        val arr = JSONArray()
        points.forEach { point ->
            val (lat, lng) = convertMapPoint(point, coordMode)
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

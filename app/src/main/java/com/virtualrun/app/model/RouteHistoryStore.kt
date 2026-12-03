package com.virtualrun.app.model

import android.content.Context
import com.google.android.gms.maps.model.LatLng
import com.virtualrun.app.algorithm.TrajectoryUtils
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * 持久化保存的历史路线（坐标保持高德底图 GCJ-02，加载回地图无需二次转换）。
 */
data class SavedRoute(
    val id: String,
    val name: String,
    val points: List<LatLng>,
    val isLoop: Boolean,
    val distanceMeters: Float,
    val paceMinPerKm: Float,
    val updatedAtMs: Long,
)

data class LastRouteSnapshot(
    val points: List<LatLng>,
    val isLoop: Boolean,
    val paceMinPerKm: Float,
)

/**
 * 路线记忆存储：
 * 1. 自动记忆上次编辑/使用的路线（重启 App 自动恢复）；
 * 2. 管理最多 20 条历史使用/收藏路线（支持自动去重、置顶、重命名与删除）。
 */
class RouteHistoryStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadLastRoute(): LastRouteSnapshot? {
        val raw = prefs.getString(KEY_LAST_ROUTE, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            val pts = parsePoints(obj.optJSONArray("points"))
            if (pts.isEmpty()) return null
            LastRouteSnapshot(
                points = pts,
                isLoop = obj.optBoolean("isLoop", false),
                paceMinPerKm = obj.optDouble("pace", 6.0).toFloat().coerceIn(3f, 15f),
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun saveLastRoute(points: List<LatLng>, isLoop: Boolean, paceMinPerKm: Float) {
        if (points.isEmpty()) {
            prefs.edit().remove(KEY_LAST_ROUTE).apply()
            return
        }
        val obj = JSONObject()
            .put("isLoop", isLoop)
            .put("pace", paceMinPerKm.toDouble())
            .put("points", encodePoints(points))
        prefs.edit().putString(KEY_LAST_ROUTE, obj.toString()).apply()
    }

    fun loadHistory(): List<SavedRoute> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<SavedRoute>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pts = parsePoints(o.optJSONArray("points"))
                if (pts.size < 2) continue
                out.add(
                    SavedRoute(
                        id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                        name = o.optString("name").ifBlank { defaultName(pts, o.optBoolean("isLoop", false), o.optLong("updatedAt", 0L)) },
                        points = pts,
                        isLoop = o.optBoolean("isLoop", false),
                        distanceMeters = o.optDouble("distance", TrajectoryUtils.calculateTotalDistance(pts).toDouble()).toFloat(),
                        paceMinPerKm = o.optDouble("pace", 6.0).toFloat().coerceIn(3f, 15f),
                        updatedAtMs = o.optLong("updatedAt", System.currentTimeMillis()),
                    ),
                )
            }
            out.sortedByDescending { it.updatedAtMs }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * 记入历史路线：若已有完全相同的点位与闭环模式，则保留原名称（除非传入了新名称）并刷新时间置顶。
     */
    fun saveToHistory(
        points: List<LatLng>,
        isLoop: Boolean,
        paceMinPerKm: Float,
        customName: String? = null,
    ): List<SavedRoute> {
        if (points.size < 2) return loadHistory()
        val now = System.currentTimeMillis()
        val distance = TrajectoryUtils.calculateTotalDistance(points)
        val trimmedName = customName?.trim()?.takeIf { it.isNotEmpty() }

        val existing = loadHistory().toMutableList()
        val matchIdx = existing.indexOfFirst { sameRoute(it.points, it.isLoop, points, isLoop) }
        if (matchIdx >= 0) {
            val old = existing.removeAt(matchIdx)
            existing.add(
                0,
                old.copy(
                    name = trimmedName ?: old.name,
                    distanceMeters = distance,
                    paceMinPerKm = paceMinPerKm,
                    updatedAtMs = now,
                ),
            )
        } else {
            existing.add(
                0,
                SavedRoute(
                    id = UUID.randomUUID().toString(),
                    name = trimmedName ?: defaultName(points, isLoop, now),
                    points = points.toList(),
                    isLoop = isLoop,
                    distanceMeters = distance,
                    paceMinPerKm = paceMinPerKm,
                    updatedAtMs = now,
                ),
            )
        }
        val capped = existing.take(MAX_HISTORY_COUNT)
        persistHistory(capped)
        return capped
    }

    fun rename(id: String, newName: String): List<SavedRoute> {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return loadHistory()
        val updated = loadHistory().map { if (it.id == id) it.copy(name = trimmed) else it }
        persistHistory(updated)
        return updated
    }

    fun delete(id: String): List<SavedRoute> {
        val updated = loadHistory().filterNot { it.id == id }
        persistHistory(updated)
        return updated
    }

    private fun persistHistory(routes: List<SavedRoute>) {
        val arr = JSONArray()
        for (r in routes) {
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("isLoop", r.isLoop)
                    .put("distance", r.distanceMeters.toDouble())
                    .put("pace", r.paceMinPerKm.toDouble())
                    .put("updatedAt", r.updatedAtMs)
                    .put("points", encodePoints(r.points)),
            )
        }
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    private fun encodePoints(points: List<LatLng>): JSONArray {
        val arr = JSONArray()
        for (p in points) {
            arr.put(JSONObject().put("lat", p.latitude).put("lng", p.longitude))
        }
        return arr
    }

    private fun parsePoints(arr: JSONArray?): List<LatLng> {
        if (arr == null) return emptyList()
        val out = ArrayList<LatLng>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val lat = o.optDouble("lat", Double.NaN)
            val lng = o.optDouble("lng", Double.NaN)
            if (!lat.isNaN() && !lng.isNaN()) {
                out.add(LatLng(lat, lng))
            }
        }
        return out
    }

    private fun sameRoute(a: List<LatLng>, aLoop: Boolean, b: List<LatLng>, bLoop: Boolean): Boolean {
        if (aLoop != bLoop || a.size != b.size) return false
        for (i in a.indices) {
            if (abs(a[i].latitude - b[i].latitude) > 1e-6 ||
                abs(a[i].longitude - b[i].longitude) > 1e-6
            ) {
                return false
            }
        }
        return true
    }

    private fun defaultName(points: List<LatLng>, isLoop: Boolean, timestampMs: Long): String {
        val distKm = TrajectoryUtils.calculateTotalDistance(points) / 1000f
        val modeText = if (isLoop) "闭环" else "单程"
        val timeText = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(timestampMs))
        return String.format(Locale.getDefault(), "%.2f km · %s · %s", distKm, modeText, timeText)
    }

    companion object {
        private const val PREFS_NAME = "route_history"
        private const val KEY_LAST_ROUTE = "last_route"
        private const val KEY_HISTORY = "history"
        private const val MAX_HISTORY_COUNT = 20
    }
}

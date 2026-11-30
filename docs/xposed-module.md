# VGPS Xposed 模块

## 这个模块做什么

本仓库新增了一个独立 Gradle 模块 `xposed/`（`com.starlit.vrun.xposed`），它是一个基于
现代 libxposed API 的 LSPosed 模块，把原本通过系统 Mock Location API 的位置模拟能力，
改为直接在目标 App 进程内部注入：

- 不再依赖“开发者选项 → 模拟位置信息应用”与系统 `LocationManager.setTestProviderLocation`；
- 在目标进程里直接拦截 `LocationManager` 的位置查询与位置回调，返回由模块内部的
  `RouteEngine` 合成的 `Location`；
- 同时拦截传感器事件，伪造加速度计、陀螺仪、旋转矢量与步数信号，与位置轨迹保持一致，
  便于应对跑步类 App 的运动传感器校验。

模块的默认作用域是“所有应用”（`module.prop` 中 `staticScope=false` 且不提供
`scope.list`），但在 `onPackageLoaded` 中会跳过 android 系统包自身与本模块自身包名。

## 依赖与构建说明

`xposed/build.gradle.kts` 使用与根项目一致的插件版本：

- `com.android.application` 8.2.0
- `org.jetbrains.kotlin.android` 1.9.20

模块 API 依赖：

```kotlin
compileOnly("io.github.libxposed:api:101.0.0")
compileOnly("androidx.annotation:annotation:1.7.1")
```

> 说明：任务书里写的 `io.github.libxposed:api:100` 在 Maven Central 上并不存在（该
> artifact 只有 `101.0.0`、`101.0.1`、`102.0.0`；`100` 这个 tag 只发布到了 Sonatype
> staging / JitPack）。为遵守“不新增 Maven 仓库”的约束，这里使用 Maven Central 上
> 最早可用的 `101.0.0`，其对应的 API 版本为 101，属于同一现代 libxposed 谱系。
> 因此 `module.prop` 的 `minApiVersion` / `targetApiVersion` 均写为 `101`。

## Hook 点清单

### 位置（`android.location.LocationManager`）

实现位置：`xposed/src/main/java/com/starlit/vrun/xposed/location/LocationHooker.kt`

| Hook 点 | 行为 |
| --- | --- |
| `getLastKnownLocation(String)` | 不调用原方法，直接返回 `LocationFactory` 合成的 `Location`，provider 保留传入值 |
| `getCurrentLocation(String, CancellationSignal, Executor, Consumer)` | 不调用原方法，向 `Consumer` 回调合成 `Location` |
| `requestLocationUpdates(...)` 全部重载 | 拦截注册，不调用原方法；`LocationListener` 重载由内部 `LocationFeeder` 周期性回调合成 `Location`；`PendingIntent` 重载仅阻断真实注册 |
| `isProviderEnabled(String)` | `gps` / `network` / `fused` 恒返回 `true`，其余走原方法 |

合成的 `Location` 由 `LocationFactory.kt` 构造：`Location(provider)` 新建对象并写入
经纬度、朝向、速度、精度、时间，随后反射把 `mIsMock` / `mIsFromMockProvider` 置为
`false`，因此 `Location.isMock()` 与 `isFromMockProvider()` 恒为 `false`。

### 传感器（`android.hardware.SystemSensorManager$SensorEventQueue`）

实现位置：`xposed/src/main/java/com/starlit/vrun/xposed/sensor/SensorHooker.kt`

| Hook 点 | 行为 |
| --- | --- |
| `dispatchSensorEvent(int handle, float[] values, int accuracy, long timestamp)` | before 阶段按 `handle → type` 覆写 `values`，并把 `timestamp` 替换为严格递增的 `SystemClock.elapsedRealtimeNanos()` |

覆盖的 sensor type：

- `TYPE_ACCELEROMETER` (1)
- `TYPE_GYROSCOPE` (4)
- `TYPE_ROTATION_VECTOR` (11)
- `TYPE_STEP_DETECTOR` (18)
- `TYPE_STEP_COUNTER` (19)

handle→type 映射实现在 `sensor/SensorTypeMap.kt`：

1. 优先反射 `BaseEventQueue.mSensors`（`SparseArray`，key 本身就是 handle）；
2. 其次反射 `BaseEventQueue.mManager` 调用 `SensorManager.getSensorList(TYPE_ALL)`，
   用 `Sensor.getHandle()` / 反射 `mHandle` 取 handle；
3. 完全拿不到 handle 时，退回用 type 作为索引。

## 轨迹与运动合成引擎

实现位置：`xposed/src/main/java/com/starlit/vrun/xposed/engine/`

- `RouteEngine.kt`：折线路线 + 顶点定长圆角 + 约 3 米等距重采样 + 闭环每圈轻微偏移；
  按单调时钟推进，输出位置、朝向、速度。
- `MotionSynth.kt`：从 `RouteEngine` 状态派生五路信号，全部共用
  `SystemClock.elapsedRealtimeNanos()` 时间基准，相邻采样时间戳严格递增：
  - 加速度计 = 机体系线性加速度 + 重力分量 + 每步一次约 60–80ms 高斯冲击 + 噪声；
  - 陀螺仪 = 偏航角速度 + 零偏 + 噪声；
  - 旋转矢量 = 对陀螺积分得到的四元数，加速度计里的重力方向由同一四元数旋出，二者自洽；
  - 步数按配速换算步频（165–180 spm），`STEP_DETECTOR` 每次给 `values[0]=1.0`，
    `STEP_COUNTER` 单调累加。

## 配置

配置名：`SharedPreferences("vrun_xposed")`，实现于
`xposed/src/main/java/com/starlit/vrun/xposed/config/ConfigStore.kt`。

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `enabled` | bool | `true` | 是否启用注入 |
| `paceSecPerKm` | int | `330` | 配速，秒/公里 |
| `loop` | bool | `true` | 是否闭环 |
| `route` | string | `""` | 路线 JSON，空则使用内置矩形示例路线 |

路线 JSON 形如：

```json
[{"lat":31.2304,"lng":121.4737},{"lat":31.2314,"lng":121.4737},{"lat":31.2314,"lng":121.4750},{"lat":31.2304,"lng":121.4750}]
```

模块入口（`XposedEntry.kt`）在被注入进程里通过
`getRemotePreferences("vrun_xposed")` 读取配置，读不到时回退默认值。设置页
（`SettingsActivity.kt`）运行在模块自身 App 里，写入模块本地
`SharedPreferences("vrun_xposed")`。

> 注意：完整的“设置页 → 被注入进程”远程配置同步需要 libxposed 的 service 通道
> （`io.github.libxposed:service` 与 service listener）。本模块为控制范围，未引入该依赖，
> 因此设置页写入的是模块本地 prefs，远程 prefs 的同步依赖框架实现，见“已知限制”。

## 设置页

`SettingsActivity` 声明为 launcher，纯代码构建 View（不用 Compose、不用 XML 布局），
可修改模拟开关与配速。

## AndroidManifest 与模块声明

- `AndroidManifest.xml` 声明 `SettingsActivity` 为 launcher；同时保留旧 Xposed 的
  `xposedmodule` / `xposeddescription` / `xposedminversion` / `xposedscope` meta-data
  作为兼容冗余。
- 现代 libxposed 真正识别模块依赖两个资源文件：
  - `xposed/src/main/resources/META-INF/xposed/module.prop`
  - `xposed/src/main/resources/META-INF/xposed/java_init.list`（入口类
    `com.starlit.vrun.xposed.XposedEntry`）
- 模块名称/描述来自 `AndroidManifest.xml` 的 `android:label` / `android:description`。

## 已知限制

1. **NDK 直读传感器覆盖不到**：本模块只能拦截 Java 层
   `SystemSensorManager$SensorEventQueue.dispatchSensorEvent`。如果 App 通过 NDK
   `ASensorManager` 直接读取硬件传感器事件，不经过该 Java 方法，则无法覆盖。
2. **GMS 需单独作用域**：Google Play 服务（`com.google.android.gms`）及其定位进程往往
   需要单独指定作用域，且 GMS 内部有额外的服务端/熔合校验，进程内 hook 不能保证覆盖
   Fused Location Provider 的全部路径。
3. **服务端判定无法在客户端绕过**：任何在服务端根据轨迹、传感器一致性、设备指纹等做的
   作弊判定，都无法由客户端注入绕过。
4. **PendingIntent 定位回调**：`requestLocationUpdates` 的 `PendingIntent` 重载会被阻断
   （不注册真实定位），但无法在缺少目标 App Context 的情况下安全注入 location extra，
   因此不主动发送合成位置。
5. **远程配置同步**：见上文，设置页与注入进程之间的远程 prefs 同步依赖 libxposed
   service 通道，本模块未接入；若需完整同步，可后续补 `io.github.libxposed:service`。
6. **Android 8.1–9（API 26–28）**：现代 libxposed 的 `onPackageLoaded` 标注为
   `@RequiresApi(Q)`，在这些旧版本上框架可能不会回调，模块将不生效。

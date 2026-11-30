# VGPS 单 APK：前端 + LSPosed 模块

本仓库现在只有 `app` 一个模块，`applicationId` 保持 `com.virtualrun.app`。同一个 APK
既是跑步路线前端（Compose 地图 + 系统 Mock Location），也是一个现代 libxposed / LSPosed
模块（hook 代码包名保持 `com.starlit.vrun.xposed.*`）。

- App 进程（`com.virtualrun.app`）负责地图选点、配速、开始/停止，并把配置写入
  `SharedPreferences("vrun_xposed")`；
- 被注入的目标 App 进程里，`XposedEntry` 通过 libxposed 的
  `getRemotePreferences("vrun_xposed")` 读取同一份配置，在进程内合成位置与传感器信号；
- 系统 Mock Location（`MockLocationService`）完整保留，它与 Xposed 注入是两条并行路径，
  互不影响。

## 安装步骤

1. `./gradlew :app:assembleDebug`，安装
   `app/build/outputs/apk/debug/app-debug.apk`。
2. 打开 LSPosed 管理器，这个 APK 会同时出现：
   - 「虚拟跑步」App（正常启动，前端界面）；
   - 同名/同包的模块（LSPosed 模块列表里会列出它）。
3. 在 LSPosed 里启用该模块，并选择作用域（推荐只勾选需要模拟的目标跑步 App，
   不要使用“全部应用”，避免不必要的注入）。
4. 打开「虚拟跑步」App 配置路线、配速和「Xposed 注入」开关。
5. 完全退出目标 App（从最近任务划掉，必要时强制停止），重新打开目标 App。模块的
   `onPackageLoaded` 只在目标进程启动时回调，已运行中的进程不会重新加载 hook。

## 作用域选择

- `META-INF/xposed/module.prop` 中 `staticScope=false`，因此作用域由 LSPosed 管理，
  scope 选择在 LSPosed 模块设置里完成。
- `XposedEntry.onPackageLoaded` 仍会跳过 `android` 系统包和模块自身
  `com.virtualrun.app`，不会 hook 自己。
- Google Play 服务（`com.google.android.gms`）及其定位进程如需要覆盖，需单独加入作用域；
  但 GMS 内部有额外的熔合/服务端校验，进程内 hook 不保证覆盖全部路径。

## 实时更新机制

配置通道为 `SharedPreferences("vrun_xposed")`，字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `enabled` | bool | Xposed 注入总开关 |
| `paceSecPerKm` | int | 配速，秒/公里 |
| `loop` | bool | 是否闭环 |
| `route` | string | 路线 JSON 数组：`[{"lat":..,"lng":..}, ...]` |
| `rev` | int | 每次前端修改 +1 |
| `paused` | bool | 暂停：位置停在原地、速度 0、不产生步数 |
| `originLat` | double? | 可选起点纬度（首个路线点，WGS-84） |
| `originLng` | double? | 可选起点经度（首个路线点，WGS-84） |

前端在选点、改配速、开关闭环、开始/停止、开关「Xposed 注入」、发送测试点时，都会写入
配置并把 `rev` 加一。

Hook 端不每帧读盘。`LiveConfig` 持有 `getRemotePreferences("vrun_xposed")` 的引用和上次
读到的 `rev`：

- `MotionSynth.synthesize()` / `LocationFactory.mockLocation()` 每次请求时，最多每 500ms
  读一次 `rev`（只读一个 int，轻量检查）；
- 只有 `rev` 变化时才重新读取全部字段并重建 `RouteEngine`；
- 重建时以当前 `SystemClock.elapsedRealtimeNanos()` 作为路线时间起点，不会把开机以来的
  elapsedRealtime 当成路线时间，也不会把路线时钟拨回 0；
- `paused=true` 时位置停在最后一次非暂停位置、速度 0，加速度只剩重力 + 噪声，步数不增加；
- 路线为空时位置固定在起点（`originLat`/`originLng`，缺省 0,0）、速度 0、不产生步数，
  并每秒最多打一条 WARN `no route configured, holding at origin`。

`LiveConfig` 实现位置：
`app/src/main/java/com/starlit/vrun/xposed/config/LiveConfig.kt`。

## LSPosed 识别模块依赖的文件

单 APK 化后，LSPosed 通过以下资源识别模块：

- `app/src/main/resources/META-INF/xposed/module.prop`
- `app/src/main/resources/META-INF/xposed/java_init.list`（内容为
  `com.starlit.vrun.xposed.XposedEntry`，与入口类完全一致）

模块名称/描述来自 `AndroidManifest.xml` 的 `android:label` / `android:description`。

## Hook 点清单

### 位置（`android.location.LocationManager`）

实现位置：`app/src/main/java/com/starlit/vrun/xposed/location/LocationHooker.kt`

| Hook 点 | 行为 |
| --- | --- |
| `getLastKnownLocation(String)` | 不调用原方法，直接返回 `LocationFactory` 合成的 `Location`，provider 保留传入值 |
| `getCurrentLocation(String, CancellationSignal, Executor, Consumer)` | 不调用原方法，向 `Consumer` 回调合成 `Location` |
| `requestLocationUpdates(...)` 全部重载 | 拦截注册，不调用原方法；`LocationListener` 重载由内部 `LocationFeeder` 周期性回调合成 `Location`；`PendingIntent` 重载仅阻断真实注册 |
| `isProviderEnabled(String)` | `gps` / `network` / `fused` 恒返回 `true`，其余走原方法 |

`LocationFactory` 合成的 `Location` 会反射把 `mIsMock` / `mIsFromMockProvider` 置为
`false`，`Location.isMock()` 与 `isFromMockProvider()` 恒为 `false`。

### 传感器（`android.hardware.SystemSensorManager$SensorEventQueue`）

实现位置：`app/src/main/java/com/starlit/vrun/xposed/sensor/SensorHooker.kt`

| Hook 点 | 行为 |
| --- | --- |
| `dispatchSensorEvent(int handle, float[] values, int accuracy, long timestamp)` | 按 `handle → type` 覆写 `values`；传给目标应用的 timestamp 保持原值 |

覆盖 `TYPE_ACCELEROMETER`、`TYPE_GYROSCOPE`、`TYPE_ROTATION_VECTOR`、
`TYPE_STEP_DETECTOR`、`TYPE_STEP_COUNTER`。handle→type 映射实现在
`sensor/SensorTypeMap.kt`。

## 轨迹与运动合成引擎

实现位置：`app/src/main/java/com/starlit/vrun/xposed/engine/`

- `RouteEngine.kt`：折线路线 + 顶点定长圆角 + 约 3 米等距重采样 + 闭环每圈轻微偏移，
  按单调时钟推进，输出位置、朝向、速度。构造时传入 `startNanos`，内部按
  `elapsedNanos - startNanos` 计算路线时间。
- `MotionSynth.kt`：从 `RouteEngine` 状态派生五路信号，配置由 `LiveConfig` 实时提供：
  - 加速度计 = 机体系线性加速度 + 重力分量 + 每步一次高斯冲击 + 噪声；
  - 陀螺仪 = 偏航角速度 + 零偏 + 噪声；
  - 旋转矢量 = 对陀螺积分得到的四元数，与加速度计重力方向自洽；
  - 步数按配速换算步频（165–180 spm），`STEP_DETECTOR` 每次给 `values[0]=1.0`，
    `STEP_COUNTER` 单调累加；
  - `paused=true` 时加速度只剩重力 + 噪声，不产生步数。

## 前端配置入口

前端实现位置：`app/src/main/java/com/virtualrun/app/ui/MainViewModel.kt` 与
`app/src/main/java/com/virtualrun/app/ui/OSMapScreen.kt`。

主界面底部新增可折叠的「Xposed 注入」区域，包含：

- 注入总开关（对应 `enabled`）；
- 状态行：`rev N · 已注入 M 个点 · 配速 X'YY"`；路线点数为 0 时改为红字
  「未设置路线，注入不会移动」；
- 说明：改动会实时生效，目标应用需重启一次加载 hook；
- 「发送测试点」按钮：把“路线起点往北 100 米”的位置写入配置并 `rev+1`，
  用于确认目标 App 是否跟随移动。

## 已知限制

1. **NDK 直读传感器覆盖不到**：只能拦截 Java 层
   `SystemSensorManager$SensorEventQueue.dispatchSensorEvent`；通过 NDK
   `ASensorManager` 直接读硬件传感器的事件不经过该 Java 方法，无法覆盖。
2. **GMS 需单独作用域且不完全可控**：Google Play 服务及其定位进程需要单独作用域，
   且 GMS 内部有额外校验，进程内 hook 不能保证覆盖 Fused Location Provider 全部路径。
3. **服务端判定无法在客户端绕过**：任何在服务端根据轨迹、传感器一致性、设备指纹等做的
   作弊判定，都无法由客户端注入绕过。
4. **PendingIntent 定位回调**：`requestLocationUpdates` 的 `PendingIntent` 重载会被阻断
   （不注册真实定位），但无法在缺少目标 App Context 的情况下安全注入 location extra。
5. **没有路线时原地不动**：`route` 为空或少于 2 个点时，`RouteJson.parse` 返回空列表，
   hook 端不再回退到内置演示路线，而是把位置固定在起点（首个路线点写入的
   `originLat`/`originLng`，没有则 0,0），速度与步数为 0，并每秒最多打一条 WARN
   `no route configured, holding at origin`。
6. **配置变化会重建路线引擎**：`rev` 变化（包括暂停/恢复）都会重建 `RouteEngine`，路线
   时间从当前 `elapsedRealtimeNanos()` 重新开始；暂停时位置冻结在原地，但恢复后从新路线
   起点继续，不会从冻结点续跑。
7. **Android 8.1–9（API 26–28）**：现代 libxposed 的 `onPackageLoaded` 标注为
   `@RequiresApi(Q)`，这些旧版本上框架可能不会回调，模块不生效。

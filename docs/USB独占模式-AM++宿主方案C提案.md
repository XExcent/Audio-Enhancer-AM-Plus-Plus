# USB 独占模式（绕过 Android SRC）AM++ 宿主方案 C 技术提案

本文面向 **AM-plus-plus（`Zennmn/AM-plus-plus`，参考提交 `dc0c36b`）** 作者，整理了围绕 Apple Music Android 客户端与 AM++ 插件机制开展的 PoC 1（Apple Music `7.1.0-beta` build `1629` 音频管线验证）、PoC 2（AM++ 插件运行时与底层能力验证）与 PoC 4（Android 14+ 宿主 `AudioTrack` 创建前请求逐比特混音器与 `PCM_FLOAT` 无损对齐），并给出在 AM++ 宿主与 Plugin API 层实现真正 **USB Audio Class 1.0/2.0 用户态独占直出（Hybrid C1 + C3-FD）** 的可行性结论与工程提案。

---

## 1. 背景与现状：为什么需要宿主方案 C

### 1.1 PoC 4（Android 14+ 系统 API）的能力与天花板

本插件（`com.excent.audioenhancer`）在 `1.1.2` 已通过 **PoC 4** 显著改善 Android 14+ 原生 `AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT` 的兼容性：

- 在 `AudioTrack` 构造及 `AudioTrack.Builder.build()` **之前** 先申请 `setPreferredMixerAttributes(..., MIXER_BEHAVIOR_BIT_PERFECT)`，避免在 `AudioTrack.play()` 时才修改导致 AudioFlinger 建轨锁定的混音策略无法切换；
- 针对 Apple Music 高解析（24-bit / 48, 96, 192 kHz ALAC）强制输出的 `ENCODING_PCM_FLOAT`，在写缓冲 Hook 中以双精度逆标定零误差还原为 USB DAC 原生声明的 `ENCODING_PCM_32BIT` / `ENCODING_PCM_24BIT_PACKED`。

然而，**系统 `MIXER_BEHAVIOR_BIT_PERFECT` 无法取代用户态 USB 独占模式**，根本限制如下：

1. **Android 8–13（API 26–33）完全无该 API**；
2. **OEM / 厂商音频 HAL 覆盖有限**：部分设备虽接入支持 UAC2 的 USB DAC，但系统未在 `AudioManager.getSupportedMixerAttributes()` 暴露 `MIXER_BEHAVIOR_BIT_PERFECT` 项，或底层仍走 Android AudioFlinger 重采样 / SRC、系统音量曲线或音效管线；
3. **DSD / DoP 与精细硬件时钟控制缺失**：标准 `AudioTrack` + AudioFlinger mixer attributes 无法直接向 DAC 发送 UAC1/UAC2 原生 `SET_CUR` 采样率切换、DoP / Native DSD 帧以及精确端点 isochronous 反馈同步。

因此，要像海贝 / UAPP 一样在 Android 全版本上稳定绕过 Android SRC，必须走 **`UsbManager.openDevice()` 获取 `usbdevfs` 文件描述符 + 用户态 libusb / USB Isochronous（异步等时传输）直驱 DAC**，由插件（或宿主接口）在宿主进程内拦截 Apple Music 的 PCM 输出流并改写时钟反馈。

---

## 2. PoC 1 实证：Apple Music `7.1.0-beta (1629)` 音频管线完全可控

基于对 `com.apple.android.music` `7.1.0-beta` build `1629`（`base.apk` + `split_config.arm64_v8a.apk`）的静态分析验证：

1. **音频输出全部经过 Java 层 `android.media.AudioTrack`**：
   - 未发现通过 `libaaudio.so` / `OpenSLES` 直接创建原生音频输出流路径；原生库 `libandroidappmusic.so` 仅负责通过 `SVAudioDecoderJNI` / `SVAlacAudioDecoder` 等解码 AAC / ALAC 为 PCM；
   - 播放器核心路由在 **`com.google.android.exoplayer2.audio.DefaultAudioSink`**（`DefaultAudioSink$Configuration.createAudioTrackV21` 直接调用 5 参构造 `new AudioTrack(AudioAttributes, AudioFormat, int bufferSizeInBytes, int mode, int sessionId)`），电台/HLS 次要路径使用 Media3 `AudioTrack.Builder.build()`；
   - `base.apk` 自身未实现 `AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT`、`android.hardware.usb.host` 或 `USB_DEVICE_ATTACHED`。

2. **关键格式行为：24-bit 高解析全部先转为 `ENCODING_PCM_FLOAT`**：
   - 16-bit / 44.1 kHz ALAC 与 AAC 输出 `ENCODING_PCM_16BIT`（原生采样率）；
   - 24-bit / 48, 96, 192 kHz ALAC 经过 **`com.google.android.exoplayer2.audio.FloatResamplingAudioProcessor`**（除少量旧机型白名单外默认开启），将有符号 24-bit 样本按 `(s24 << 8) * 4.656612875245797E-10` 缩放到 float32；基于边界全量及跨度抽样验证（见 `UsbOutputChecks`），逆变换 `Math.round(sample * (2147483647.0 / 256.0))` 均实现 **0 LSB 误差** 无损还原。

3. **写入、时钟与音量闭环全部落在 Java `AudioTrack` 边界**：
   - PCM 写入走 `AudioTrack.write(ByteBuffer, int, int /* WRITE_NON_BLOCKING */)` 及 4 参时间戳重载；
   - 播放进度与 A/V 同步依赖 `AudioTrackPositionTracker` 轮询 `getPlaybackHeadPosition()`、`getPlayState()`、`getTimestamp(AudioTimestamp)` 与反射 `getLatency()`；
   - 音量平衡（Sound Check）与交叉淡入（Crossfade）走 `AudioTrack.setVolume(float)`。

**结论**：只要在宿主进程内 Hook / 代理 `android.media.AudioTrack` 边界，即可 100% 接管 Apple Music 的 PCM 数据、时钟进度回调与音量控制，无需额外修改原生解码器 `.so`。

---

## 3. PoC 2 实证：AM++ 当前插件沙箱与原生加载能力分析

基于对 `AM-plus-plus`（`dc0c36b`）源码的逐文件核查：

1. **插件打包与加载限制（`plugin-runtime/.../PluginPackages.kt` & `PluginManager.kt`）**：
   - `PluginManifest.parse`（`PluginPackages.kt:21-35`）严格要求 `formatVersion == 1`、`apiVersion == 1`、`minAndroidApi >= 26`；
   - `PluginStore.prepare`（`PluginPackages.kt:96`）仅允许 ZIP 内包含 `plugin.json`、`code.jar`（`PluginPackages.kt:183` 仅限 `classes*.dex` 与 `META-INF/*`）以及 `assets/*`；
   - 解压目录位于宿主应用私有路径 `<filesDir>/ampp-plugins-v1/versions/<id>/<uuid>/`（`PluginManager.kt:29`，SELinux 标签为 `app_data_file`）；
   - `PluginManager.start` 使用 `DexClassLoader(File(installed.directory, "code.jar").path, application.codeCacheDir.path, null, AmppPlugin::class.java.classLoader)`（`PluginManager.kt:63-64`），其中 **`librarySearchPath = null`**，未挂载任何 native 库目录。

2. **Hook 运行时与 `AudioTrack` 兼容性（`hook-runtime/.../ModernXposedRuntime.kt` & `PluginManager.kt`）**：
   - `PluginCallbacks.invoke`（`PluginCallbacks.kt:7-38`）与 `ModernXposedRuntime.hookMethod`（`ModernXposedRuntime.kt:54-81`）基于 libxposed API 102（最低要求 `apiVersion >= 102`，见 `HookEntry.kt:56`），完整支持 `beforeHookedMethod` 参数篡改（`call.arguments.copyInto(param.args)`）与 `afterHookedMethod` 提前返回/替换结果（`call.returnResult(...)`），对 `android.media.AudioTrack` 及其构造函数无屏蔽限制；
   - AM++ 自带功能中，`AutoMixFeature`（`AutoMixFeature.kt`）与 `AppleMusicAutoMixTarget`（`AppleMusicAutoMixTarget.kt`）仅 Hook 播放器/渲染器组件（`SVAudioRendererV2` 等）实现 PCM 均衡，不触碰 `AudioTrack` 本身；
   - `PluginContext`（`PluginContext.java:8-22`）当前仅暴露 `API_VERSION = 1` 与基础宿主信息/资源锁/Hook 能力，尚无原生库或 USB 设备通信接口。

3. **AM++ 宿主本身已具备成熟的 `.so` 分发与多模式加载基础设施**：
   - `app/build.gradle.kts:104` 与 `host-applemusic/build.gradle.kts:30` 已集成 `org.luckypray:dexkit:2.2.0`（携带原生库 `libdexkit.so`）；
   - `HookEntry.onModuleLoaded`（`HookEntry.kt:43-46`）通过 `getModuleApplicationInfo()` 采集模块主 APK 与 split APK 路径；
   - `AppleMusicDexKitResolver.loadPackagedDexKit`（`AppleMusicDexKitResolver.kt:790-828`）已验证：无论是 LSPosed、NPatch Manager 还是 NPatch Embedded（便携重打包模式），均可从 `moduleApkPaths` 定位 `lib/<abi>/*.so` 并完成原生库加载（工程注意事项：其回退解压路径 `AppleMusicDexKitResolver.kt:810-824` 若增加 `target.setReadOnly()`，可更符合 Android 14+ 动态代码加载只读要求，类似 `PluginPackages.kt:102` 的实践）。

---

## 4. 方案对比与选型结论：为什么推荐 Hybrid `C1 + C3-FD`

围绕 USB 用户态独占驱动（libusb / `usbdevfs`）与 USB 权限授权两条主线，对比三种候选架构：

| 方案 | 架构方式 | 主要问题 / 阻塞项 | 结论 |
| --- | --- | --- | --- |
| **C2（纯插件内置 `.so`）** | 将 `.so` 打包进插件 ZIP `assets/`，由插件释放到私有目录后 `System.load()` | 1. 受制于 Android 10+ W^X / SELinux（目标宿主位于 `app_data_file` 上下文，部分机型/ROM 严禁或告警从 `app_data_file` 加载可执行 ELF）；<br>2. 每次插件升级都要维护多 ABI 原生交叉编译工具链，且插件包体积暴涨与 `PluginStore` `app_data_file` 安全模型相左；<br>3. 不具备独立的模块清单（无法承接 `USB_DEVICE_ATTACHED` 等宿主级便利）。 | **不推荐** |
| **C3-PCM（AM++ 独立服务转发 PCM）** | AM++ 单独申请权限/打开 DAC，Apple Music 进程通过 Binder/SharedMemory 把 PCM 推给 AM++ 进程 | 1. **在 NPatch Embedded（免 Root 内置模块模式）下失效**：模块作为普通独立 App 与重打包宿主隔离或根本未独立安装，跨进程 Binder 服务查找受 Android 11+ `<queries>` 包可见性限制且易被系统杀后台；<br>2. 需常驻前台 `MediaPlayback` 通知与保活服务，且跨进程环形共享内存 + 音频实时调度线程（`SCHED_FIFO` / 高优先级线程）复杂度、功耗与爆音风险明显高于同进程 `write`。 | **不推荐** |
| **Hybrid `C1 + C3-FD`（推荐）** | **C1：AM++ 模块 APK 内置轻量级 `libusbdac.so`（`jniLibs/<abi>/`），由 `plugin-api` v2 暴露受控 `UsbAudioService` 接口直接在宿主进程内执行等时传输；<br>C3-FD：AM++ 可选提供透明零交互权限代理 Activity 并将 `ParcelFileDescriptor` 经 `Bundle`/`IBinder` 传回，NPatch Embedded 下自动回退进程内 `UsbManager.requestPermission()`** | 兼顾 LSPosed（Root）、NPatch Manager、NPatch Embedded 三种注入形态：<br>• Native `.so` 随 AM++ APK `apk_data_file`（或模块提取目录只读）加载，**完全绕开插件 ZIP 内置 `.so` 的安全性与体积问题**；<br>• 音频环形缓冲与等时 URB 提交在 Apple Music 进程直连内核 `usbdevfs` fd，**零跨进程音频拷贝与延迟抖动**；<br>• 无新增后台常驻 Service、无额外前台通知。 | **最优解** |

---

## 5. Hybrid `C1 + C3-FD` 详细技术提案

本提案建议将实现拆分为三个正交、低侵入的模块，全部向后兼容现有 `apiVersion = 1` 插件。

### 5.1 宿主原生层：`libusbdac.so`（C1 核心）

- **位置**：随 AM++ Gradle 工程以 CMake / NDK 构建，产出位于 `jniLibs/<abi>/libusbdac.so`（建议至少覆盖 `arm64-v8a` 与 `armeabi-v7a`）。
- **页对齐要求**：必须开启 16 KiB ELF 页对齐链接参数 `-Wl,-z,max-page-size=16384`（适配 Android 15+ 16KB Page Size 设备）。
- **体积控制**：仅保留最小 USB Audio Class 1.0/2.0 描述符解析、`usbdevfs` 等时 URB 提交（`ioctl(USBDEVFS_SUBMITURB)` / `REAPURB` 或最小裁剪版传输后端、`claim_interface`、`set_interface`、`SET_CUR` 采样率协商与单调时钟头位置统计），无需引入完整重型 C++ 运行时，体量显著小于 `libdexkit.so`。
- **加载方式**：复用 `HookEntry.onModuleLoaded`（`HookEntry.kt:43-46`）与 `AppleMusicDexKitResolver.loadPackagedDexKit`（`AppleMusicDexKitResolver.kt:790-828`）的多路径探测逻辑，确保无论在 LSPosed 还是 NPatch（含 Embedded）下都可稳定 `System.load`（并在回退释放至 `codeCacheDir` 时补充 `setReadOnly()`）。

### 5.2 Plugin API v2 扩展（向后兼容 v1）

建议在 `plugin-runtime` 与 `plugin-api` 中允许兼容范围为 `apiVersion in 1..2`（旧 v1 插件不受任何影响），新增最小接口面：

1. **Manifest 兼容（`PluginPackages.kt`）**：
   - 将 `PluginPackages.kt:24` 从 `require(json.getInt("apiVersion") == 1)` 调整为 `require(json.getInt("apiVersion") in 1..2)`；
   - 可选增加能力声明字段（如 `"capabilities": ["usb-audio"]`）或保持仅由宿主运行时通过 `PluginContext.API_VERSION` 与可选方法检测，使单一插件 ZIP 同时兼容旧版 AM++ v1 与新版 AM++ v2。

2. **受控原生 USB 音频能力接口（`PluginContext` + `UsbAudioService`）**：
   - 在 `PluginContext`（`PluginContext.java`）新增 default / 新版接口方法：
     ```java
     int API_VERSION = 2;
     UsbAudioService getUsbAudioService(); // 若设备无 USB Host 能力或宿主不提供则返回 null
     ```
   - `UsbAudioService` 由宿主 `plugin-runtime` 基于 `libusbdac.so` 与 Android `UsbManager` 实现，仅对 Audio Class 设备开放：
     - **设备与描述符查询**：枚举已连接 `USB_CLASS_AUDIO`（Class `0x01`）外设，解析支持的线性 PCM 位深（16/24/32）、采样率、声道及 UAC1/UAC2 同步类型（Asynchronous / Adaptive / Synchronous）与 DoP/DSD 能力；
     - **会话生命周期与权限桥接**：`openStream(UsbAudioConfig)` 返回 `UsbAudioSession`，并在宿主侧校验目标设备确属音频接口后方允许打开并执行 `UsbDeviceConnection.claimInterface(..., true)`；
     - **流式写入与同步状态**：`writePcm(ByteBuffer, int offset, int size, int timeoutMs)`、`pause()`、`flush()`、`setVolume(float)`（支持 UAC Hardware Volume Feature Unit 或优雅退回软件浮点增益）、`getClockState()`（返回准确已播放帧数 `playbackHeadFrames` 与估算驱动延迟 `latencyMs`，供 `AudioTrackPositionTracker` 读取）；
     - **设备拔出 / 抢占回调**：监听 `ACTION_USB_DEVICE_DETACHED` 并立即停止 URB 提交、通知插件恢复系统输出，避免悬空 fd 死锁。

3. **可选：`PluginHooks.deoptimize(Executable)`**：
   - 当前 `PluginHooks.java` 仅提供 `observe` 与 `hook`。若高版本 ART 对 `DefaultAudioSink` / `AudioTrack.write` 热路径发生激进内联，建议在 `PluginHooks` 补充 `boolean deoptimize(Executable target)`（透传 libxposed `XposedInterface.deoptimize`），可一并增强插件对高频 `AudioTrack` 写入方法的拦截确定性。

### 5.3 USB 设备权限代理与回退策略（C3-FD 混合机制）

Android 插入 USB DAC 时，调用 `UsbManager.requestPermission()` 默认会弹出系统授权确认框。利用 **Hybrid C3-FD** 可兼顾流畅体验与全模式兼容：

1. **模式 A（LSPosed / NPatch Manager，AM++ App 独立存在）**：
   - 在 AM++ `app/src/main/AndroidManifest.xml` 中注册带 `<intent-filter><action android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED" /></intent-filter>` 的轻量级透明 `UsbPermissionProxyActivity`（配置仅匹配 `class="1"` 的 `usb_audio_device_filter.xml`）；
   - 用户一旦在插入 USB DAC 时勾选「默认打开 / 始终允许 AM++ 访问」，AM++ 模块进程侧即持有合法 USB 权限；
   - 当宿主进程（Apple Music）触发独占请求时，插件通过 AM++ 的 `UsbAudioService` 拉起透明 `UsbPermissionProxyActivity`（仅透传 `Bundle` 中的匿名 `IBinder` 回调或结果 `Intent`），在无感/一次性授权下打开 `UsbDeviceConnection` 并将底层只含该特定音频接口控制权的 `ParcelFileDescriptor` 跨进程传回 Apple Music 进程，即刻退出，**无需任何常驻 Service 或跨进程音频传输**。

2. **模式 B（NPatch Embedded / 宿主无法访问 AM++ 包名时的自动回退）**：
   - 若运行时探测未发现独立的 AM++ 代理组件（`PackageManager.resolveActivity == null` 或 `SecurityException`），`UsbAudioService` 自动回退到在 **当前目标宿主进程（Apple Music）内** 直接调用系统标准 `UsbManager.requestPermission(device, pendingIntent)`，取得 `UsbDeviceConnection` 的 fd 后同样交给同进程 `libusbdac.so` 驱动。
   - 两条路径共用同一套 `UsbAudioService` Java/JNI 会话与 `libusbdac.so` 等时传输引擎，对插件层完全透明。

---

## 6. 安全边界与最小风险原则

为避免给 AM++ 宿主带来商店审核、权限滥用或系统稳定性风险，建议在宿主层严格实施以下边界：

1. **不申请冗余敏感清单权限**：`USB_PERMISSION` 属于运行时标准 USB Host 弹窗/挂载过滤权限，并非敏感存储或定位权限；仅通过 `<uses-feature android:name="android.hardware.usb.host" android:required="false" />` 声明可选硬件特性，不影响无 OTG 设备安装更新；
2. **设备白名单与内核接口强校验**：`PluginContext.getUsbAudioService()` **不得**向插件暴露通用裸 `UsbDeviceConnection.getFileDescriptor()` 去读写大容量存储、HID、CDC 调试口或非音频端点；必须在宿主/JNI 层校验 USB 接口描述符为 `USB_CLASS_AUDIO`（`bInterfaceClass == 0x01`）且仅允许 claim 音频流与音频控制接口；
3. **资源互斥占用（`claimResource`）**：同一时间仅允许一个插件独占打开 `UsbAudioService` 会话（复用 `PluginContext.claimResource("usb-audio-exclusive", true)`，见 `PluginManager.kt:144-147`）；
4. **生命周期自动兜底**：插件 `session.scope.onClose`（`PluginManager.kt:143`）、设备拔出或播放器暂停超时（如 >10 秒静默）时，宿主运行时自动释放 `usbdevfs` interface，归还内核 ALSA `snd_usb_audio` 控制权，确保系统通知音、通话与其它音乐 App 在切出后立即恢复正常发声；
5. **插件未启用时零开销**：仅当插件显式调用 `getUsbAudioService()` 并开启 USB 独占会话时才懒加载 `libusbdac.so` 与注册 USB 广播。

---

## 7. 建议的 AM++ 上游拆步落地清单

若 AM++ 作者认可方案 C（Hybrid `C1 + C3-FD`），建议按以下阶段低风险合入：

1. **阶段 1 — API 准备与 Native 验证**：
   - `plugin-api`：升级 `API_VERSION = 2`，新增 `UsbAudioService`（含枚举、打开会话、写入、时钟头与音量控制）及可选 `PluginHooks.deoptimize`；
   - `plugin-runtime`：`PluginManifest.parse` 支持 `apiVersion in 1..2`，修复/加固回退 `.so` 提取的 `setReadOnly()`；
   - 新增独立 CMake 原生模块构建 `libusbdac.so`（启用 16KB 页对齐），先通过独立测试 App 实测主流小尾巴（UAC1/UAC2 异步反馈、16/24/32-bit PCM 与 DoP）的稳定性与拔插恢复。
2. **阶段 2 — 进程内回退链路上线（NPatch Embedded 通用基线）**：
   - 实现不依赖代理 Activity 的进程内 `UsbManager.requestPermission()` -> `libusbdac.so` 完整链路，完成 `audioenhancer` 插件端对 `AudioTrack` + `FloatResamplingAudioProcessor` + `AudioTrackPositionTracker` 的全流程对接实机验证。
3. **阶段 3 — 增强无感授权（可选 C3-FD `UsbPermissionProxyActivity`）**：
   - 在 `app/src/main/AndroidManifest.xml` 增加受 Audio Class 过滤的 `USB_DEVICE_ATTACHED` 透明代理 Activity，在 LSPosed 与 NPatch Manager 场景消除每次重进 Apple Music 的重复权限弹窗。

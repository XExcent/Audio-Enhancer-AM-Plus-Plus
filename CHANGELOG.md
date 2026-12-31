# 更新日志

## 1.7.9 · 2027-01-01

### 空间音频预加载与切歌选轨修复

- **分开准备下一首和启动当前曲目**。与支持新协议的 SpatialEnhancer（联调版本 1.5.3-test.6）配合时，AE 仅在确认下一首的队列身份后发出预取计划，等该曲目成为当前项再提交。队列顺序不明时跳过预取。AE 不增加额外的等待或静音步骤。
- **修复快速切歌时音轨列表可能为空或被旧结果覆盖的问题**。宿主先切歌时，匹配的选轨结果可以补齐菜单。连续切歌保留后续曲目的有效任务，清空队列、重新点播或播放器释放后会丢弃过期回调。
- **保留手动选轨**。网络通知不会取消正在处理的手动音质请求。关闭 Sing 后，已选立体声音轨满足要求时无需重新加载。

### 安装与兼容性

在 AM++ 中覆盖导入 `AudioEnhancer-1.7.9.zip`，然后彻底退出并重启 Apple Music。保留原有 v1/v2 桥接兼容性，无需安装 SE 即可使用 AE 的其他功能。本版未修改 USB 原生传输。

已通过架构检查、JVM 模拟与随机序列测试、双架构插件包校验。Apple Music 与 SE 的实际起播效果和 USB DAC 播放仍待真机验证。详见[联调说明](docs/AE-START.md)。

## 1.7.8 · 2026-12-31

### USB 独占后台抗低功耗抖动、帧损失预算与直接双向绝对音量联动

- **收紧 USB 事件线程 ADPF 性能提示目标并补齐每毫秒反馈工作量保活**：默认启用 Android ADPF 性能提示，目标周期取 OUT 传输窗口与显式异步反馈周期中的较小值（如 FIIO KA13 High-Speed UAC2 从 `8 ms` 收紧至 `1 ms`，在诊断快照显示 `targetUs:1000`），并同时汇总事件线程上成功重提交的 OUT 音频与 IN 反馈回调工作耗时，使后台每 `1 ms` 唤醒都能持续续期 ADPF 会话；同时将平稳播放期间后台跨线程同步 EP0 `GET_CUR` 硬件音量复核周期从 `1 s` 放宽至 `15 s`（音量调节、解静音、重开与恢复仍即时读写核验），减少普通优先级线程争抢 `libusb` 事件锁及打断 DAC EP0。
- **引入 [usbdac 风格的真实 PCM 丢帧预算](docs/USB-PERFORMANCE.md) 与严格重建滑窗**：
  - 原生 ISO 完成回执仅对真实音乐区间按完整帧逐包核算缺额，分开处理静音填充、跨批 `24 ms` 连续断流与 10 秒线性恢复的 `100 ms` 累计音乐帧预算，确认丢帧后撤销当前播放会话的逐比特标识；
  - `UsbTrackRecoveryStateMachine` 收敛为绑定物理连接世代的严格 30 秒 3 次不可变时间戳滑动窗口（150 ms 退避），移除提前清零漏洞。
- **保留非致命丢包现场与批量显式反馈规划**：减少显式反馈逐包规划中的重复加锁与统计写入，精简原生库导出与未使用代码；`aeUsb` 除首次触发 ISO 熔断的完整时间线与按包长度异常统计（`shape`）外，在未熔断的非致命丢包场景下亦保留最大回调间隔异常现场（`badOut` / `badIn`，优先记录真错包而非零长反馈包）及最近 4 条异常音频批次（`recentBadOut`），不会被后续正常传输挤掉。
- **恢复 `v1.5.5` 风格直接双向绝对音量联动，修复后台无法上调与调到 `0` 后无法恢复**：提取纯 JVM 电平触发状态机 `usb/model/UsbAbsoluteVolumeStateMachine`，在「系统音量联动」开启时对 `USB`、`有线耳机` 与 `扬声器`（含 `libusb` 解绑内核 `snd-usb-audio` 后的本地媒体路由及小米 HyperOS 150 级精细音量）统一执行 1:1 双向绝对同步，移除启动 `1/15` 强制降音、单步步进门控与 60% 重插恢复上限；修复后台周期轮询仅允许降音以及 `0` 静音后受 `STREAM_MUTE_CHANGED_ACTION` / 锁存静音标记影响无法回调的问题，保留关闭联动时的按 DAC 独立 `0–100%` 音量记忆。

### 架构门禁与验证

- 根包零新增文件；`UsbVolume` 遗留可变实例字段豁免清零移除（12→0），`UsbAudioDeviceController.java`（2296→2262）、`SettingsModulePage.kt`（878→874）与 `UsbExclusiveOutput.java`（1564→1563）基线进一步向下收紧；新增纯状态机 `UsbAbsoluteVolumeStateMachine`（2,500 序列）及收敛后的 `UsbTrackRecoveryStateMachine` / `UsbVolumeSafetyStateMachine` 均纳入运行时 `>= 2,000` 序列随机不变式覆盖门禁。

### 安装与验证

下载 `AudioEnhancer-1.7.8.zip`，在 AM++ 中覆盖导入并**彻底退出重启 Apple Music**（确保加载新版双架构原生库 `libaudioenhancer_usb.so`）。首次连接或切换 DAC 试用时请先留意当前系统媒体音量。

NDK Clang 19（`aarch64-linux-android26` 与 `armv7a-linux-androideabi26`，`-std=c++17 -Wall -Wextra -Werror` 及 `constexpr static_assert`）完整编译链接通过全部 27 个核心对象与 34 个原生 C++ 测试；1,750,384 项本地自动化检查通过（含 2,376 项源码/字节码/全模型模糊覆盖门禁、1,694,105 项随机状态机不变式、49,045 项 Sing 集成检查、1,137 项 USB 生命周期检查、520 项选轨检查、497 项 NeriPlayer 策略与报告检查、440 项 USB 挂载回执与音量检查、422 项 USB 输出检查、411 项 Sing 1635 真矢量视觉模拟宿主检查、352 项路由权威检查、318 项菜单与徽标检查、299 项 USB 交接与自动重建闭环检查、117 项配置检查、55 项渲染接缝检查、54 项宿主兼容检查，以及 Apple Music 1635 实包合约与双架构 R8 发布包 `min-api 26` DEX 校验）。本次改进结合真机后台低功耗抖动日志完成，`1.7.8` 合入版在实体手机与物理 DAC 上的后台长时播放及双向绝对音量表现仍待真机实测验收。

## 1.7.7 · 2026-12-30

### High-Speed UAC2 原生 ISO 突发错包计分修复

- **修复 High-Speed UAC2 后台 1 ms 微帧抖动误触发 `IsoPacketErrorBurst` 重连**：结合 `v1.7.6` 真机诊断日志（小米 Android 17 + FIIO KA13 `interval=1` / `intervalsPerSecond=8000` / 64 包 = 8 ms 每批传输）定位到原生 `usb_iso_transfer_health.h` 原先按单个 ISO 包累加并硬编码 `kIsoPacketErrorFailureScore = 8`——在 High-Speed `125 µs/包` 下仅 **1 毫秒** 后台调度抖动（8 个微帧包失败）就会打满 8 分并触发 `markTransportFailed → FreshOpen` 杀掉健康流（即使显式异步反馈全程 `Locked` 且紧跟其后的 6 批在途传输全部成功）。
- **新增可复现原生补丁 `vendor/neriplayer-ampp-iso-health.patch`**：在 `usb_iso_transfer_health.h` 与 `usb_exclusive_transfer_run.cpp` 中保留 `kIsoPacketErrorFailureScore = 8` 及旧 2 参接口完全兼容，新增按 `intervalsPerSecond` 换算等效毫秒且溢出安全的 `constexpr` 计分：
  - 局部错包传输（该批仍有音频包正常完成）：≤ 1 ms 计 `+1` 分、> 1 ms 封顶计 `+2` 分（紧跟 1~2 批健康传输即 `-1` 归零，不再误杀健康流；连续 4 批严重局部错包 = 32 ms 仍快速熔断 `FreshOpen`）；
  - 100% 全错传输（该批 0 音频包完成）：封顶计 `+3` 分（可承受单次 8~16 ms 后台唤醒尖峰；连续 3 批全错 = 24 ms 仍立即熔断 `FreshOpen`）；
  - `LIBUSB_TRANSFER_NO_DEVICE`、非 `COMPLETED` 传输错误、显式异步反馈时钟失效、1500 ms 传输停滞超时以及 `playerDroppedBytes` / `UsbFrameAccounting` 记账与 `v1.7.6` 自动重建音轨闭环均保持原样严格生效。
- **GPL-3.0 溯源与同步脚本**：同步更新 `vendor/sync-neriplayer-usb.sh`、`vendor/NERIPLAYER-USB.md` 及 C++ 单测 `usb_iso_transfer_health_test.cpp`、`tests/neri/usb_port_matrix.cpp`。

### 安装与验证

下载 `AudioEnhancer-1.7.7.zip`，在 AM++ 中覆盖导入并**重启 Apple Music**（确保加载新版双架构原生库 `libaudioenhancer_usb.so`）。首次连接或切换 DAC 试用时请先断开耳机或调低功放音量。

NDK Clang 19（`aarch64-linux-android26` `-std=c++17 -Wall -Wextra -Werror`）编译通过全部 C++ 单测并以编译器原生 `constexpr static_assert` 验证 High-Speed/Full-Speed、真机 17 错包回放及 `INT_MAX`/`INT_MIN` 零溢出；1,688,770 项本地自动化检查通过（含 2,350 项源码/字节码/全模型模糊覆盖门禁、1,632,314 项随机状态机不变式、Apple Music 1635 实包合约及双架构 R8 发布包 `min-api 26` DEX 校验）。本次修复由 `v1.7.6` 真机日志锁定根因，`1.7.7` 后台实测表现仍待真机验收。

## 1.7.6 · 2026-12-30

### USB 独占自动恢复闭环、硬件音量故障恢复与原生触发摘要日志

- **修复 `SameHandleRearm` 与原生 `stopRequested=true` 冲突**：原生驱动 1500 ms 传输停滞超时后会在旧传输资源尚未回收前将 `stopRequested` 置为 `true`，导致直接调用 `playPlayerPcm` 被 `usb_exclusive_transfer_run.cpp:402-411` 拒绝。现于 `UsbAudioDeviceController.rearmSameHandle` 先执行 `USB.pausePlayerPcm(s.handle)`（触发原生 `stopStreamingInternal` 清理旧传输/事件线程并将未播 PCM 保留至 `playerReplayBuffer`）、核验帧队列一致性、通过 `NeriSession.invalidateGainGuard()` 重置增益保护并复核权限与安全音量后再启动 `playPlayerPcm`（同步补齐 `recoverStall` 增益保护重置），恢复成功后跳过已过期的旧 `runtimeReport` 采样直接续调度监控。
- **建立终止故障后的宿主 `AudioTrack` 有界自动重建闭环（覆盖显式异步反馈 `FreshOpen` 与后台断供重启失败）**：
  - 结合 Apple Music 7.1.0 (1635) 静态合约分析，`DefaultAudioSink.writeBuffer` 收到 `-6`（`ERROR_DEAD_OBJECT`）时直接抛出 `WriteException` 而不调用 `flush()`，且 `SVAudioRendererV2` 会静默吞掉该异常导致永久失声直至手动拖动进度条；
  - 新增纯 JVM 零 Android/反射依赖状态机 `usb/model/UsbTrackRecoveryStateMachine` 与宿主 ACL `host/UsbExoHostHooks.installDefaultAudioSinkRecoveryHook`（拦截 `DefaultAudioSink.handleBuffer(ByteBuffer, long)`）：当发生 `FreshOpen`（队列非空拒绝原地重开，真机实测于小米 Android 17 + FIIO KA13 后台复现）、`SameHandleRearm` 失败、传输错误或后台断供后 `startWhenReady` 重启失败时，先以 `WAIT_CLOSE`（最长 4 s）等待旧句柄确认关闭与关闭屏障通过，再自动触发 `DefaultAudioSink.flush()` 在当前精确播放时间戳无缝重建音轨并恢复播放；
  - 严格保留安全护栏：不修改 `vendor/neriplayer` 上游驱动，队列非空仍禁止原地重开，拔出/失权/禁用/路由隔离/原生杜比旁路/未播放/首次打开协商失败一律 fail-closed 拒绝重建，限制 30 秒滑窗内至多重建 3 次（最小退避 150 ms，稳定确认推进 10 秒自动重置预算，跨插拔周期独立隔离）。
- **完善硬件音量周期验证失败后的安全恢复**：在 `usb/model/UsbVolumeSafetyStateMachine` 增加按插拔周期隔离的硬件故障锁定（`markHardwareFault` / `wantsHardware` / `clearHardwareFault`）。周期 1 秒硬件音量回读失败时：原生保持 `focusMuted=true` 静音下执行 1 次有界静音重试（`SET_CUR + GET_CUR` 核验一致后再经 4 步受保护流程解除静音）；持续失败时绝不在队列非空时调用 `restoreHardwareVolume` 防止全音量重放，锁定该插拔周期为软件音量并通过上述重建闭环在安全关闭旧会话后自动以纯软件衰减续播（重新插拔或手动重开硬件音量后解除锁定）。
- **新增故障瞬间原生摘要诊断日志（适配 Android 17 限制 `logcat` 场景）**：在 `NeriPolicy.recoverySummary` 格式化紧凑单行原生触发快照（含 `action`/`nativeAction`/`errorCode`/`lastError`、显式反馈状态与 `feedbackClockFailure`/`holdover`/`age`、`completedTransfers`/`inFlight`/`isoPacketErrors` 及队列/帧计数），在 `sample()` 触发恢复或传输故障瞬间写入 `[AE]` 内部事件环，即使在 Android 17 无法读取 `logcat` 时也能完整保留故障瞬间原生根因。

### 架构门禁与验证

- 根包零新增文件，提取无状态设备/端口/PCM 辅助类 `usb/UsbDeviceProbe` 并扩充 `usb/UsbBroadcastHelper` / `usb/model/UsbSignalPathPolicy`；`UsbAudioDeviceController.java`（2325→2296）与 `UsbExclusiveOutput.java`（1568→1564）基线进一步向下收紧；新增纯状态机 `UsbTrackRecoveryStateMachine`（2,400 序列）及扩展后的 `UsbVolumeSafetyStateMachine` 均纳入运行时 `>= 2,000` 序列随机不变式覆盖门禁。

### 安装与验证

下载 `AudioEnhancer-1.7.6.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接或切换 DAC 试用时请先断开耳机或调低功放音量。

1,688,770 项本地自动化检查通过（含 2,350 项源码/字节码/全模型模糊覆盖门禁、1,632,314 项随机状态机不变式、49,045 项 Sing 集成检查、411 项 Sing 1635 真矢量视觉模拟宿主检查、1,137 项 USB 生命周期检查、538 项 USB 挂载回执与硬件音量故障恢复检查、530 项 USB 输出检查、520 项选轨检查、494 项 NeriPlayer 策略与故障摘要报告检查、352 项路由权威检查、318 项菜单与徽标检查、299 项 USB 交接与自动重建闭环检查、117 项配置与诊断日志录制检查、55 项渲染接缝检查、54 项宿主兼容检查，以及 Apple Music 1635 实包合约与双架构 R8 发布包 `min-api 26` DEX 校验）。本次修复基于真实用户日志定位了 `FreshOpen` 故障链，但 `1.7.6` 自身在实体手机与物理 DAC 上的自动重建续播表现仍待真机实测验收。

## 1.7.5 · 2026-12-30

### USB 独占帧记账、旧版 Android 兼容与音量联动稳定性修复

- **统一 USB 四态帧生命周期记账（修复非致命丢帧后断供永久失声）**：新增纯 JVM 不可变记账模型 `usb/model/UsbFrameAccounting`，在不改动 NeriPlayer 上游原生驱动且保持真实播放时钟 `head()` / `positionUs()` 仅计已确认播放帧的前提下，将单句柄帧守恒方程统一为 `accepted - base == completed + dropped + queued`（其中 `dropped` 解析自 `nativeRuntimeReport` 的 `playerDroppedBytes`，对无效报告、缺失字段、负值、帧宽不匹配与非整帧对齐字节全部 fail-closed 返回 `-1`）。同步更新 `UsbTransportHealthStateMachine`、`UsbVolumeSafetyStateMachine`、`NeriPolicy.Report`、`NeriSession` 与 `UsbAudioDeviceController` 全部 6 处检查（`sample`、`pauseEmptyTransport`、`recoverStall`、`drain`、`canRestore`、`claimFreshOpen`）：消除非致命 ISO 丢包（即使仅 1 帧）或 `SameHandleRearm` 取消在途帧后在后台/前台断供超 3 秒时误触发「USB 队列与播放进度不一致，已停止」的问题，同时避免曲末 `drain()` 误卡 2.5 秒超时并允许排空后安全切回软件音量；未记账丢帧与异常报告仍 fail-closed 拦截。
- **修复 Android 8–13/14–16 ALSA 识别接口兼容问题**：将 `usb/UsbBroadcastHelper` 读取 `/proc/asound/cardX/usbbus` 的实现从 `Path.of()`（API 34）与 `Files.readString()`（API 36.1）改为全版本兼容的 `File` + 有界 `FileInputStream`（64 B 上限），并在 `tests/run.py` 增加 D8 与打包后 R8 DEX 的 `min-api 26` 文件接口静态门禁，防止高版本 JDK 标准库接口再次漏入发布包。
- **修复独立 USB 音量路由误触发降音与联动切换竞态**：
  - 在 `usb/model/UsbVolumeRoutePolicy` 补齐路由变更判定边界，关闭「系统音量联动」后不再因系统媒体路由广播误递增 `mediaVolumeEpoch` 或将独立音量重置为 `1%`（保留真实插拔 DAC 的音量安全保护）；
  - `UsbAudioDeviceController.syncLiveSystemVolumeLink()` 改由 USB 单线程控制队列 `lane` 串行切换（搭配 `UsbMediaVolume.markLiveLinkConfigured()` 防止在途 `openStream` 覆盖实时切换），移除调用线程直接递增 `mediaVolumeEpoch` 的竞态，避免在硬件音量写入或 ~1 秒周期复核期间切换开关误判过期并中断当前 USB 流。

### Sing 音质标识位接管与跨页过渡修复

- **徽标绑定失败时安全放行原生提示**：`host/SingBadgeHost` 在拦截宿主 `PlayerLyricsViewFragment.C2` 前校验 `bindSingSlot` 是否成功绑定目标徽标控件，未识别新布局时 fail-open 交还宿主原生提示，避免静默丢失提示。
- **离窗重开会话重播扫光与隐藏页不抢跑**：`ui/chrome/SingBadgeTransitionStateMachine` 接入会话序号 `sessionSeq`（所有视图离窗期间经历 `OFF → ON` 新会话后重新挂载必重播完整入场扫光），并按槽位令牌追踪 `yieldingSlots`，修复封面页与歌词页同时挂载时隐藏页提前结束可见页 250 ms 音质缩退导致短暂重叠的问题。

### 新增「关于」页面与诊断日志录制（`.txt`）

- **「关于」页面与持续日志录制**：在 AE 设置首页最下方新增「关于」入口（`ui/settings/AboutModulePage.kt` + `core/DiagnosticRecorderStateMachine` / `DiagnosticLogBuffer` / `DiagnosticLogRecorder` / `DiagnosticLogExporter` / `DiagnosticReportFormatter` / `DiagnosticMetadata`），展示插件/宿主版本、设备环境与开源仓库，提供 **「开始录制」 / 「停止录制」** 并排主按钮及兜底 **「直接导出当前日志（.txt）」**、**「分享最近导出的日志」**、**「复制诊断摘要」**。
- **覆盖全链路且安全有界**：通过包装 `PluginContext` 保留内存事件环（500 条）并在录制期间实时合流本进程免 Root `logcat --pid`（含原生 C++ `NeriUsbExclusive`、JNI 与宿主 AudioTrack/ExoPlayer 日志）以及起止快照（含实时 USB 链路与原始 `nativeRuntimeReport`）；单次录制严格限制 4 MB 上限（整行截断不破坏 UTF-8），Android 10+ 经 `MediaStore.Downloads` 免存储权限导出至 `Download/AudioEnhancer/AudioEnhancer-log-YYYYMMDD-HHmmss.txt`（Android 8–9 自动回退至外部文档目录），插件关闭时强制终止 `logcat` 子进程并清理临时文件。

### 架构门禁与验证

- 根包零新增文件；`QualityPlugin.java`（640→635）与 `SingPipelineHooks.kt`（1157→1156）基线进一步向下收紧；新增纯状态机 `DiagnosticRecorderStateMachine` 与更新后的 `UsbTransportHealthStateMachine` / `UsbVolumeSafetyStateMachine` 均纳入运行时 `>= 2,000` 序列随机不变式覆盖门禁，新增 DEX `min-api 26` 与 `plugin.json ↔ DiagnosticMetadata` 版本一致性检查。

### 安装与验证

下载 `AudioEnhancer-1.7.5.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接或切换 DAC 试用时请先断开耳机或调低功放音量。

1,630,040 项本地自动化检查通过（含 2,286 项源码/字节码/全模型模糊覆盖门禁、1,573,684 项随机状态机不变式、49,045 项 Sing 集成检查、411 项 Sing 1635 真矢量视觉模拟宿主检查、530 项 USB 输出检查、529 项 USB 连接/硬件音量/ALSA 检查、520 项选轨检查、493 项 NeriPlayer 报告与策略检查、352 项路由权威检查、318 项菜单与徽标检查、273 项 USB 交接与丢帧 5 组对照复现检查、117 项配置与诊断日志录制集成检查、54 项宿主兼容检查，以及 Apple Music 1635 实包合约与双架构 R8 发布包 `min-api 26` DEX 校验）。实体手机后台长时间 USB 播放、真机 `logcat --pid` / `MediaStore.Downloads` 导出与物理 DAC 实测仍待真机验收。

## 1.7.4 · 2026-12-30

### Sing 动效与音质标识位 iOS 17.7 规格重构

- **iOS 17.7 歌词滑块麦克风动效**：依据官方 iOS 17.7（`21H16`）`Microphone.caar` 参数与控制流重构歌词页人声滑块麦克风动效（新增 `host/SingMaskHost`、`ui/chrome/SingMicStateMachine`、`ui/chrome/SingMicMask`、`ui/chrome/SingMicChrome`，移除旧 `SingSliderGlints` / `SingSliderMotion`）。点击开启后即刻起播 1 秒 `On` 入场脉冲（麦身双阻尼弹簧 + 旧三星错相旋转淡出 + 新三星错相旋转弹入），满 1 秒转入持续 `On Loop`（3 秒 `cubic-bezier(0.42, 0, 0.58, 1)` `1.00× ↔ 1.15×` 呼吸缩放 + 2 秒错相 `0 / 355 / 830 ms` 三星漂移/缩放/旋转/淡出）；暂停或拖动进度不中断循环，跨歌词页视图保留同一会话时钟且在失焦/隐藏/关闭系统动画时立即停止回调，关闭 Sing 同步交还宿主原生淡出。运行时直接读取宿主自带 `ic_nowplaying_vocal.xml` 六条轮廓，在 `MaskingView` 硬件层以 `DST_OUT` 分层绘制（无静态死星重影、零每帧 Bitmap 分配）。
- **iOS 17.7 全周期音质标识位「唱歌」标识**：新增宿主 ACL `host/SingBadgeHost` 非独占拦截安卓宿主 `PlayerLyricsViewFragment.C2` 的 `ON` / `OFF` 独立提醒（去掉延迟 1 秒闪没断层与「唱歌功能已关」3.5 秒等待，保留 `DRAGGING` 与平板双栏护栏，未知宿主签名自动安全回退）；新增纯状态机 `ui/chrome/SingBadgeTransitionStateMachine`、零每帧分配绘制器 `ui/chrome/SingIosBadgeDrawable` 与共享音质动画器 `ui/chrome/SingQualityBadgeAnimator`。开启 Sing 时同级音质标识先 250 ms 缩至 `0.9×` 并按 `cubic-bezier(0.75, 0, 0.25, 1)` 淡出（无音质标识的普通曲目 0 ms 直进），随后「唱歌」同一字形蒙版以 3 秒 24 dp 羽化白光横扫 + 3 dp 柔光阴影（`0.6`）与 2 秒并行回落无缝转入常显（取宿主 `@color/audio_badge_color`，零逐帧回调），歌词页与封面播放页及播控自动隐藏共享同一会话不重播扫光；关闭时 250 ms 缩退并立即触发原音质 `0.9× → 1.0×` 弹簧回弹与 1 秒淡入。

### USB 独占系统音量联动与 DAC 音量记忆精简

- **新增「系统音量联动」开关与真机联动修复**：在「音频输出」设置中新增「系统音量联动」开关（默认开启；关闭后改为滑条独立刻度调节 USB 音量）。新增纯策略 `usb/model/UsbVolumeRoutePolicy` 与 `usb/UsbBroadcastHelper`，支持解析真机 `AudioDeviceInfo` 的 ALSA 地址（`card=X;device=Y;`）并结合 `/proc/asound/cardX/usbbus` 核对设备总线，修复 Android 13/14+ 媒体音量广播 `RECEIVER_EXPORTED` 接收，并按 `max / 15` 兼容 150 级细粒度媒体音量的单次按键步进上限。
- **精简 DAC 音量记忆设置项**：各 USB DAC 音量记忆改为默认常开，移除设置页冗余的「记住各 USB DAC 音量」开关与清空按钮，保留「重插恢复音量上限保护（60%）」。

### 架构门禁与验证

- 根包零新增文件；`PlayerBadgeBinder.kt`（1005→965）、`PlayerBadgeBinder$BoundBadge` 可变字段（22→21）、`SettingsModulePage.kt`（892→878）、`SingPipelineHooks.kt`（1195→1157）、`UsbExclusiveOutput.java`（1569→1568）向下收紧；新增纯状态机/策略均纳入运行时 `>= 2,000` 序列随机不变式覆盖门禁。

### 安装与验证

下载 `AudioEnhancer-1.7.4.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接或切换 DAC 试用时请先断开耳机或调低功放音量。

1,558,699 项本地自动化检查通过（含 2,162 项源码/字节码/全模型模糊覆盖门禁、1,502,618 项随机状态机不变式、49,042 项 Sing 集成检查、405 项 Sing 1635 真矢量视觉模拟宿主检查、520 项选轨检查、514 项 USB 输出检查、510 项 USB 连接与 ALSA 音量联动检查、352 项路由权威检查、318 项菜单与徽标检查、54 项宿主兼容检查，以及 Apple Music 1635 实包合约与双架构 R8 发布包校验）。实体手机上的 GPU 混色观感、歌词/封面跨页过渡与物理 USB DAC 按键联动仍待真机验收。

## 1.7.3 · 2026-12-30

### 跨模块策略协调与有序发布

- **统一策略规划与锁外有序派发**：收拢 `PluginPolicyReducer.plan` 切歌单步决策路径（过渡阻塞 → Sing 切立体声 → 过期预加载 → USB 策略冲突），结合发布版本号校验观察新鲜度；新增 `core/OrderedPublisher` 在释放会话锁后按 FIFO 顺序派发快照，取消订阅立即跳过未开始回调，确保菜单与协调器只消费当前绑定快照。
- **策略协调合并调度与失效重算**：新增纯 JVM 状态机 `selection/model/PolicyReconciliationStateMachine`，按播放器合并重复策略通知（64 次连续重复 USB 回调仅入队 1 次），并在决策因快照失效被拒绝或期间收到并发变更时保证补跑最新一轮策略计算，修复 USB 空间音频策略变化/系统回退/杜比绕行未收敛的问题，同时保留播放器暂时不可切换恢复 `READY` 后的自动纠正能力。

### Sing 过渡准入与自动纠正修复

- **宿主事实优先与过渡时序保护**：
  - `SingExoHostSupport` 查询淡出控制器时优先使用当前控制器播放器，修复旧播放器存活弱引用干扰当前播放器交叉淡出判定的问题；
  - `SingFadeGateStateMachine` 与 `SingFadeObserver` 引入按控制器的观测代次校验，保持宿主反射在锁外执行的同时防止 `reset()` 后旧淡出观测重新上锁；`recheck()` 按宿主实时淡出阶段定向核验，修复 `FADE_OUT → IDLE → seek` 取消路径持续锁麦的问题，并维持多控制器重叠过渡隔离。
- **Sing 自动纠正与过渡边界一致性**：
  - `StreamSelection.correctSing` 决策前刷新宿主可切换状态，修复宿主恢复可切换后仍因过期缓存拒绝切成立体声的问题；
  - 过期策略版本拒绝不再消耗 `SingSessionStateMachine` 的唯一纠正机会（仅在实际进入音轨替换前允许重试与退还），并拦截 Sing 已进入 `TRANSITION` 后旧获批切轨继续提交；抽取 `sing/ActivationProbe` 统一开麦无声诊断。

### 架构门禁与验证

- 6 个遗留大类行数基线进一步向下收紧（`MenuIntegration`、`PlaybackSession`、`QualityPlugin`、`SingController`、`SingPipelineHooks`、`StreamSelection`），新增纯状态机 `PolicyReconciliationStateMachine` 纳入运行时模糊覆盖账本；补齐 8 项边界回归与随机序列不变式测试。

### 安装与验证

下载 `AudioEnhancer-1.7.3.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接或切换 DAC 试用时请先断开耳机或调低功放音量。

1,383,708 项本地自动化检查通过（含 2,065 项源码/字节码/全模型模糊覆盖门禁、1,328,212 项随机状态机不变式、48,957 项 Sing 集成检查、520 项选轨与跨模块失效重算检查、508 项 USB 输出与链路检查、485 项 USB 连接回执检查、352 项路由权威检查、318 项菜单与徽标检查、33 项 Sing 视觉模拟宿主检查、54 项宿主兼容检查，以及 Apple Music 1635 实包合约与双架构 R8 发布包校验）。实体手机、Apple Music 1635 实机运行及物理 USB DAC 播放仍待真机验收。

## 1.7.2 · 2026-12-29

### USB 独占安全与「当前输出链路」信息面板

- **可折叠「当前输出链路」诊断面板**：新增纯 JVM 电平触发策略 `UsbSignalPathPolicy` 与可折叠 Compose 卡片 `UsbSignalPathCard`（默认折叠，复用既有 ~350 ms 健康采样与观察者合并机制，取代设置页中重复的状态长文案）。按「USB 设备 / 输入 PCM / DAC 协商 / 数字处理 / 音量路径 / 传输状态」分层展示，明确区分同格式整数直通、无损容器扩宽、Float 转整数、数字衰减与空间渲染，区分 UAC 2 `GET_CUR` 实测回读与 UAC 1 固定描述符档位，区分格式协商拒绝与运行期停止，非活动或交接状态下清除旧音轨与旧 DAC 信息，并脱敏序列号与 USB 总线路径。
- **音量安全与身份修复**：
  - 修正 DAC 身份细化（如序列号延迟可读）后读回旧音量记录的问题，动态同步持久化身份与按设备存储索引；
  - 新增 `UsbVolumeEchoStateMachine`，屏蔽延迟系统广播导致的自动恢复突破 60% 上限并污染记忆；
  - 完善存储故障期间降音的挂起意图记录（`UsbDacVolumeSyncStateMachine`）及 `UsbDacVolumeStore` 三态严格读取（仅 `NoSuchFileException` 视为无文件，空文件/未知版本/目录异常绝不覆盖既有记录）；
  - 拒绝缺少有效厂商名/产品名或占位描述符的无序列号 DAC 碰撞复用音量记录。
- **路由与延迟播放竞态修复**：为延迟播放恢复增加单调控制代次（`controlSeq`）与会话锁复核，防止已完成暂停后旧写入线程重新打开 DAC；`UsbRoutePhaseStateMachine` 改用正向可信基线证明（`trustedBaseline`），避免冷启动建立基线后无关应用的 `USAGE_MEDIA` 阻塞独占切换。

### Sing 人声分离与交互界面

- **歌词滑块星芒装饰与静态低亮徽标**：合入 Sing UI 更新——音质标识槽低亮态简化为静态居中文字（移除槽位轮询动画），改在歌词页激活滑块图标 `ViewOverlay` 上叠加局部三点星芒装饰（`SingSliderMotion` / `SingSliderGlints`），仅在分离输出推进 320 ms 内绘制，支持关闭系统动画、失焦、隐藏、`View.GONE` 及离窗时立即清理。
- **过渡归属与多控制器隔离**：新增纯状态机 `SingFadeGateStateMachine` 与宿主归属追踪器 `SingFadeOwnerTracker`，只拦截当前活跃 Sing 播放器的全新过渡计划（不误拦无关播放器），并按弱引用集合追踪多控制器重叠过渡，避免一条过渡结束提前解锁麦克风。
- **MDX 多轮推理进度看门狗与退场连续性**：`SingProcessorFallbackStateMachine.Deadline` 按推理代次记录每轮进度（兼顾 2×/4× 多轮推理与单轮 4 秒快速止损及总上限）；关麦淡出期间延迟杜比恢复重载至退场排空结束；修复 `stopForUser()` 在已进入 `bypass` 时提前停用引擎导致丢弃剩余未播缓冲的问题，并收紧歌词滑块轻触手势判定。

### 音质选轨与架构门禁

- **选轨竞态、双轨交接与迟到元数据修复**：
  - 新增 `SelectionPeriodCache` 与 `HostReloadWatchdogStateMachine`，修复单曲循环预加载抢占手动切轨确认，以及旧切轨请求取消新请求 15 秒超时保护的问题；
  - 补齐 `PluginPolicyReducer` 电平触发 USB 空间音频预加载重选，以及“开麦前预加载杜比下一首 → 开麦后切入自动切回立体声”的对称过期判定与离线曲目/失败回退 stale 清理；
  - 修复 `commitTargetedFormat` 在 `subscriptionStoreId` 尚未就绪或非数字时因 `parseLong` 异常跳过 `onSelectionCompleted` 的问题。
- **架构门禁与基线收紧**：`InvariantFuzzRunner` 接入运行时覆盖账本，门禁核验每个纯状态机/策略/仲裁器均实际执行 `>= 2,000` 序列随机模糊测试；`pre-commit` 与 `arch_checks.py` 支持编译字节码校验；11 个遗留文件行数及 2 个类可变字段严格向下收紧，`AudioRouteAuthority` 反射清零。

### 安装与验证

下载 `AudioEnhancer-1.7.2.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接或切换 DAC 试用时请先断开耳机或调低功放音量。

1,275,535 项本地自动化检查通过（含 2,010 项源码/字节码/全模型模糊覆盖门禁、1,220,159 项随机状态机不变式、48,931 项 Sing 集成与单调 PCM 退场连续性校验、33 项 Sing UI 模拟宿主视图检查、508 项 USB 输出与信号链路 5 步验收、481 项选轨与双轨/迟到元数据回归、485 项 USB 连接回执检查、352 项路由权威检查，以及 Apple Music 1635 实包合约与双架构 R8 发布包校验）。实体手机与物理 USB DAC 的播放、链路面板实时刷新、歌词滑块视觉表现及音量行为仍待真机验收。

## 1.7.1 · 2026-12-29

### USB 独占直出与按设备音量记忆

- **无损硬件指纹与旧记录隔离**：无序列号 DAC 改用无损 UTF-8 百分号编码（`id2:`），完整保留厂商名、产品名、特殊符号、末尾下划线及超过 64 字符的型号名，避免不同型号（如 `DAC+` 与 `DAC`）碰撞继承音量；自动拒绝 1.7.0 遗留的歧义 `id:` 记录（保留无损 `sn:` 记录）。
- **手动调音优先级与同连接防跳音**：待确认路由阶段（`pendingFirstProof`）下，所有有效显式手动调节（含非零档位）均优先于延迟自动恢复；同一物理连接期间解耦实时音量与持久化身份，产品名瞬时缺失或序列号恢复可读时均不会向上跳音，且序列号恢复后可正常保存并恢复新的手动音量。
- **逐设备容错与三态事务存储**：新增纯状态机 `UsbDacVolumeSyncStateMachine` 并区分存储文件「不存在 / 读取成功 / 读取失败」三种状态。单台 DAC 写入失败不再清空其他 DAC 记录；写删同时失败时保留逐设备墓碑并在后续任意可写保存时自动清理旧高音量；启动时文件暂时不可读不会盲目覆盖既有记录。
- **冷启动延迟播放保留**：新增纯状态机 `UsbRouteTicketStateMachine`，在 USB 独占就绪后遇到启动前遗留旧音轨拦截新轨 `play()` 时保留播放意图（仍尊重期间的暂停、停止和释放），旧轨释放或自动复查回收后的首次写入即可正常打开 DAC 流。

### Sing 人声分离与音质选轨

- **消除 Sing 标识内存泄漏**：`SingPipelineHooks.TrackedBadgeViews` 全部改用 `WeakReference<View>`，避免 `WeakHashMap` 值强引用键与兄弟视图导致旧播放页/歌词页无法回收。
- **Sing 切轨超时保护与一致性**：宿主未确认 Sing 立体声切换超时后自动停止人声分离并保留正常播放，不再无限重试；同时按与显式拒绝一致的语义回滚超时前的手动音质选择（并校验当前菜单开关状态）。
- **关闭菜单与预加载一致性**：在 `SelectionOverrideStateMachine` 中以电平触发方式同步清理活动选轨、Sing 暂存选轨及进行中重载快照里已失效的手动/绕过策略，防止关闭音质菜单后关闭 Sing 复活旧手动选轨；预加载周期记录 `singStereoOnly`，关闭 Sing 后切到预加载下一首时自动重选轨恢复杜比全景声。
- **统一原生杜比 Sing 限制**：开启 Sing 期间，音质菜单将原生 Dolby Atmos 候选项置灰并标注「人声分离中」，后端同时拒绝原生 Atmos 手动请求，避免无效重载与状态错位。

### 安装与验证

下载 `AudioEnhancer-1.7.1.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接或切换 DAC 试用时请先断开耳机或调低功放音量。

862,304 项本地自动化检查通过（含 1,863 项源码/字节码架构门禁、855,322 项随机状态机与存储故障注入不变式、457 项 USB 设备连接与双 DAC 记忆检查、323 项 USB 路由冷启动检查、875 项 Sing 集成与 GC 回收检查、436 项选轨模拟宿主端到端检查，以及 Apple Music 1635 实包合约与双架构 R8 包校验）。实体手机与物理 USB DAC 的冷启动、插拔与音量表现仍待真机验收。

## 1.7.0 · 2026-12-29

### USB 独占与按设备音量记忆

- 新增「记住各 USB DAC 音量」（默认开启）：按硬件指纹（优先 `VID:PID + 序列号`，序列号缺失或为占位值时使用 `VID:PID + 厂商名 + 产品名`；无有效序列号的同型号设备共用同一条记录）保存每台已授权 DAC 的独占音量。从未记录的新设备首次接入仍从最低非零有效档（如 `1/15`）起步。
- 新增「自动恢复上限（60%）」（默认开启）：重连已记忆设备时，自动恢复音量不超过当前量程的 60%（向下取整，至少第 1 档），同时保留存储中更高的原始记忆值；关闭该上限后再次重连可恢复原档位。支持在「音频输出」页一键清空全部已保存的 DAC 音量记录。
- 跨量程（如系统媒体量程变化）恢复时按比例向下取整映射；明确静音（0 档）按静音恢复；路由尚未确认、曲尾排空降音或未获系统确认的按键事件不会污染已保存记录。确认同一可写 USB 媒体路由时尝试同步系统媒体音量显示。

### 架构模块化与状态机守护

- 将核心逻辑按职责拆分为 `core`、`host`、`coordinator`、`usb`、`selection`、`sing`、`ui` 子包：统一宿主反射防腐蚀层（ACL）、播放页徽标与歌词自动隐藏仲裁器，以及 USB 路由/握手/音量、选轨接管和 Sing 会话纯状态机。保持 NeriPlayer 原生 USB 驱动、SFA 人声分离算法及 SpatialEnhancer 联动协议不变。
- 引入源码与 JVM 字节码架构边界门禁（`tests/arch_checks.py`）及随机事件序列不变式测试（`tests/InvariantFuzzRunner.java`）。

### 安装与验证

下载 `AudioEnhancer-1.7.0.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接或换用 DAC 试用时请先断开耳机或调低功放音量。

772,351 项本地自动化检查通过（含源码/字节码架构门禁、随机序列状态机不变式及双 DAC 拔插音量记忆模拟）。手机端实际体验与物理 USB DAC 拔插、音量表现仍待真机验证。

## 1.6.10 · 2026-12-28

### USB 独占直出

- 修正系统列出其他播放器时可能一直等待旧音轨的问题。等待提示会区分音轨创建、写入、系统播放状态和 USB 设备交接。
- 已释放的音轨收到迟到的播放请求时，不再重新占用输出。独占启动后发现旧音轨时显示等待原因，在释放回调遗漏时自动复查。也可通过「USB DAC 授权与设备重检」立即复查。
- 从未获准播放的预加载音轨不再拖住 USB 切换。旧缓冲仍受保护。交接期间新建的兼容 PCM 音轨可以在本次独占切换完成后重新校验并接入 DAC，保留等待期间的暂停、音量和静音设置。

### Sing 人声分离

- 开关麦时，让播控保持显示到音质标识位置的原生辉光动画结束。开麦后在该处保留低亮度的「唱歌」和带动态声波的麦克风。关闭系统动画或暂停播放时，声波静止。
- 关闭人声分离时，如果在「唱歌」辉光结束前切走并返回，音质标识会继续隐藏至辉光结束。

### 安装与验证

下载 `AudioEnhancer-1.6.10.zip`，在 AM++ 中覆盖导入并重启 Apple Music。首次连接 DAC 试用时请先调低音量。

4,915 项本地自动化检查通过，已核对 Apple Music 1631、1635 的相关接口和 AM++ 1.7.4 的插件兼容性。USB 交接与辉光状态已通过模拟测试，手机上的实际动画和实体 DAC 播放仍待验证。

## 1.6.8 · 2026-12-27

根据 [#3](https://github.com/XExcent/Audio-Enhancer-AM-Plus-Plus/issues/3) 中 RNSol 和 Muse 提供的 Tcrrry 测试反馈改进人声分离。

- 人声和伴奏成对更新，平滑音量按音频帧推进。歌词麦克风成功切换后提供轻触和缩放反馈。
- 新增「开关麦渐变」，默认关闭。开麦时，首批分离结果就绪后用 0.6 秒过渡至所选音量。关麦时使用已分离的缓冲音频淡出，最长 0.6 秒。
- 可选「切歌时优先人声分离」，默认关闭。仅在宿主尚未安排过渡时跳过混音，已开始的过渡继续由播放器处理。
- 修正后台推理失败与下一批音频同时到达时可能发生的帧错序。回退时先输出尚未播放的原声。
- 调整首块附近的提前解码。运行详情新增输入、推理和首次输出耗时、推理速度、缓冲和 AudioTrack 欠载统计。
- 增加按需下载的 UVR-MDX-NET-Voc_FT 和 Kim_Vocal_2。MDX 可选 1×、2×、4× 推理，人声输出型 MDX 可尝试人声净化。默认单次推理，净化关闭。
- 覆盖导入后重启 Apple Music。尚需验证 Android 设备上的切歌、手势、不同后端性能与实际听感。

## 1.6.7 · 2026-12-27

本次更新主要重构音频输出控制层，保留 NeriPlayer 的 USB 传输、异步反馈和 PCM 后端，以及现有的设置与播放模式。

### USB 独占与音量

- 统一独占直出、实验性系统逐比特输出和原生输出的音轨所有权与切换顺序。等待实际音轨释放、在途写入完成和 native 关闭回执，避免旧音轨、迟到权限回调或拔插事件影响新连接；不再用 DAC 名称或 PCM 内容相等推断资源归属。
- 新确认的独占连接从最低非零有效档位开始（常见 15 级系统量程为 1/15）。确认前保持静音，明确静音不会自动解除；同一连接正常切歌、拖动进度或暂停恢复不重复重置。
- 恢复稳定路由下有界的系统音量键双向联动。在准确确认系统媒体路由与目标 DAC 一致时，尝试同步系统音量；否则使用相对步进或独占滑条，系统显示和 DAC 音量可能不同。拒绝未经确认的跨档突升、重复和过期事件，降音量与静音优先。设置页增加音量提醒，不增加开关。
- 硬件音量仅在可确认当前输出通路覆盖所有声道时使用；否则使用软件衰减。修正实验性逐比特模式中 PCM 原生字节序与完整帧校验，并区分实际处理过的 PCM 与未写入音频前的临时保护状态。

### 音质选择、Sing 与插件稳定性

- 统一当前播放器会话、用户选轨意图和宿主纠偏的归属，避免旧回调覆盖新选轨、过期纠正重复触发或模块清理失败后重复接管。
- 改进音质菜单退场、宿主兼容、模块清理及缓存边界。保留原生杜比、SpatialEnhancer、普通立体声、下载音质以及当前 AutoMix 与 Sing 切换策略。
- 加强 Sing 模型目录、运行库、输入输出几何尺寸的校验与事务加载。可安全恢复的推理失败按顺序排空尚未播放的原声；PCM 打包、尺寸或游标异常等无法安全恢复的错误终止故障处理代次，等待宿主正常错误处理和 flush 后重试，不声称无损回退。保留既有模型选择。旧运行库若不兼容，请在人声分离设置内重新安装。
- 固定构建依赖的 SHA-256 校验，补充第三方许可证；保留现有第三方来源和 NeriPlayer 许可证。

### 兼容性与使用提醒

需要 AM++ 1.7.4 或支持插件 SDK v2 的更新版本；Android 8.0+，arm64-v8a / armeabi-v7a。覆盖导入后重启 Apple Music，避免混用新旧 native/JNI 组件。

独立模拟和实际工具链验证覆盖音轨交接、音量、权限、拔插、PCM、选轨、Sing 及迟到回执等边界；完整自动化 4,652 项检查通过。双 ABI 16 KiB ELF、实际 AM++ 1.7.4 APK 静态 ABI、插件包与许可证校验通过。未在真实手机、物理 DAC、各种 ROM、实际 Apple Music 1631/1635 宿主或长时间播放中验证；静态宿主合同与 ABI 检查不是设备验收。

**首次接入 DAC 请断开耳机或静音功放，低音量逐步测试。** 最低非零档并非所有 DAC 的最低实际可听声压。Android 公共接口不能保证系统音量写入与路由切换原子，原始音量广播也不包含可信的发起设备身份；后台、锁屏、长按按键或系统满档可能限制联动。路由或旧资源状态不明确时，插件宁可暂停/等待重播，不会因等待超时直接放行旧音频。普通系统输出不能保证绝对无外放；AM++ 强制撤销插件 Hook scope 后，也不能保证拦截宿主后续系统写入。如关闭独占并等待旧资源退出，新普通音轨可能使用当前系统输出（包括扬声器）。本次发布并非物理音量安全、真实逐比特或全部设备兼容性的保证。

## 1.6.6 · 2026-12-27

**USB 独占已知风险**　独立模拟发现，关闭独占后，停止音轨与写入并发、停止失败，或 Android 8 至 12L 上误判缓冲区来源时，剩余音频可能转到扬声器。反复拔插或分段续写还可能导致端口误认、重连超时或无法恢复播放。尚未在真机确认。需要避免外放时，建议暂时不要开启 USB 独占。

- 原生杜比回退和普通立体声格式协商失败时，先核对目标 DAC 和音轨的实际输出路由。Android 16 及以上若同时输出到扬声器或其他设备，暂停写入。
- 改进首次绑定前拔插和连续更换 DAC 时的端口识别。拔出通知晚到时，允许名称可核实的新设备接管，并限制旧端口通过别名匹配。
- 关闭独占时跟踪分段重试和并发写入的进度，减少提前解除路由保护的情况。
- 播放中无效的 `flush()` 不再清除待写音频和已入队帧的记录。使用 `ByteBuffer.duplicate()` 连续补写后，可在确认播放完成或由宿主重建音轨后恢复。
- USB 权限查询抛出异常时立即复查一次。复查通过会保留播放队列，明确拒绝或持续异常仍停止输出。
- 修复快速切歌后上一首曲尾可能无法静音的问题。系统音量联动时，曲尾跟随同一路由上的音量下调，不跟随上调。确认授权失效后停止旧会话。
- 修复暂停后关闭独占、拔出通知晚到时再次点播放仍无声的问题。符合恢复条件时由 Apple Music 同步重置音轨和播放时钟，避免单独清空 AudioTrack 导致播放头归零。
- 切歌时优先按 MediaCodec 当前输出缓冲区对应的格式判断是否为杜比，避免下一首的输入格式干扰上一首的输出。
- 修复 Sing 首块结果分批取出时可能滞留的问题。若后续推理失败，播放器可直接按顺序取回尚未播放的原声，无需等到曲尾。保留 Sing for Android 的提前解码、等待首块和既有曲尾回退逻辑。

## 1.6.5 · 2026-12-27

- 修复人声分离在曲尾开启、快进或提前解码结束后可能一直等待首块结果的问题。播放器拉取输出时也会检查进度，正常开麦继续采用 Sing for Android 的提前解码和首块等待逻辑。
- 收到歌曲结束信号时，若剩余音频不足首个推理窗口，先尝试补零分离。等待 1 秒仍无结果时，按顺序输出尚未播放的原声，不因这一小段曲尾关闭麦克风。首块已备齐时保留 4 秒超时保护。

- USB 独占禁止空间音频时保留宿主的立体声音质偏好。「本次使用默认音质」不再自动选用最高档。用户只勾选空间音频时仍可回退到立体声。
- 保留清单中支持的原生杜比候选。从禁止空间音频切到系统回退后，可直接在当前歌曲菜单选择原生杜比。
- 分别判断正在播放和预加载音轨的输出路径。预加载的立体声会话可等待系统杜比结束后再接管 DAC。
- 原生杜比交回 Android 时检查旧流、排空队列和 USB 句柄释放状态。等待超时不会直接放行写入。系统需要重新识别 USB 音频设备，切换期间可能短暂停顿。
- 配合 SpatialEnhancer 1.5.2 修复原生杜比回退时音轨被重定向到 HE-AAC 的问题。

## 1.6.4 · 2026-12-26

- 适配 SpatialEnhancer 1.5.1 的「允许 USB 独占输出空间音频」。SE 就绪且开启此选项后，支持原生杜比的设备也会使用 SE 软件渲染和立体声时钟轨。
- 在「音频输出」中新增「空间音频回退策略」。默认保持立体声 USB 独占。可选择在原生杜比设备上将空间音频交给 Android 系统输出，切回立体声后恢复独占。
- 根据 USB 路由和两端开关刷新音质菜单、徽标与音轨提示。原生杜比交回系统时及时释放停泊或已暂停的 DAC。离线下载仍只依据真实硬件杜比能力。

- 关闭 USB 独占后，仅当前持有 DAC 的音轨可以继续播放或暂停后恢复。其他已预加载的音轨不能重新接管 DAC，未消费的音频不会转交给系统输出。
- 关闭独占后，正常播完仍等待 DAC 确认曲尾，保留原有超时、拔出和主动清空处理。
- 在当前音轨退出独占前保留音量控制和 SpatialEnhancer 的 USB 路由状态。曲尾排空期间允许进一步衰减和静音，不允许放大。
- 修复宿主切轨失败的迟到回调可能重新触发已失败或超时的 SpatialEnhancer 请求。
- 连续切换音质时分别记录稳定的宿主音轨和最新空间音频选择。退出空间音频失败时，若仍可接管，恢复最近一次手动选择。
- Sing 运行详情按已加载的模型显示版本、处理方式和输入规格。待应用的设置标明「关麦后应用」或「等待缓冲结束」。

## 1.6.3 · 2026-12-26

- 修复播放时关闭音频输出可能引发的格式错误。Android 14 及以上的系统逐比特输出会保留旧音轨所需的 PCM 转换，最后一条转换音轨释放后移除写入监听。关闭模块时注销音频设备回调。
- 关闭 USB 独占时，已接管的音轨保持 DAC 输出至停止或释放，避免中途切入尚未启动的系统音轨。暂停后重新开启独占可继续使用原队列。
- Sing 遇到预加载杜比音轨且宿主拒绝切轨时会停止分离，避免重复请求。关麦后恢复杜比失败也会解除立体声限制。
- 切换 Sing 模型或推理参数时，等待分离停止和缓冲处理完成。关闭模块时由工作线程在推理返回后释放资源。滑块调节即时生效，合并保存音量。检查模型更新时保留较新的本地目录。
- 连续切换音质失败时恢复到上次已生效的选择。退出手动空间音频失败时，若同曲仍可接管，会重新通知 SpatialEnhancer。手动接管等待 15 秒仍无有效结果时恢复原音轨。

## 1.6.2 · 2026-12-26

- 改善 USB 独占在后台和息屏时的播放稳定性。默认前台缓冲目标为 250 毫秒，后台为 750 毫秒，后台发生欠载时可提高至 1,500 毫秒。切换应用时保留已排队的音频。
- 播放器持续没有送入音频时，显示“等待播放器提供音频”，新数据到达后自动恢复。USB 传输停滞时，在确认队列完整、权限和音量安全后尝试恢复一次。
- 减少多条音轨争用 DAC 时的设备枚举和权限查询，降低缓冲区已满时的重试频率，减少音量渐变期间的界面刷新。

## 1.6.1 · 2026-12-25

- 启用人声分离模块时提前接入双声道音频处理器，关麦时原样传递 PCM，减少播放中开麦时因等待处理链空闲而持续播放原声的问题。
- 恢复 Sing for Android 的分批提前解码和手动关麦进度校正。仅正在播放且已向模型送入音频的播放器可提前解码，切歌、暂停或重置后旧的解码任务停止。
- 细化开麦后未收到音频的提示，区分未完成的写入、待处理的输入和正在排空的处理链。

## 1.6.0 · 2026-12-25

- 与 SpatialEnhancer 1.5.0+ 使用 v2 协议联动，保留旧版徽标支持。按 Wi-Fi 和蜂窝音质排序决定是否优先使用软件空间音频，下载仍只使用设备原生杜比能力。
- 点按及长按菜单可根据探测结果选择空间音频，支持联网时从本地已下载曲目切入、切回原音轨和恢复本次默认音质。接管失败时恢复先前的选择并显示原因。
- 开启 Sing 时让 SE 暂停接管，关闭后恢复原策略。音轨提示由 AE 统一播报。
- 同步 USB 独占就绪和拔插状态，区分空间渲染 PCM 与原始音轨逐比特输出。
- 修复 Apple Music 与 SE 双向切换时已暂停的音轨占用 DAC 导致写入超时的问题。保留普通暂停时的队列，交接后继续从已确认的播放位置计时。
- USB 播放前按音轨缓冲区容量接收最多 120 毫秒的预写数据，分段发送，遇到短写后继续传输剩余部分。

## 1.5.9 · 2026-12-25

- 新增与 SpatialEnhancer 1.4.1 及以上版本的音质标识联动。开启联动后，SE 接管播放时会显示原生 Dolby Atmos 徽标，退出后恢复当前音轨标识。即使 AE 的音质菜单和扩展标识都关闭，联动仍可生效。
- 启用音质菜单后，点按或长按徽标可查看采样率和 SE 渲染引擎，无障碍朗读同步更新。唱歌模式胶囊仍优先显示。
- 修复播放中途开启 Sing 时，部分音频缓冲区持续有数据待写，导致分离器收不到音频、仍播放原声的问题。
- 细化 Sing 未收到音频时的提示，区分 SE 接管、压缩直通、多声道输出和等待音频等情况。

## 1.5.8 · 2026-12-24

- 修复向下拖动歌词页 Sing 音量滑块时，播放页可能跟着下滑的问题。松手或手势取消后，播放页恢复正常下滑。
- 改进不同 Apple Music 版本的滑块监听器识别。手势保护无需开启「操作时保持播放控件显示」。

## 1.5.7 · 2026-12-18

- 改进 USB 独占切歌后的音画同步。播放进度按已完成的 USB 传输帧计算，避免重复扣除队列延迟。连续播放同一设备、同一格式的音轨时，清空旧缓冲后短暂保留连接，减少重新协商的等待。
- 修复部分立体声浮点 PCM 音轨跳过人声分离的问题，避免预加载音轨抢占分离引擎。
- 开启麦克风 5 秒后，若尚未收到音频、正在等待模型输出，或人声和伴奏均为 100%，插件会提示原因。推理失败或超时时自动关闭麦克风并恢复原声。

## 1.5.6

- USB 独占底层切换为 NeriPlayer，保留系统音量联动、DAC 硬件音量控制及软件音量回退。
- 调整 USB 音量更新逻辑，避免普通硬件音量变化反复重启传输。区分 DAC 明确不支持目标格式与暂时无法确认的情况。
- 移除旧版「纯解码直出」实验；普通 USB 独占与 Android 系统逐比特输出保留。
- 「音频输出 → 关于此功能」增加 NeriPlayer 源码入口。USB DAC 兼容性和音量行为仍需真机验证；首次测试请从低音量开始。

## 1.5.5 · 2026-12-15

- 歌词页点按或长按打开音质菜单时，保留已经显示的播放控件，关闭整个菜单后恢复原生隐藏计时。
- 修复原生音频设置可能漏接管的问题；避免「音量平衡」等未识别行导致整个分类回退。
- 修复 Apple Music 1631 / 1635 平板双栏歌词页的 Sing 徽标动画问题。
- 多出口 DAC 无法确认共同的音量控制单元时，保留软件衰减；硬件音量生效期间定期只读复核。修复 USB 独占自然曲终可能静音截尾的问题。
- 只启用 Atmos 而原生能力不可用时，播放及下载音质策略交回原生；独立菜单／Sing 行为不变。
- 新增默认关闭的 USB 纯解码直出实验，仅 Apple Music 1631、Android 12+、符合条件的 24 位双声道 ALAC 与支持硬件音量的 DAC。1635 仅验证 Sing 平板补丁相关接口。
- 通过本地回归和实包静态检查；未验证真实手机或 DAC。首次测试 USB 时同时调低手机与 DAC 的音量，先不戴耳机。

## 1.5.4 · 2026-12-15

- 音质菜单支持在同一档位中选择不同采样率。点按档位右侧的箭头即可展开，也可以长按音质标识，滑到箭头上停留后继续滑选。
- 在「音频输出」中新增「USB 独占音量」滑块，显示与系统媒体音量的联动状态。未联动时，拖动滑块只调节当前 USB 设备。
- 修复 USB DAC 反馈请求提交暂时失败后可能停止接收反馈的问题。插件会逐步延长重试间隔，并在设备断开后停止重试。

## 1.5.3 · 2026-12-14

- 针对开启 USB 独占后立即出现噪音的问题，保留 AudioTrack 传入的原始 PCM 字节顺序，按 DAC 有效位数处理填充位，并过滤异常浮点采样。
- 预加载的音轨单独缓存首段音频，等当前音轨释放设备后再接管。独占期间不同时混合两个音轨，AutoMix 过渡可能出现间隔。
- 播放结束时等待剩余音频输出，超时后停止，刷新时同步清空旧数据。只统计传输成功的音频帧。拔出设备或切换音轨时先结束原生读写，再释放 USB 连接。
- 核对 DAC 采样率和传输能力。若设备无法确认目标采样率或系统无法报告 USB 速度，则回退系统输出。硬件音量无法确认时使用软件音量。
- Android 8、9 跳过仅适用于 Android 10 及以上的音频卸载接口。
- 仍需使用真实 DAC 验证首次播放、切换采样率、音量、暂停恢复以及拔插行为。

## 1.5.2 · 2026-12-14

- 针对开启人声分离后停播的问题，改用每个音频输出独立的代理。等待宿主完成配置且没有待写数据后再接入，保留已有处理器及其缓冲区。
- 取消额外的解码循环、播放中强制刷新和关闭分离时的自动回跳。关闭时按顺序输出尚未播放的原声。
- 推理报错或备齐输入后持续 4 秒没有输出时，回退到原声并提示。关闭再开启可重试。
- 尚待 Android 真机验证。1.5.1 的本地检查未能覆盖用户反馈的停播问题。

## 1.5.1 · 2026-12-14

**修复人声分离开启后的前后重叠/乱唱错拍及与 AM++ `AutoMixPlayback` 的 `SVAudioRendererV2.createAudioProcessors()` Hook 冲突。**

### 修复与改进

- **消除与 AM++ AutoMix 的 Hook 冲突及处理器链顺序错乱**：
  - 将 `SVAudioRendererV2.createAudioProcessors()` 从 `MODIFY`（`hook`）改为非侵入式 `OBSERVE`（`observe`），彻底消除与 `AM++ AutoMixPlayback$hook$1` 的冲突告警。
  - 在 `toIntPcmAvailableAudioProcessors`、`toFloatPcmAvailableAudioProcessors`、`Configuration.availableAudioProcessors` 与 `activeAudioProcessors` 中强制将人声分离处理器（原生 `VocalsAudioProcessor` 与 `SingProxyAudioProcessor`）插入/重排在 `AM++ AutoMix EQ` 之前，避免异步加载后落在末尾破坏 `AutoMixPcmEqualizer` 零拷贝直通缓冲契约。
- **修复多 Deck 串扰、音频帧时长漂移与卡顿重叠**：
  - 为每个 `DefaultAudioSink` / `SVAudioRendererV2` 分配独立 `VocalsAudioProcessor` / `SingProxyAudioProcessor` 实例及原生轨道标记，并在 `SingAudioProcessor` 与 `SingPipelineHooks` 中加入严格的活动流 Owner 隔离与 `450 ms` 空闲交接窗口，阻止后台预加载 Deck B 的 `onPositionReset`、`onFlush`、`render` burst 或 48k/16bit 格式配置在播放中清空或改写正在演唱的主 Deck A 缓冲与采样率。
  - 补全 `DefaultAudioSink.configure(int, int, int, int, int[], int, int)` 重载匹配，优先读取 `pendingConfiguration`，并在动态挂载已配置 Sink 时同步 `VocalsAudioProcessor` 格式（仅在格式未对齐时轻量刷新且屏蔽合成 flush 误伤）。
  - 将 `SingSeparationEngine.reset()` 与 `activate()` 的模型/DSP 复位延后到后台推理工作线程执行，不再在音频播放线程竞争推理锁引发数秒卡死与时间戳/歌词漂移；对齐上游 `250 ms` 饥饿暂停窗口，防止单次缓冲滞后立刻退回未分离人声导致重唱感；同时补全 `BaseAudioProcessor.getOutput()` / `isEnded()` 类过滤、无条件禁用 `PremResampleAudioProcessor`、清理切换回 44.1 kHz 时的残留重采样器，以及修正 `MnnInferenceBackend` 的 `isFp32` 极性。
- **构建与校验**：
  - `tests/run.py` 全量本地检查通过，合计 `1175` 项检查（`MenuAndPlayerBadgeTest` `170`、`SettingsChecks` `98`、`StreamSelectionChecks` `218`、`NativeQualityPageChecks` `57`、`UsbOutputChecks` `124`、`SingChecks` `400`、`DolbyCapabilityChecks` `54`、`HostCompatibilityChecks` `54`，未传入 `--apk` / `--apk-1631` / `--ampp-apk` 实包参数，**尚未完成 Android 真机联测**）；
  - 产物体积：`AudioEnhancer-1.5.1.zip` `505,434` B（`code.jar` `471,956` B、`classes.dex` `966,540` B / `930` classes / `5,396` methods / `6,471` strings、`lib/arm64-v8a/libaudioenhancer_usb.so` `21,272` B、`lib/armeabi-v7a/libaudioenhancer_usb.so` `20,480` B，已通过 `PluginStore.validateCode/validateDex` 规则校验）。

## 1.5.0 · 2026-12-14

**基于 AM++ SDK v2（`2/2` 清单）新增用户态 USB 独占直出模式（UAC 1.0 / 2.0，绕过 Android SRC）**，并将原设置入口「USB 音频输出」整合更名为「音频输出」，原 Android 14+ 逐比特混音器开关继续标注为实验性功能。

### 新增与调整

- **用户态 USB 独占直出（UAC 1.0 / 2.0）**：
  - 随插件包直接打包符合 AM++ SDK v2 规范的 16KB 页对齐原生等时传输引擎 `lib/<abi>/libaudioenhancer_usb.so`（支持 `arm64-v8a` 与 `armeabi-v7a`，零额外 `.so` 依赖），在用户态通过 `usbdevfs` 异步多队列 URB 与硬件 Feedback 端点时钟同步直驱外接 DAC，绕过 Android AudioFlinger 重采样（SRC），兼容 Android 8.0+ 与 Root / NPatch Embedded 免 Root 嵌入模式。
  - 新增纯 Java `UsbAudioDescriptorParser`（支持 UAC 1.0 / 2.0 播放拓扑解析、Clock Selector / Clock Source 采样率协商与无损 AltSetting 择优）、`UsbAudioDeviceController`（设备热插拔监听、权限请求、采样率锁定及 Feature Unit 硬件音量同步）与 `UsbExclusiveOutput`（基于 SDK v2 `PluginHooks.intercept` + `deoptimize` 拦截 `AudioTrack` 构造、`write`、播放控制、硬件进度/延迟统计与软件增益）。
- **「音频输出」设置重构**：
  - 设置首页模块标题由「USB 音频输出」改为「**音频输出**」。
  - 在「音频输出」内提供「USB 独占直出（UAC 1.0 / 2.0）」开关、「USB DAC 授权与设备重检」入口及「DAC 硬件音量直控」开关（开启 USB 独占后自动优先于系统逐比特输出）；下方保留「系统逐比特输出（实验性） -> 逐比特输出（Bit-perfect · 实验性）」。
- **构建与校验**：
  - `build.py` 支持通过 Android NDK 自动编译并条带化 `libaudioenhancer_usb.so`，`tests/run.py` 扩展 ELF 头/架构与 16KB `PT_LOAD` 对齐检查。
  - 本地自动化检查：通过 1,145 项自动化检查（菜单与徽章 170、设置 98、选轨 218、原生设置页 57、USB 输出 124、Sing 370、Dolby 54、宿主兼容 54）以及 `AudioEnhancer-1.5.0.zip` 包体与双架构 16KB ELF 校验；本轮未传入 `--apk` / `--apk-1631` / `--ampp-apk` 实包参数，尚未完成 Android 真机联测。
  - 构建产物体积：`AudioEnhancer-1.5.0.zip` 501,181 B，`code.jar` 467,927 B（`classes.dex` 958,512 B、926 个类、`5,367` 个方法、`6,452` 个字符串），`lib/arm64-v8a/libaudioenhancer_usb.so` 21,272 B，`lib/armeabi-v7a/libaudioenhancer_usb.so` 20,480 B。

## 1.4.0 · 2026-12-14

**请先升级 AM++ 至 1.7.4 或支持插件 SDK v2 的更新版本。** 旧版宿主无法加载本版插件。1.3.x 用户可直接覆盖导入，原有音质排序和保留功能的设置继续生效。

### 升级须知

- 移除独立的杜比全景声软件渲染、在线播放接管、本地试听和配套运行库。Apple Music 原生空间音频仍可在支持的设备和输出路径上使用。
- 「音轨提示」移至「其他设置」，沿用升级前的开关状态。
- Sing 首次启用时会提示安装必要运行库。模型和额外依赖按需下载。旧缓存缺少校验记录时，需按提示重新安装。

### 播放与歌词

- AutoMix 或交叉渐入渐出开始时，Sing 自动关闭，麦克风暂时禁用。过渡结束或取消后，麦克风恢复可用，Sing 保持关闭，点按即可重新开启。
- 新增「其他设置 → 操作时保持播放控件显示」，默认关闭。打开原生或 tcrrry 翻译菜单、按住或拖动 Sing 滑块时暂停自动隐藏，关闭菜单或松手后重新计时。
- 修复双向滑块拖到顶部松手时退出 Sing、重新开启后位置偏移的问题。启用「允许将人声音量调至 0%」后，滑块可拖到底。
- 修复 CPU 线程数滑块有时无法调回原值的问题。模型推荐改为依据芯片和加速偏好显示，可在「运行详情」查看实际引擎。未下载的模型需点按下载按钮才会开始下载。

### 兼容性

- 适配 Apple Music 7.1.0-beta（1631）的歌词滑块手势和下载音质列表，修复高效 AAC 下载可能沿用原生音质选项的问题。
- 采用 AM++ SDK v2 的链式回调，改进在线选轨、下载选轨和 USB 建轨时的状态清理。调整人声分离与混音处理器的加载顺序。
- 通过 1,146 项自动化检查，以及 Apple Music 1626、1631 实际 APK 的静态检查和 AM++ 1.7.4 独立版、嵌入版的接口校验。1629 使用模拟宿主测试。本版尚未完成 Android 真机联测。

## 历史版本

下表按版本保留主要变化。完整历史记录见 [v1.3.1 时的更新日志](https://github.com/XExcent/Audio-Enhancer-AM-Plus-Plus/blob/v1.3.1/CHANGELOG.md)。

| 版本 | 主要变化 |
| --- | --- |
| 1.3.1 | 调整独立软件渲染运行库的分发方式。该模块已在 1.4.0 移除。 |
| 1.3.0 | 加入杜比全景声软件渲染、在线播放接管和本地试听。 |
| 1.2.6 | 改善 Sing 与音质标识的显示切换，修正滑块和返回手势冲突。 |
| 1.2.5 | 调整液态玻璃菜单的布局、折射和按钮样式。 |
| 1.2.4 | 根据 Apple Music 的原生能力检测结果显示空间音频选项。 |
| 1.2.3 | 更新人声分离设置、模型选择和实时混音界面。 |
| 1.2.2 | 改进播放器音质菜单、玻璃样式和人声分离操作，修复键盘误弹。 |
| 1.2.0 | 引入基于 Sing for Android 的实时人声分离。 |
| 1.1.2 | 改进 Android 14 及以上设备的实验性 USB 高解析音频输出。 |
| 1.1.1 | 修复部分 Apple Music 版本无法手动切换当前歌曲音质的问题。 |
| 1.1.0 | 改进跨版本识别，适配 Apple Music 7.1.0-beta 的类名变化。 |
| 1.0.3 | 统一扩展音质标识、播放器图标和快捷菜单的显示。 |
| 1.0.2 | 修复设置页冲突和扩展音质标识失效，支持切换音质菜单样式。 |
| 1.0.1 | 修复原生音质设置、选轨播放和设置页返回行为。 |
| 1.0.0 | 将自动选轨、USB 输出、播放器菜单和音轨提示拆分为独立模块。 |

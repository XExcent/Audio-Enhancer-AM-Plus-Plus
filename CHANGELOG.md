# 更新日志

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

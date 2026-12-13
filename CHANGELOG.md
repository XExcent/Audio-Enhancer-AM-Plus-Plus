# 更新日志

## 1.3.1

- 杜比全景声运行库改为随仓库分发：在线安装直接从本仓库的 `runtime/` 目录下载运行库包，不再依赖单独的运行库 Release。1.3.0 的在线安装地址不存在，会下载失败；导入本地运行库 ZIP 不受影响。

## 1.3.0

- 新增默认关闭的杜比全景声软件渲染模块，用 OpenJOC 软件解码并渲染 E-AC-3 JOC 音轨，无需杜比硬件。支持双耳渲染、立体声降混、两套 SADIE II HRTF、LFE、输出增益与仅限耳机设置。
- 新增在线接管「强开杜比全景声」（默认关闭，仅适配 Apple Music 7.1.0-beta 1629）：跟随 Apple Music 的播放、暂停、进度与切歌，自动取回并解密曲目的杜比全景声版本，渲染输出期间只静音原生音频，封面、歌词、进度条与通知栏控制保持不变。曲目没有杜比版本、取流/许可/解密/解码失败、拔出耳机或关闭开关时交还原生播放；渲染线程失去响应或静音租约失效时自动恢复宿主音量。
- 新增加密音轨磁盘缓存（LRU，可设上限、一键清理），内容密钥不落盘。运行库改为 OpenJOC 与 AMDL 双库包，带清单、三层 SHA-256 固定与许可证文本。
- 在线接管采用流式处理：音轨边下载边逐样本解密，通常收到开头约 2 秒后即切入软件渲染，不必等整条音轨下载完成；许可申请与下载并行。下载跟不上播放进度或拖动到尚未到达的位置时先交还原生播放，已收到的数据保留，攒够后再切入；每次「跟不上」会把起步所需的提前量加倍，上限 16 秒。密文完整到达后才写入缓存，取消或中断的下载不留残余；解密结果在收到第一秒音频后即校验，错误的密钥不必等到整条音轨下载完才被发现。队列里的下一首同样提前按流式接收，轮到它时从已收到的部分直接切入，不先把整首下完；被跳过或不再需要的提前接收立即中断，不留残余。
- 独立播放引擎接入原生播放页：本地未加密 JOC 文件可在校验能解码后绑定到 Apple Music 自己的播放页，由引擎担任时钟，播放页的播放、暂停、拖动和音量直接控制引擎，进度与逐字歌词使用同一时钟。在线接管同样优先使用独立引擎：解出真实音频后暂停原生播放器，原生页面照常操作；找不到对应的播放页控制器或宿主拒绝时，本曲退回静音跟随。流式音源可以拖动到已下载到的位置；拖动到尚未到达的位置或下载跟不上时，从已听位置交还原生播放，提前量加倍后再切入，全程使用独立引擎。播到曲终时在歌曲自身时长处交还，自动切歌与循环由宿主处理。
- 运行库支持在线下载、离线导入和哈希校验。关闭模块、退出页面或失去音频焦点时停止本地试听。
- Hook 目标按结构在宿主 DEX 中定位，不写死混淆名；依据为 Apple Music 7.1.0-beta（1629）的 jadx 证据。桌面验证覆盖解密、解码、数据层请求序列与接管逻辑中不依赖 Android 的部分，Hook 命中、静音恢复、凭据读取与实际播放待设备验收。

## 1.2.6

- 开启唱歌模式时，音质标识在 250 毫秒内淡出，为原生提示让出位置。关闭后等待 3.5 秒，再用 300 毫秒淡入。等待期间拖动进度条或切歌会立即恢复标识。
- 修复人声分离设置页横向拖动滑块与返回手势的冲突。模型选择页接入设置导航栈，边缘返回与顶部返回键均逐级返回人声分离主页。

## 1.2.5

将液态玻璃音质菜单从底板折射、卡片几何与头部排版到底部按钮全面对齐 [Kifranei 媒体插件](https://github.com/Kifranei/AM-plus-plus-media-plugin) 风格，直接调用 AM++ 宿主真实 `LiquidButton` 胶囊组件，并修复深色播放页文字变黑问题。

### 液态玻璃音质菜单与 Kifranei 全套视觉对齐

- **真实宿主 `LiquidButton` 胶囊按钮**：在 `MenuMaterialResolver` 新增 `HostLiquidButton`，从共享的 AM++ 宿主 ClassLoader 反射调用与 Kifranei `GlassAudioQualityCard` 完全相同的 `com.kyant.backdrop.catalog.components.LiquidButton`（`48dp` 高度、真实背景折射与高光交互、左「设置」半透明白字 / 右「好」亮白黑字、`17sp SemiBold`、移除按钮上方割裂分割线），旧版 AM++ 缺失该类时自动回退至 `CircleShape` 胶囊按钮。
- **卡片与排版统一对齐**：液态玻璃菜单统一采用 `32dp` 外圆角（更快窄菜单 `24dp`）、`360dp` 最大宽度、`0.18f` 轻遮罩（卡外歌词不再过度压暗）、居中大号纯白音质图标（`88×68dp`）+ `22sp SemiBold` 标题 + `16sp` 80% 白编码信息、中性白文字与内缩 `14dp` 圆角胶囊行高亮及纯白 `✓`。
- **Kifranei 桥接与 AM++ 1.7.3 精度修复**：修正 `PluginRunState` 运行态过滤（匹配 1.7.3 实际枚举 `ACTIVE / BLOCKED / DISABLED / FAILED / LOADING / UNSUPPORTED`）并支持按插件类名前缀回退探测；优先按 AM++ 1.7.3 18 参数 `drawBackdrop-C9DIU9E$default` 实测字节码（`onDrawSurface` 索引 13 / 掩码 `0x6FF8`）渲染 Kifranei 折射与轻蒙版，同时保留直调 Kifranei `GlassPlayerDialogKt.popupGlass` 回退链路；未启用 Kifranei 时继续跟随 AM++ 常规/清透液态玻璃设置。
- **修复深色播放页黑字问题**：液态玻璃菜单统一使用中性纯白前景，并为 `PlayerBadgeResources.nativeAccentColor` 增加亮度与饱和度保护，避免 Apple Music 深色播放页返回 `#FF000000` 导致文字与勾选图标发黑。

### 验证说明

- **952 项本地自动化与跨版本检查全部通过**：`MenuAndPlayerBadgeTest` 扩充至 **170 项**（新增 `LiquidButton-nBX6wN0` 签名、Kifranei `popupGlass` 反射签名、`32dp`/`360dp`/`48dp` 视觉规格、AM++ 1.7.3 18 参数 `0x6FF8` 掩码与 `isUsableAccentColor` 校验），叠加 `SettingsChecks`（79）、`StreamSelectionChecks`（217）、`NativeQualityPageChecks`（57）、`UsbOutputChecks`（72）、`SingChecks`（251）、`DolbyCapabilityChecks`（54）与 `HostCompatibilityChecks`（52）。
- **产物体积与 AM++ 1.7.3 真包 ABI 校验**：`AudioEnhancer-1.2.5.zip` 实测 `442,626 B`（`code.jar` `430,010 B`，`classes.dex` `888,732 B` / `856` 类）；通过 AM++ `PluginStore` `validateCode` / `validateDex` 包规则校验，且对 `AM-plus-plus-v1.7.3.apk` 的 DEX ABI 校验为 **`0 missing types, 0 missing methods, 0 missing fields`**。

## 1.2.4

建立统一的原生 Dolby Atmos 能力检测机制并完成全模块适配，严格复用 Apple Music 自身能力判断接口，在不支持原生杜比的设备或音频路径上隐藏相关选项且保留用户原有持久化配置。

### 统一原生 Dolby Atmos 能力检测与路由刷新

- **复用 Apple Music 原生能力接口**：新增 `DolbyCapabilityManager`，统一反射调用 `com.apple.android.music.util.AudioDeviceCapabilities.isDolbyAtmosAvailable()` 与 `isDolbyAtmosAvailable(AudioCapabilities)`，不凭品牌/型号/系统属性推测、不篡改原生能力结果；明确隔离「设备与当前路径原生能力」「用户持久化偏好」「Sing 运行时会话限制」与「实际播放音轨状态」四层状态。
- **音频路由热插拔刷新与容错降级**：通过 `AudioManager.registerAudioDeviceCallback` 监听音频输出设备增删并执行 150ms 防抖刷新及观察者通知；当接口调用异常或宿主版本变动缺失类时安全降级为 `UNKNOWN`，记录去重日志并保留 Apple Music 原生行为，绝不影响正常音乐播放。

### 全模块杜比功能适配

- **音质选择增强设置页**：原生杜比不可用或无法确认时直接隐藏「空间音频」行（非置灰），并在调整、拖动排序或保存其余 4 档立体声音质时通过 `Settings.Route.moveActiveTier` 完整保留隐藏的历史杜比开关与相对位置；原生杜比恢复可用时立即重新显现。
- **音轨选择与下载策略**：`StreamSelection` 与 `DownloadPolicy` 在原生杜比不可用/未知时不覆盖原生 `DolbyAtmosState`（不再强制 `ALWAYS_ON`）、自动跳过 `Mode.ATMOS` 并顺延匹配立体声档位；若历史配置仅启用了 `Mode.ATMOS`，安全回退至 Apple Music 原生策略而不触发停播或下载失败。
- **快捷 / 更快音质选择菜单与原生设置接管**：`MenuIntegration` 在原生杜比不可用时隐藏候选列表中的 `Mode.ATMOS`（且 `selectMode` 拦截过期杜比手动切换），同时保持音质标识、菜单头部与音轨 Toast 如实反映真实播放格式；`NativeQualityPage` 仅在原生杜比确认可用时接管一级「空间音频」与「下载空间音频」行，不可用/未知时完全保留原生行为。
- **Sing 兼容性保持不变**：Sing 启动时仅施加会话级临时立体声限制，绝不标记设备不支持杜比或隐藏杜比设置，停止后恢复原音轨策略。

### 验证说明

- **933 项本地自动化与跨版本检查全部通过**：新增 `DolbyCapabilityChecks`（54 项，覆盖原生支持/不支持、音频路由切换、历史杜比配置保序留存、Sing 正交性、原生接口失败/缺失降级与 `NativeQualityPage`/`DownloadPolicy` 能力门控），叠加 `MenuAndPlayerBadgeTest`（151）、`SettingsChecks`（79）、`StreamSelectionChecks`（217）、`NativeQualityPageChecks`（57）、`UsbOutputChecks`（72）、`SingChecks`（251）与 `HostCompatibilityChecks`（52）。
- **产物体积与 AM++ 1.7.3 真包 ABI 校验**：`AudioEnhancer-1.2.4.zip` 实测 `436,396 B`（`code.jar` `423,983 B`，`classes.dex` `874,824 B` / `845` 类）；通过 AM++ `PluginStore` `validateCode` / `validateDex` 包规则校验，且对 `AM-plus-plus-v1.7.3.apk` 的 DEX ABI 校验为 **`0 missing types, 0 missing methods, 0 missing fields`**。

## 1.2.3

参考上游 [Sing for Android](https://github.com/22cms/sing-for-android) 在零新增外部依赖前提下，以 Material 3 Expressive（M3E）设计语言完整重写「人声分离」前端与模型管理交互，并同步翻新播放器内长按混音浮窗。

### 「人声分离」M3E 前端与交互逻辑重写

- **零依赖 M3E 组件库与动态配色**：新增 `SingM3eComponents`，在 Android 12+ 自动读取系统 Material You 动态调色板（旧系统回退经典 Apple Music Sing 深/浅配色），纯 Compose / Canvas 实现分组圆角卡片（`SingGroupedSection`）、物理弹簧动效、带勾选图标的 M3E 开关、Connected ButtonGroup 联动胶囊按钮、粗轨道滑块、波浪下载进度条（Wavy Progress）、单选按钮、筛选 Chip 与全套矢量图标。
- **独立「选择模型」子页面**：拆出独立 `SingModelSelectionScreen`，支持按「人声输出 / 伴奏输出 / 保留和声 / 模型架构（MDX-NET、VR 3-Band、Vi-NNet）」筛选；每组模型支持折叠/弹簧展开全部版本、多引擎 **ONNX / MNN 标签页切换**、全精度（`FP16` / `QDQ16` / `FP32` / `Native`）自由选择、行内波浪进度下载与取消、删除管理、在线检查目录更新以及硬件加速建议卡。
- **主页面逻辑完善与模型自适应联动**：
  - 顶部状态与当前模型分组卡 + 快捷操作栏（开启/停止分离、选择模型、校验模型）+ 实时混音双滑块与单行 Connected 预设按钮。
  - 「分离设置」补齐暴露「允许完全消除人声」与「平滑人声过渡」全部 4 项开关。
  - 「性能与硬件加速」按当前选中模型类型自适应联动（Vi-NNet 自动隐藏硬件目标与 MNN 精度，ONNX 自动隐藏 MNN 精度），硬件目标改用 Connected ButtonGroup 并配动态说明，CPU 线程数改用步进滑块。
  - 新增上游同款「处理管线与引擎详情」技术卡；子页返回复用 `SettingsPageWindow` 原生 `OnBackPressedCallback`，兼容预测式返回且零 `BackHandlerKt` 依赖。
- **播放器内长按混音浮窗翻新**：`SingMixerOverlay` 升级为 M3E 深色圆角底部面板（顶部把手、动态取色胶囊分离开关、粗轨道滑块与实时高亮 Connected 4 分段预设）。

### 验证说明

- **879 项本地自动化与跨版本检查全部通过**：`MenuAndPlayerBadgeTest`（151 项）、`SettingsChecks`（79 项）、`StreamSelectionChecks`（217 项）、`NativeQualityPageChecks`（57 项）、`UsbOutputChecks`（72 项）、`SingChecks`（251 项）与 `HostCompatibilityChecks`（52 项）。
- **产物体积与 AM++ 1.7.3 真包 ABI 校验**：`AudioEnhancer-1.2.3.zip` 实测 `431,577 B`（`code.jar` `418,931 B`，`classes.dex` `864,444 B` / `838` 类）；通过 AM++ `PluginStore` `validateCode` / `validateDex` 包规则校验，且对 `AM-plus-plus-v1.7.3.apk` 的 DEX ABI 校验为 **`0 missing types, 0 missing methods, 0 missing fields`**。

## 1.2.2

基于 1.2.0 全面打磨播放器音质菜单交互、液态玻璃多插件/多样式跟随、软键盘误弹出修复以及人声分离页面体验。

### 液态玻璃材质跟随升级（Kifranei 优先 → AM++ 清透 / 常规）

- **兼容 Kifranei 媒体插件（`dev.kifranei.ampp.media`）**：打开音质菜单时实时探测 `PluginManager.sessions` 中 Kifranei 插件的运行状态并读取其最新 `settings.json`，当其弹窗液态玻璃处于启用状态时优先按其配置渲染（完整支持 `bottom_bar` 底栏样式、`more_menu` 更多菜单样式与 `no_frost` 无磨砂清透）。
- **跟随 AM++ 最新版清透与常规风格**：未启用 Kifranei 弹窗玻璃时，自动读取 AM++ `phone_liquid_glass_material_style`（`CLEAR` 清透 / `REGULAR` 常规）与弥散度设置，调用 `RegularGlassKt.regularGlass` 并兼容旧版 Backdrop 玻璃回退。

### 音质选择菜单优化与软键盘修复

- **快捷音质选择菜单（短按）**：候选音轨副标题统一遵循 Apple Music 原生位数与排列规范（高解析度/无损为 `24 位/48 kHz · ALAC · 1904 kb/s`，其他为 `48 kHz · AAC · 403 kb/s`，比特率置末）。
- **更快的音质选择菜单（长按）**：精简为更紧凑、更窄的快捷浮层（宽度 `132–172 dp` 并采用左右不对称留白，手指在右侧滑动选择时左侧文字完整可见）；移除顶部当前音轨栏、规格副标题与 `✓` 标记，改为纯高光指示选中，手指移出菜单外时高光消失（松手不做更改）。
- **移除无效开关**：清理音质选择菜单中无实际视觉差异的「共享元素过渡动画」开关（保持旧配置向后兼容读取）。
- **修复退出音质菜单弹出软键盘**：针对快捷菜单与更快菜单同步修复焦点回落问题——在 Android 13+ 上通过 `OnBackInvokedCallback` 处理返回键且浮层全程不向窗口抢夺焦点，退出移除视图时增加 `DecorView` 焦点保护与次帧兜底 IME 隐藏，避免焦点意外落入底层搜索框触发软键盘。

### 人声分离页面体验优化

- 统一去除界面标题中的「(Sing)」后缀，定名为「人声分离」。
- 重排「纯伴奏 / 跟唱 / 原唱 / 纯人声」快捷预设为单行四等分圆角分段按钮，解决三字按钮换行问题。
- 简化杜比全景声兼容逻辑并移除多余开关：播放杜比音轨时开启人声分离自动临时切换回立体声音轨，停止后自动恢复原杜比策略。
- 在人声分离设置页底部新增可点击跳转的 [Sing for Android](https://github.com/22cms/sing-for-android) 原项目开源署名卡片。

### 验证说明

- **871 项本地自动化与跨版本检查全部通过**：`MenuAndPlayerBadgeTest`（151 项）、`SettingsChecks`（79 项）、`StreamSelectionChecks`（217 项）、`NativeQualityPageChecks`（57 项）、`UsbOutputChecks`（72 项）、`SingChecks`（243 项）与 `HostCompatibilityChecks`（52 项）。
- **产物体积与 AM++ 1.7.3 真包 ABI 校验**：`AudioEnhancer-1.2.2.zip` 实测 `356,171 B`（`code.jar` `342,911 B`，`classes.dex` `700,604 B` / `675` 类）；通过 AM++ `PluginStore` `validateCode` / `validateDex` 包规则校验，且对 `AM-plus-plus-v1.7.3.apk` 的 DEX ABI 校验为 **`0 missing types, 0 missing methods, 0 missing fields`**。

## 1.2.0

基于 1.1.2 完整移植并集成开源项目 [Sing for Android](https://github.com/22cms/sing-for-android)（GPL-3.0），为 Apple Music Android 客户端新增独立、默认关闭的**实时人声分离 (Sing)** 模块，支持按需下载推理引擎与模型权重、人声/伴奏独立调节、高通 QNN / GPU / CPU 多后端自动回退、杜比全景声临时切立体声兼容，以及播放器音质标识避让（开关扩展音质标识均生效）。

### 新增实时人声分离 (Sing) 模块

- **独立模块与配置隔离**：在 `Settings` 中新增默认关闭的 `SING` 开关（完全向后兼容既有 `modules-v2` 配置，不迁移不重置现有用户设置），Sing 专属配置独立持久化于 `sing-v1.properties`；不触碰 USB 音频输出与其余既有模块逻辑。
- **实时音频处理管线与异步加载兼容**：
  - 复用上游 `StftEngine`、`VrChunking`、`VrDspEngine`、`PcmOutput`、`NativeInferenceBackend` 与 `MnnInferenceBackend`（匹配上游 v1.2 `libsing_dsp.so` JNI ABI），新增支持独立人声/伴奏增益的 `SingStemMixer`、`SingSeparationEngine` 与 `SingAudioProcessor`。
  - 新增标准 ExoPlayer `AudioProcessor` 动态代理 `SingProxyAudioProcessor`，解决 AM++ 异步加载晚于 `ExoMediaPlayer` / `DefaultAudioSink` 构造导致的原生 `VocalsAudioProcessor == null` 闪退与不生效问题；同时精确读取 `DefaultAudioSink$Configuration` 经 `FloatResamplingAudioProcessor` 后的 `outputSampleRate / outputEncoding / outputPcmFrameSize`，兼容 16-bit、24-bit/32-bit 无损与浮点 PCM。
  - 修复宿主启动期 `setVocalAttenuationLevel(1.0f)` 覆盖用户人声增益的问题，支持长按歌词页 `VocalAttenuationControl` 弹出独立人声/伴奏双滑块混音浮窗 `SingMixerOverlay`，并保持歌词时钟同步与暂停/恢复/Seek/切歌状态清理。
- **推理后端与按需资源管理（方案 A）**：
  - 保持基础插件包轻量，不内嵌大型 `.so` 与模型权重；首次下载模型时按需拉取上游 v1.2 DSP/MNN 库、ONNX Runtime 与 Qualcomm QNN Runtime 并在本地目录执行 SHA-256 / SHA-1 哈希校验与 `0555` 权限配置，下载失败或取消绝不影响 Apple Music 正常播放。
  - 完整保留内置 6 组模型（含 `Apple Sing (Vi-NNet 原生参考引擎)` / `vi_nnet_fp32.vinet`、UVR-MDX-NET、Kim Inst、VR 3-Band 与 Karaoke 系列）及其精确 Git-LFS SHA-256 校验，支持目录更新检查、进度显示、取消下载与完整性核验。
  - 针对骁龙 8 Elite / 小米 17（`SM8850` / Hexagon `V81`）等设备优化 QNN 依赖预加载顺序、动态维度钉死与原子化 EP-Context `.onnx` 缓存，NPU 不可用时自动平滑回退至 NNAPI / GPU(MNN) / XNNPACK / CPU。
- **Dolby Atmos 临时立体声兼容策略**：
  - 遵循 Apple Music Sing 产品逻辑：仅在用户实际启动实时人声分离时临时覆盖杜比选轨策略并切至普通立体声音轨，停止分离或关闭模块后自动恢复原有杜比策略且不修改任何持久化音质设置；自动处理切歌至预加载杜比曲目与仅提供杜比全景声曲目的安全回退。
- **音质标识避让（扩展音质标识开/关均生效）**：
  - 新增 `SingBadgeState` 协调机制：开启实时人声分离时自动隐藏质量徽标（`audio_badge_with_text` / `audio_badge_no_text`），为 Apple Music 原生「唱歌模式已开启 / Sing」胶囊让出槽位；无论是否开启「扩展音质标识」或「音质选择菜单」，均无重叠且关闭分离后精确恢复原音质标识（含 `nativeVariant == 4 / 5` 杜比标识）。

### 开源许可与署名

- 完整保留 Sing for Android（GPL-3.0）、MNN（Apache-2.0）、ONNX Runtime（MIT）与 Qualcomm QNN SDK 的版权及许可声明，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与插件包内 `assets/licenses/`。

### 验证说明

- **865 项本地自动化与跨版本检查全部通过**：`MenuAndPlayerBadgeTest`（124 项）、`SettingsChecks`（100 项）、`StreamSelectionChecks`（217 项）、`NativeQualityPageChecks`（57 项）、`UsbOutputChecks`（72 项）、`SingChecks`（243 项，覆盖人声/伴奏混音数学、多格式 PCM 往返、VR 分块、设备探测与后端回退规划、模型目录与 SHA-256 校验、`SingProxyAudioProcessor`、24-bit 无损 float 配置解析、运行库摘要校验、杜比临时切立体声与恢复、音质标识避让双模式协调）及 `HostCompatibilityChecks`（52 项）。
- **产物体积与 AM++ 1.7.3 真包 ABI 校验**：`AudioEnhancer-1.2.0.zip` 实测 `348,835 B`（`code.jar` `335,728 B`，`classes.dex` `689,880 B` / `671` 类）；通过 AM++ `PluginStore` `validateCode` / `validateDex` 包规则校验，且对 `AM-plus-plus-v1.7.3.apk` 的 DEX ABI 校验为 **`0 missing types, 0 missing methods, 0 missing fields`**。

## 1.1.2

基于 1.1.1 针对 Apple Music Android 的高解析 `Float PCM` 管线深化 Android 14+ 实验性 USB Bit-perfect 输出兼容性（PoC 4），并新增面向 AM++ 宿主的 USB 用户态独占输出方案 C（Hybrid `C1 + C3-FD`）技术提案文档。

### 改进 Android 14+ USB Bit-perfect 输出与 Float PCM 对齐（PoC 4）

- 新增 `UsbPcmConverter` 纯 Java 无损线性 PCM 格式选择与 `Float PCM` 对齐转换器：针对 Apple Music `FloatResamplingAudioProcessor` 将 24-bit 高解析音轨（48 / 96 / 192 kHz ALAC）按 `(s24 << 8) * 4.656612875245797E-10` 缩放到 `ENCODING_PCM_FLOAT` 的行为，支持将其按零 LSB 误差逆变换无损对齐为 USB DAC 逐比特混音器声明的 `ENCODING_PCM_32BIT`（优先）或 `ENCODING_PCM_24BIT_PACKED`（小端输出，非破坏性读取输入 `ByteBuffer` 与字节序并严格按帧长缩放缓冲区与已消费字节数）。
- 在 `UsbOutput34` 拆分 `playbackHooks` 与按需保活的 `writeHooks`：在 `AudioTrack(AudioAttributes, AudioFormat, int, int, int)` 构造函数及 `AudioTrack.Builder` 系列设置器/`build()` **创建音轨之前** 先行请求 `MIXER_BEHAVIOR_BIT_PERFECT` 并改写目标整数编码；创建失败时自动记录拒绝状态并回退还原，防止反复触发异常。
- 挂接 3 参及 4 参 `AudioTrack.write(ByteBuffer, ...)` 重载与防重入嵌套保护，将写入的整数 PCM 字节数按比例精确映射回 `Float PCM` 消费进度，保持 `ExoPlayer` / `AudioTrackPositionTracker` 时钟、A/V 同步与进度条准确；中途关闭 Bit-perfect 开关时保持已打开转换音轨的 `writeHooks` 直至其 `release()` 释放，避免噪声输出。
- 同步更新模块设置页说明与状态文案（区分「创建前已对齐转换」「播放途中开启需切歌或重播对齐」「系统拒绝」等场景）。

### 文档与宿主方案提案（方案 C）

- 新增 [USB 独占模式（AM++ 宿主方案 C）技术提案](docs/USB独占模式-AM++宿主方案C提案.md)，基于对 `com.apple.android.music` `7.1.0-beta (1629)` 与 `AM-plus-plus`（`dc0c36b`）源码的实证分析，给出基于宿主轻量级 `libusbdac.so` + `PluginContext` v2 `UsbAudioService` + 可选透明权限代理（Hybrid `C1 + C3-FD`）的完整接口设计与安全边界，供 AM++ 上游协作评估。

### 验证说明

- **617 项本地自动化与跨版本检查全部通过**：`MenuAndPlayerBadgeTest`（124 项）、`SettingsChecks`（95 项）、`StreamSelectionChecks`（217 项）、`NativeQualityPageChecks`（57 项）、`UsbOutputChecks`（72 项，覆盖 `Float PCM` 逆标定零误差还原、`targetBufferSize` 帧对齐、非破坏小/大端缓冲区转换与部分写入字节映射）与 `HostCompatibilityChecks`（52 项，覆盖合成 `-repackageclasses ""` 1629 APK 解析、`settings2` 重命名原生页、Glasmio/Backdrop 材质策略、动态重载与模块降级回归；未传入本地 1626 APK 与历史 AM++ APK 实包）。
- **产物体积与插件包规则校验**：`AudioEnhancer-1.1.2.zip` 实测 `200,102 B`（`code.jar` `187,704 B`，`classes.dex` `377,228 B` / `398` 类 / `2,270` 方法 / `2,866` 字符串）；通过 AM++ `PluginStore` `validateCode` / `validateDex` 包规则校验。
- Android 14+ 实机 USB DAC `MIXER_BEHAVIOR_BIT_PERFECT` 建轨前申请与 `Float PCM` 对齐直出表现待上机确认，详见 [README](README.md)。

## 1.1.1

基于 1.1.0 修复跨版本 Apple Music 上手动切音质时的「宿主缺少安全重载接口（`PlaybackQueueMediaSource.<init>`）」问题，兼容构造函数参数签名变化及中间状态切换场景。

### 修复跨版本切音质重载失败（`PlaybackQueueMediaSource.<init>` 签名变化）

- 移除 `StreamSelection.ReloadTargets` 对 Apple Music 1626 固定 9 参 `PlaybackQueueMediaSource.<init>` 签名以及 `ExoMediaPlayer$ListenerDelegateImpl` / `convertPlayerState` / 命名字段的强绑定。
- 新增两级跨版本重载方案：优先通过观测 `PlaybackQueueMediaSource` 构造函数捕获宿主原始入参并在切音质重载时原样复原（仅置空 `PlayerMediaItemPositionProvider` 并按需刷新 `ListenerDelegate` 与播放状态），兼容新增、删减或重排参数的新旧版本 Apple Music；若在歌曲播放中途才启用插件导致尚未捕获构造，则按构造函数评分与当前 `mediaSource` / `ExoMediaPlayer` 实例字段类型自动合成参数并回退。
- 同步补齐 `ExoPlayer.prepare(MediaSource, boolean, boolean)`、`setMediaSource(MediaSource, boolean) + prepare()` 与 `setMediaSource(MediaSource, long) + prepare()` 三种重载路径，并在重载异常时解包 `InvocationTargetException` 输出真实根因。

### 验证说明

- **568 项本地自动化与跨版本检查全部通过**：`MenuAndPlayerBadgeTest`（124 项）、`SettingsChecks`（95 项）、`StreamSelectionChecks`（217 项）、`NativeQualityPageChecks`（57 项）与 `HostCompatibilityChecks`（75 项，新增动态 `PlaybackQueueMediaSource.<init>` 11 参乱序捕获与 10 参缺失 `ListenerDelegateImpl` 字段合成回归测试）。
- **产物体积与宿主校验**：`AudioEnhancer-1.1.1.zip` 实测 `195,500 B`（`code.jar` `183,006 B`，`classes.dex` `366,940 B` / `384` 类 / `2,206` 方法 / `2,815` 字符串）；通过 Apple Music 1626 APK 静态契约（`37` 项资源、`14` 个类、`12` 个方法、`34` 个字段）、AM++ `PluginStore` 规则及 `ampp-1.6.9.apk`、`ampp-1.7.1.apk`、`ampp-1.7.2.apk`、`ampp-1.7.3.apk` DEX ABI 校验（全部 `0 missing types, 0 missing methods, 0 missing fields`）。
- 目标版本实机菜单手动切音质与重载播放表现待上机确认，详见 [README](README.md)。

## 1.1.0

基于 1.0.3 全面增强对新版/旧版 **Apple Music（7.0.x–7.1.0-beta，含 `-repackageclasses ""` 等结构变化版本）** 与 **AM++（1.6.9–1.7.3+）** 的跨版本兼容能力，并启用 R8 混淆压缩构建以显著减小插件包与 DEX 体积。

### 跨版本 Apple Music 结构化兼容与降级

- 引入 `HostResolver` 零线索结构化 DEX 解析，移除对硬编码 R8 类名/字段假设的依赖，兼容 Apple Music 7.0.x 至 7.1.0-beta（包含 `-repackageclasses ""` 导致的包路径扁平化以及 `settings2` 等类名重命名场景），并由运行时反射缓存兜底识别上下文访问方法与点击监听字段。
- 补齐 `StreamSelection` 对旧版/新版播放与选轨可选接口的兼容，并支持 `ExoPlayer.setMediaSource` + `prepare()` 作为切音质重载的回退路径；继续仅 Hook `SettingsViewModel.getAudioCategory` / `getDownloadsCategory` 避开 AM++ 自身 Hook 的 `SettingsViewModel.getPreferenceItems`，防止宿主冲突。
- 按模块拆分依赖检查并实现单模块平滑降级（涵盖 `NativeQualityPage`、`DownloadPolicy`、`QualityTakeover`、`MenuIntegration`、`PlayerBadgeBinder`、`NativeDisclosure`、`UsbOutput34`），缺少特定可选项时仅记录跳过日志，不影响插件其余模块运行。

### 跨版本 AM++（1.6.9–1.7.3+）兼容与 UI 去重优化

- 兼容 AM++ 1.7.2+ Glasmio 新液态玻璃接口（`com.kyant.backdrop.regular.RegularGlassKt.regularGlass-*$default`）与旧版 Backdrop 玻璃回退逻辑，按运行时探测结果自动选取并缓存材质句柄。
- 将 `MenuOverlayHost` 中重复的浮层宿主视图统一收敛到 `SettingsHostView`，同步精简 `SettingsPageView`、`SettingsModulePage`、`QualitySettings` 与 `MenuPopupContent` 的外部 UI 组件与图标依赖，并将 `MiuixTheme` 作用域收窄至仅 Miuix 菜单档位使用。

### R8 压缩构建与代码整理

- 移除历史冗余的 `src/local/` 目录，抽取 `AudioFormatUtil` 与 `PlaybackObserver` 共享辅助类复用音轨解析及播放监听逻辑，并精简 `build-dependencies.json` 编译依赖。
- 在 `build.py` 中接入 R8（`--release --min-api 26`，配置见 `proguard-rules.pro`）与最高压缩等级打包：`AudioEnhancer-1.1.0.zip` 体积由 1.0.3 的 `241,938 B` 降至 **`192,685 B`**（`-20.4%`），`code.jar` 由 `229,003 B` 降至 **`180,105 B`**（`-21.4%`），`classes.dex` 由 `551,860 B`（387 类 / 2,970 方法 / 4,799 字符串）降至 **`361,788 B`**（382 类 / 2,183 方法 / 2,797 字符串，DEX 体积 `-34.4%`）。

### 验证说明

- **553 项本地自动化与跨版本检查全部通过**：`MenuAndPlayerBadgeTest`（124 项）、`SettingsChecks`（95 项）、`StreamSelectionChecks`（214 项）、`NativeQualityPageChecks`（57 项）及新增的 `HostCompatibilityChecks`（63 项，覆盖真实 1626 APK 零线索结构化 DEX 扫描、合成 `-repackageclasses ""` 1629 APK 解析、`settings2` 重命名原生页、Glasmio/Backdrop 材质策略及各模块单点缺失降级）。
- **宿主契约与 AM++ ABI 校验**：真实 Apple Music 1626 APK 静态契约核验通过（`37` 项资源、`14` 个类、`12` 个方法、`34` 个字段）；R8 构建产物 `AudioEnhancer-1.1.0.zip` 通过 AM++ `PluginStore` 包/DEX 规则校验，且对 `ampp-1.6.9.apk`、`ampp-1.7.1.apk`、`ampp-1.7.2.apk`、`ampp-1.7.3.apk` 的 DEX ABI 校验均为 **`0 missing types, 0 missing methods, 0 missing fields`**。
- 真机环境运行、实际播放曲目切换、Glasmio 实时玻璃渲染与手势动画表现仍待真机验收，详见 [README](README.md)。

## 1.0.3

基于 1.0.2 统一扩展音质标识文案并优化播放器标识与快捷选单图标显示，继续适配 Apple Music Android 7.0.3（1626）与 AM++ 1.7.1。

### 播放器标识与选单显示调整

- 统一扩展音质标识文案：将原先的「标准」「高品质」同步调整为「高效」「高质量」（复用宿主 1626 `settings_streaming_option_high_efficiency_title` / `settings_streaming_option_high_quality_title` 字符串），与音质路线选项保持一致。
- 移除快捷音质选单头部在「高效」「高质量」及普通/无格式状态下的无损专用图标，改为纯文字无图标展示（仅无损、高解析度无损与 Dolby 保留对应图标）。
- 空间音频标识恢复为 Apple Music 原生样式显示（不再额外绘制 `bg_lossless_audio_badge` 背景块、内边距与着色覆盖）。

### 验证说明

- 490 项本地自动化检查及 Apple Music 1626 APK 契约验证已通过（95 项配置与保存提示、214 项选轨、124 项菜单与徽标、57 项一/二级原生设置接管检查；核验 37 项资源、14 个类、12 个方法、34 个字段）。
- 扩展标识文案、空间音频原生无背景块显示及快捷选单无图标样式等效果仍待真机验收。详见 [README](README.md)。

## 1.0.2

基于 1.0.1 解决与 AM++ 的设置页 Hook 冲突、修复播放器扩展音质标识失效，并新增音质菜单原生/液态玻璃样式切换，继续适配 Apple Music Android 7.0.3（1626）与 AM++ 1.7.1。

### 冲突与设置接管

- 一级原生设置页接管改用宿主分类构造器 `SettingsViewModel.getAudioCategory` 与 `SettingsViewModel.getDownloadsCategory`（保留二级页 `AudioQualitySettingsViewModel.getPreferenceItems`），彻底避开 AM++ 自身 Hook 的 `SettingsViewModel.getPreferenceItems` 共享目标冲突。

### 扩展音质标识修复

- 修复宿主 `q8.W2.I` 将非无损曲目 `audio_badge_text` 设为 `View.GONE` 且 `q8.qb.l()` 周期性重置视图可见性与点击监听导致的扩展标识失效，并清除非无损标识的左侧图标留白与杜比胶囊重复重绘。
- 为 `PlayerBadgePolicy` 增加基于 `Y0` 状态字段（`W`/`T`/`U`/`V`/`c`/`a`）的格式回退，并为 `MenuIntegration` 与 `StreamSelection` / `PlaybackNotifications` 补充 `ExoMediaPlayer.currentTrackFormat`、`onIsPlayingChanged` 监听、非 `Long`/空 `periodUid` 兼容及播中状态同步。

### 音质菜单样式开关

- 在「音质选择菜单」新增「液态玻璃菜单」开关（默认关闭）：开启后保持与 1.0.1 一致的 AM++ 液态玻璃 / Miuix 菜单样式；关闭后采用 Apple Music 1626 原生菜单样式（复用宿主 `background_color_layer1` / `apple_material_background` / `corner_radius_xl` / `dialog_quality_disclosure` 居中头部排版与原生分隔线及按钮样式）。

### 验证说明

- 481 项本地自动化检查及 Apple Music 1626 APK 契约验证已通过（95 项配置与保存提示、214 项选轨、115 项菜单与徽标、57 项一/二级原生设置接管检查；核验 37 项资源、14 个类、12 个方法、34 个字段）。
- AM++ 冲突解除、扩展标识显示与交互、原生/液态玻璃样式效果、真实曲目切换、预见式返回手势及 USB DAC 等仍待真机验收。详见 [README](README.md)。

## 1.0.1

基于 1.0.0 修复原生二级设置页接管、插件选轨播放、重启提示及设置页预见式返回问题，继续适配 Apple Music Android 7.0.3（1626）与 AM++ 1.7.1。

### 原生设置接管

- 新增 Apple Music 二级「音频质量」设置页接管（`AudioQualitySettingsViewModel.getPreferenceItems`）：自动接管开启时，「无损音频」开关及蜂窝/Wi-Fi/下载质量行全部使用宿主禁用样式置灰并禁止点击，同时在下方标注「该选项已被音质增强插件接管」；二级页返回前台时自动刷新。
- 同步加固一级设置页接管（`SettingsViewModel.getPreferenceItems`），保持一/二级设置页接管状态一致。

### 播放选轨修复

- 解除在线缓存单轨锁定（`PlayerHlsDataSourceFactory.getDedicateDownloadedPlaylist`），避免已缓存单轨覆盖插件自动或手动选定的音轨（离线下载与无网络缓存播放不受影响）。
- 修复非帧内手动选择与「本次停止接管」策略路由、曲库 `downloadLocation` 假阳性过滤、跨渲染器家族切换保护、解码格式 `periodId=0` 回退及起始位置重载保护，确保自动与手动选轨都能正确播放目标音轨。

### 设置页交互与提示

- 插件内四个全屏设置页窗口改用 Miuix `NavDisplay` + `NavTransitions.MiuixDefault` 与横向 `swipeDismiss`，与 AM++ 1.7.1 原生预见式返回一致（同步将编译目标升级至 JVM 21，D8 仍打包至 `--min-api 26`）。
- 核查全部模块与子开关的运行时生效机制，明确即时生效与需要重启的提示契约，并补齐统一重启提示文案「已保存设置，重启 Apple Music 后启用或停用」。

### 验证说明

- 448 项本地自动化检查及 Apple Music 1626 APK 契约验证已通过（86 项配置与保存提示、208 项选轨、98 项菜单与徽标、56 项一/二级原生设置接管检查；核验 27 项资源、13 个类、9 个方法、28 个字段）。
- 真实曲目切换、预见式返回手势、USB DAC、插件共存、无障碍和动画性能仍待真机验收。详见 [README](README.md)。

## 1.0.0

适配 Apple Music Android 7.0.3（1626）与 AM++ 1.7.1。相对于 0.6.0，本版将自动选轨、USB 输出、播放器菜单和音轨提示拆成四个可独立启用的模块。

### 设置与保存

- 四个模块各有全屏设置页。首次使用时全部开关关闭。停用模块后仍可从首页进入，重新启用时恢复已保存的子配置。
- 移除全局保存按钮。独立开关即时保存，蜂窝网络、Wi-Fi 与下载的音质路线在确认后提交。关闭模块会丢弃路线草稿。
- 自动接管生效后，原生一级设置中的「空间音频」「下载空间音频」和「音频质量」显示接管说明，并使用宿主禁用样式。

### 播放器与 USB

- 新增标准、高品质和 Dolby Atmos 扩展标识。短按标识可查看歌曲候选音质，长按可滑动选择、滑出取消或松手后点选。两种菜单分别控制共享元素动画。
- 手动选择和「本次停止接管」仅作用于当前播放。暂停、拖动进度或切换音质引起的重载保留选择。切歌、单曲循环进入下一遍或重新点播时恢复全局策略。
- USB 模块按设备与播放事件更新状态。在 Android 14 及以上，可向兼容 DAC 申请与音频格式匹配的 Bit-perfect 混音器。端到端逐比特输出仍需通过实际硬件测量。
- 音轨 Toast 可单独关闭，保存反馈和播放错误仍可显示。

### 升级与已知问题

- 本版不迁移旧配置。首次使用自动选轨时，请为要使用的场景选择至少一个档位并保存。空路线可能导致在线播放停止或下载失败。
- 在已打开的 Apple Music 一级设置页上方切换接管，底下的设置行可能暂时保留旧状态。退出并重新进入该页即可刷新。
- 333 项本地自动化检查已通过。真实曲目切换、USB DAC、插件共存、无障碍和动画性能尚待真机验收。详见 [README](README.md)。

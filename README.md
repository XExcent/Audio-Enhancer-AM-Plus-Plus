# AM++ 音质增强 1.2.0

音质增强为 Android 版 Apple Music 提供按网络排序选轨、播放器内临时切换音质、实验性 USB 输出、音轨提示以及基于 [Sing for Android](https://github.com/22cms/sing-for-android)（GPL-3.0）移植的**实时人声分离 (Sing)**。适配 **Apple Music 7.0.x–7.1.0-beta（含 `-repackageclasses ""` 等包名结构变化版本，通过结构化 DEX 解析与单模块平滑降级兼容）** 与 **AM++ 1.6.9–1.7.3+**（同时支持 Glasmio 新液态玻璃与旧版 Backdrop 玻璃回退）。

[下载 1.2.0 插件包](AudioEnhancer-1.2.0.zip?raw=true) · [查看更新日志](CHANGELOG.md) · [第三方许可说明](THIRD_PARTY_NOTICES.md) · [USB 独占宿主方案 C 提案](docs/USB独占模式-AM++宿主方案C提案.md)

## 安装

1. 将插件 ZIP 保存到手机，在 AM++ 的插件管理页面导入并启用「音质增强」。插件 ID 为 `com.excent.audioenhancer`，作者为 Excent。
2. 按宿主提示重新打开 Apple Music，进入插件设置，启用需要的模块。
3. 使用自动选轨时，进入「音质选择增强」，为相应场景勾选音质档位并保存路线。只想对当前歌曲手动选轨时，可以单独开启「音质选择菜单」及其短按或长按功能。

首次使用时所有总开关、子开关和路线档位均关闭。本版使用独立配置文件，不读取旧版配置。

## 设置与生效时机

首页的五个入口始终可进入。每个入口打开一个全屏设置窗口，第一项「启用」控制该模块。关闭模块会禁用其他设置项并保留已保存的选项。

| 模块 | 操作与生效时机 |
| --- | --- |
| 音质选择增强 | 按蜂窝网络、Wi-Fi、下载分别启用和排序音质档位。编辑后确认保存，在下一次相应选轨或下载选择时使用。关闭模块会丢弃未提交的路线修改。|
| USB 音频输出 | 模块和 Bit-perfect 分别保存。Android 14 及以上在兼容的 USB DAC 上，在 `AudioTrack` 创建前按播放格式请求系统逐比特混音器，并将高解析 `Float PCM` 无损对齐为 DAC 原生 24/32-bit 整数 PCM。设备状态随事件更新，拔出后仍可关闭已开启的开关。|
| 音质选择菜单 | 扩展标识、短按完整菜单、长按快捷浮层与共享元素动画独立启用；「液态玻璃菜单」关闭时默认采用 Apple Music 原生样式，开启后使用液态玻璃与 Miuix 菜单样式。开启实时人声分离时自动避让 Apple Music 原生「唱歌模式已开启」标识，关闭分离后自动恢复。|
| 音轨提示 | 单独控制音轨选择 Toast。设置保存反馈和无匹配音轨的播放错误可独立显示。|
| 人声分离 (Sing) | 默认关闭。基于 Sing for Android 移植，支持按需下载运行库与 6 组模型（含 `Apple Sing (Vi-NNet 原生参考引擎)` 与 UVR-MDX-NET / VR 系列）、高通 QNN NPU / GPU(MNN) / CPU 自动回退、人声与伴奏独立音量调节（长按歌词页麦克风可调出双滑块浮窗）、启动分离时临时将杜比全景声切至立体声并在停止后自动恢复原杜比策略。|

模块开关即时保存。音质路线仍保留原有的严格匹配行为。**首次开启音质选择增强后，请为要使用的场景选好至少一个音质档位并保存。** 空路线或无匹配音轨会停止相应的在线播放，新下载可能失败。已下载文件需要重新下载才会改变保存的版本。

## 播放与原生设置

- 播放器共用一个选轨入口，按本次手动选择、已生效的自动路线、宿主原生策略的顺序选轨。菜单候选来自当前歌曲暴露的音轨。渲染器确认的格式用于显示实际音质。
- 「本次停止接管」在当前播放已执行自动选轨时出现。暂停、拖动和为切换音质而重载时保留本次策略。切歌、播完后单曲循环、队列内重新点播同一首时清除。
- 扩展标识包括高效与高质量（空间音频保持原生显示样式，无背景块）。短按菜单提供「设置」与「好」。长按菜单支持拖到选项松手、滑出取消、原处松手后点选。「液态玻璃菜单」默认关闭，采用 Apple Music 原生菜单样式与颜色/圆角规范；开启后优先使用 AM++ 1.7.2+ Glasmio 新液态玻璃与旧版 AM++ Backdrop 玻璃，缺失时自动回退到 Miuix 菜单或 Apple Music 底栏材质。组件比较见 [长按音质菜单选型](docs/长按音质菜单选型.md)。
- 音质接管同时通过结构化 DEX 解析在 Apple Music 的一级设置页（Hook 私有分类构造器 `getAudioCategory` 与 `getDownloadsCategory`，避免与 AM++ 自身 Hook 的 `SettingsViewModel.getPreferenceItems` 产生冲突）替换「空间音频」「下载空间音频」「音频质量」对应行，并在二级「音频质量」设置页（`AudioQualitySettingsViewModel.getPreferenceItems`）置灰「无损音频」开关及各场景音质入口并禁用点击，同时在列表卡片下方标注「该选项已被音质增强插件接管」（保留各行原始标题与当前音质说明）。若宿主缺少部分可选项或结构变化，单模块平滑跳过接管而不影响插件其余功能。二级页每次返回前台时宿主会刷新显示；如果一级设置页在切换接管时已经打开在后台，需退出并重新进入一级页以触发宿主重建行数据。
- 插件内「音质选择增强」「USB 音频输出」「音质选择菜单」「音轨提示」设置页窗口使用 Miuix `NavDisplay` + `NavTransitions.MiuixDefault` 与横向 `swipeDismiss`，与 AM++ 本身的预见式返回手感一致。
- 模块开关与保存反馈按实际生效机制区分：当前各开关通过 AM++ 运行时动态挂载或撤销 Hook 即时生效，保存时分别提示「已保存并启用设置」与「已保存并停用设置」（播放新路线或音轨变化时在下一曲/下次播放生效），同时保留需要重启时的统一提示「已保存设置，重启 Apple Music 后启用或停用」。

## 构建与本地检查

在 Windows 准备 JDK 21、Python 3、Android SDK 平台 android-37.0、Build Tools 37.0.0，以及含 build-dependencies.json 所列版本的 Gradle 模块缓存。在项目目录运行：

```powershell
python build.py --sdk <SDK目录> --gradle-cache <files-2.1目录>
python tests/run.py --sdk <SDK目录> --gradle-cache <files-2.1目录> --plugin-zip AudioEnhancer-1.2.0.zip --ampp-apk <AM-plus-plus-v1.7.3.apk>
```

`build.py` 在 Kotlin/Compose 与 Java 编译后执行 R8（`--release --min-api 26`，配置见 `proguard-rules.pro`）生成优化后的 `classes.dex` 与压缩插件包 `AudioEnhancer-1.2.0.zip`（`348,835 B`，`code.jar` `335,728 B`，`classes.dex` `689,880 B` / `671` 类），并包含 `plugin.json`、`assets/licenses/LICENSE` 与 `assets/licenses/THIRD_PARTY_NOTICES.md`。各第三方组件与上游 Sing for Android 的来源及许可见 [第三方说明](THIRD_PARTY_NOTICES.md)。

本轮完成以下本地编译、体积校验与自动化检查（共 865 项 JVM/跨版本检查）：
- `MenuAndPlayerBadgeTest`：124 项（菜单交互、扩展标识与播放器徽标绑定）。
- `SettingsChecks`：100 项（配置持久化、向后兼容、默认值与保存提示）。
- `StreamSelectionChecks`：217 项（选轨优先级、手动切换、重载与格式识别及生命周期回滚）。
- `NativeQualityPageChecks`：57 项（原生一/二级设置页接管与跳过边界）。
- `UsbOutputChecks`：72 项（`Float PCM` 逆标定零误差对齐、小端/大端偏移缓冲区非破坏转换、`targetBufferSize` 帧对齐与部分写入消费映射）。
- `SingChecks`：243 项（人声/伴奏混音数学、多格式 PCM 往返、VR 分块、设备探测与后端回退规划、模型目录与 SHA-256 校验、`SingProxyAudioProcessor`、24-bit 无损 float 配置解析、运行库摘要校验、杜比临时切立体声与恢复及音质标识避让双模式协调）。
- `HostCompatibilityChecks`：52 项（合成 `-repackageclasses ""` 1629 APK 解析、`settings2` 重命名原生页兼容、Glasmio/Backdrop 材质策略、动态 `PlaybackQueueMediaSource.<init>` 捕获与字段合成重载及各模块单点缺失降级回归）。
- AM++ `PluginStore.validateCode` / `validateDex` 与 `AM-plus-plus-v1.7.3.apk` ABI 校验：`AudioEnhancer-1.2.0.zip` 通过（`348,835 B`，`0 missing types, 0 missing methods, 0 missing fields`）。

## 已知限制与待验收项

- 在一首歌的播放过程中首次打开菜单功能，如果宿主还未上报候选或实际格式，需等下一次播放事件或重新点播。菜单不会补造候选。
- 在播放中首次开启 USB 请求，当前 `AudioTrack` 可能要到下次播放或暂停后恢复才被观察到（高解析 `Float PCM` 音轨需等切歌或重播创建新 `AudioTrack` 后才会触发创建前混音器请求与无损整数转换对齐）。系统接受请求仅说明首选混音器和格式匹配，整条输出链路是否逐比特一致需要仪器验证。
- 构建依赖按最小闭集配置（`build-dependencies.json`），静态 ABI 与签名检查尚未覆盖真机加载、视觉和手势差异。
- 尚无真机结果。待验收项包括在 Apple Music 7.0.x–7.1.0-beta 与 AM++ 1.6.9–1.7.3+ 组合上的安装导入、原生一/二级设置页即时置灰与恢复、Glasmio 液态玻璃效果、菜单及设置页预见式返回动画、四种点击及长按组合、真实曲目与缓存/离线下载切换、暂停和重播边界、USB 插拔、其他菜单插件共存、深色模式、大字号、TalkBack、玻璃与动画帧时间，以及反复进出播放器后的内存占用。

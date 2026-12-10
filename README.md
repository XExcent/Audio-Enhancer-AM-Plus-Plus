# AM++ 音质增强（Audio Enhancer）

为 Android 版 Apple Music 提供模块化音质与播放体验增强的 [AM++](https://github.com/Zennmn/AM-plus-plus) 插件（插件 ID：`com.excent.audioenhancer`，作者：Excent，当前版本：**1.2.5**）。

适配 **Apple Music 7.0.x–7.1.0-beta**（通过结构化 DEX 解析与单模块平滑降级，兼容 `-repackageclasses ""` 等包结构变化版本）与 **AM++ 1.6.9–1.7.3+**。

[下载 1.2.5 插件包](AudioEnhancer-1.2.5.zip?raw=true) · [更新日志](CHANGELOG.md) · [第三方许可说明](THIRD_PARTY_NOTICES.md) · [长按音质菜单选型](docs/长按音质菜单选型.md) · [USB 独占宿主方案 C 提案](docs/USB独占模式-AM++宿主方案C提案.md)

---

## 功能概览

插件首页包含五个完全独立的功能模块，**首次安装时全部默认关闭**，互不依赖，按需开启即可通过 AM++ 运行时动态挂载或撤销 Hook 即时生效：

| 模块 | 核心能力 |
| --- | --- |
| **音质选择增强** | 按 **蜂窝网络流播放 / Wi-Fi 流播放 / 下载** 三个场景分别启用并拖动排序音质回退路线，同时接管并置灰 Apple Music 原生一/二级音质设置页。 |
| **音质选择菜单** | 播放器扩展音质标识、短按完整音质菜单、长按窄幅滑动快捷菜单，以及支持 **Kifranei 媒体插件优先 → AM++ 常规/清透跟随** 的液态玻璃样式。 |
| **人声分离** | 基于 [Sing for Android](https://github.com/22cms/sing-for-android)（GPL-3.0）移植的实时人声分离，支持人声/伴奏独立混音、按需下载运行库与 6 组模型、高通 QNN NPU / GPU(MNN) / CPU 自动回退与杜比全景声自动兼容。 |
| **USB 音频输出** | 实验性 Android 14+ USB DAC `Bit-perfect` 逐比特输出，支持建轨前请求逐比特混音器并将高解析 `Float PCM` 零误差对齐为 DAC 原生 24/32-bit 整数 PCM。 |
| **音轨提示** | 切歌或音轨切换时通过 Toast 提示当前实际播放的音质档位与音频规格，与其他模块解耦。 |

---

## 模块详解

### 1. 音质选择增强

- **分场景回退路线**：分别配置 **蜂窝网络流播放**、**Wi-Fi 流播放** 与 **下载** 的音质顺序；蜂窝与下载支持一键「与 Wi-Fi 流播放相同」。
- **五档自由排序**：支持 **高解析度无损**（ALAC > 48 kHz）、**无损**（ALAC ≤ 48 kHz）、**Dolby Atmos**、**高质量**（AAC ≥ 256 kb/s）、**高效**（AAC < 256 kb/s）独立开关与长按左侧三横手柄拖动排序（支持 TalkBack 上下移无障碍操作）。
- **原生 Dolby Atmos 能力检测与自动适配**：直接复用 Apple Music 原生 `AudioDeviceCapabilities.isDolbyAtmosAvailable` 接口并监听音频输出路由变化。在不支持或无法确认原生杜比的设备/路径上，自动隐藏设置页与快捷/更快菜单中的空间音频选项、跳过杜比选轨/下载/原生空间音频设置接管，同时完整保留历史持久化配置而不删除重置，且音质标识与音轨 Toast 始终如实显示实际播放格式。
- **暂存与确认**：路线编辑仅暂存在当前页面，点击底部「确定」后统一保存全部场景；关闭模块或离开页面将丢弃未提交草稿。
- **严格匹配策略**：首次启用后请为目标场景勾选至少一个音质档位并保存；空路线或歌曲无匹配音轨时会停止对应在线播放，新下载可能失败；已下载曲目需重新下载才会改变本地音轨。
- **原生设置页接管**：通过结构化 DEX 解析 Hook Apple Music 一级设置页分类构造器（`getAudioCategory` / `getDownloadsCategory`，避免与 AM++ 自身 Hook 的 `SettingsViewModel.getPreferenceItems` 冲突）及二级「音频质量」设置页，置灰对应原生选项并标注「该选项已被音质增强插件接管」；若宿主结构变化导致部分入口不可用，单模块自动跳过不影响其他功能。

### 2. 音质选择菜单

模块总开关下包含四个独立子项，均可按需组合：

- **扩展音质标识**：在播放器中为「高效」「高质量」补齐音质标识显示（空间音频保留 Apple Music 原生无背景块样式）。开启实时人声分离时，无论是否启用扩展标识，都会自动隐藏音质徽标为 Apple Music 原生「唱歌模式已开启」胶囊让出位置，关闭分离后自动恢复。
- **快捷音质选择（短按音质标识）**：打开完整音质菜单，显示当前音轨与本曲实际可用的候选列表。候选副标题遵循 Apple Music 原生规范（高解析度/无损如 `24 位/48 kHz · ALAC · 1904 kb/s`，其他如 `48 kHz · AAC · 403 kb/s`，比特率置末），底部提供「设置」与「好」。
- **更快的音质选择（长按音质标识）**：紧凑窄幅快捷浮层（`132–172 dp`，左右不对称留白确保手指在右侧滑动时左侧文字完整清晰），仅展示音质名称与「本次手动」/「本次停止接管」等关键信息，采用纯高光反馈选中项：
  - 按住拖动至目标项松手即切换；
  - 手指移出菜单区域后高光消失，此时松手不做任何更改；
  - 原地松手后也可继续点选。
- **液态玻璃菜单**：默认关闭（采用 Apple Music 原生菜单样式）。开启后采用与 Kifranei 音质卡一致的 `32dp` 大圆角居中卡片、中性白圆角胶囊行高亮、`0.18f` 轻遮罩与 AM++ 宿主真实 `48dp` 胶囊 `LiquidButton`（左半透明白字「设置」/ 右亮白黑字「好」），并实时按以下优先级渲染材质：
  1. **Kifranei 媒体插件（优先）**：若已安装并活跃运行 [Kifranei 媒体插件](https://github.com/Kifranei/AM-plus-plus-media-plugin)（`dev.kifranei.ampp.media`）且启用了弹窗液态玻璃，自动跟随其当前样式（`bottom_bar` 底栏样式 / `more_menu` 更多菜单样式 / `no_frost` 无磨砂清透）。
  2. **AM++ 原生液态玻璃**：未启用 Kifranei 弹窗玻璃时，自动跟随 AM++ 最新版液态玻璃风格（同时适配 **常规 Regular** 与 **清透 Clear** 材质及弥散度，并兼容旧版 Backdrop 玻璃）。
  3. **平滑回退**：上述材质不可用时自动回退至 Miuix 或 Apple Music 原生材质。

> **选轨优先级与生命周期**：播放器共用统一选轨入口，按 **本次手动选择 > 已生效的自动路线 > 宿主原生策略** 依次决策。当前播放处于自动选轨接管时，菜单中会出现「本次停止接管」。暂停、拖动进度条及切音质重载时保留本次手动策略；切歌、播完单曲循环或队列内重新点播时自动清除。

### 3. 人声分离

基于开源项目 [Sing for Android](https://github.com/22cms/sing-for-android)（GPL-3.0）完整移植，采用零外部依赖自绘的 **Material 3 Expressive（M3E）** 前端界面（Android 12+ 支持系统 Material You 动态配色）与独立配置持久化（`sing-v1.properties`）：

- **实时人声分离与独立混音**：支持人声音量与伴奏音量独立 `0–100%` 实时调节，提供单行 M3E Connected ButtonGroup 快捷预设（**纯伴奏 / 跟唱 / 原唱 / 纯人声**），支持 **保留侧边和声**、**双向滑块模式（伴奏 ↔ 清唱）**、**允许完全消除人声** 与 **平滑人声过渡**；在 Apple Music 歌词页长按麦克风按钮可调出 M3E 深色圆角双滑块混音浮窗。
- **独立「选择模型」页与按需下载**：基础插件包保持轻量，不打包大型 `.so` 或权重文件。独立模型选择子页支持按人声/伴奏输出、保留和声与架构家族（`MDX-NET` / `VR 3-Band` / `Vi-NNet`）筛选，每组模型支持折叠/展开全部版本与 **ONNX / MNN 引擎标签切换**，自由选择 `FP16 / QDQ16 / FP32 / Native` 精度并支持行内波浪进度条下载、取消、在线目录更新检查与 SHA-256 完整性校验。内置 6 组模型（含 `Apple Sing (Vi-NNet 原生参考引擎)` 与 UVR-MDX-NET / Kim Inst / VR 3-Band / Karaoke 系列）；下载失败或文件损坏绝不影响 Apple Music 正常播放。
- **多后端硬件加速与模型自适应联动**：性能设置根据所选模型自动隐藏不适用项（Vi-NNet 隐藏硬件目标与 MNN 精度，ONNX 隐藏 MNN 精度），硬件目标采用 Connected ButtonGroup 一键切换（**自动 / 高通 QNN Hexagon NPU / GPU / NNAPI / CPU**）并配 CPU 推理线程数步进滑块、节能缓冲限速（Eco Mode）与处理管线/引擎详情卡。NPU 不可用时平滑回退，绝不阻塞正常播放。
- **Dolby Atmos 兼容策略**：遵循 Apple Music Sing 产品逻辑——仅在用户实际启动实时人声分离时临时切换至普通立体声音轨，停止分离或关闭模块后自动恢复用户原有杜比策略，不改动任何持久化音质配置；若歌曲仅有杜比全景声音轨则明确提示并安全回退。
- **播放管线兼容**：通过 ExoPlayer `AudioProcessor` 动态代理适配 AM++ 异步加载与 16-bit / 24-bit / 32-bit / Float PCM 输出，支持暂停、恢复、Seek、切歌与队列切换并尽可能保持歌词同步。

### 4. USB 音频输出（实验性）

- 模块总开关与 **Bit-perfect 逐比特输出** 独立保存，实时监听外接 USB DAC 插拔状态（设备拔出后仍允许手动关闭已开启的开关）。
- 在 Android 14 及以上且连接兼容 USB DAC 时，会在 `AudioTrack` 创建前按播放格式请求系统逐比特混音器（`MIXER_BEHAVIOR_BIT_PERFECT`），并将 Apple Music 内部经 `FloatResamplingAudioProcessor` 缩放的高解析 `Float PCM` 零误差无损对齐为 DAC 原生支持的 24-bit 或 32-bit 整数 PCM。

### 5. 音轨提示

- 独立控制切歌或音轨切换时的当前音质与音频规格 Toast 提示；设置保存反馈与无匹配音轨的播放错误提示独立展示，互不干扰。

---

## 安装与使用

1. 下载最新插件包 [AudioEnhancer-1.2.5.zip](AudioEnhancer-1.2.5.zip?raw=true) 到手机。
2. 打开 **AM++** → 插件管理 → 导入 ZIP 并启用「音质增强」。
3. 按宿主提示重启 Apple Music，进入 AM++ 插件设置页面，按需开启所需模块：
   - 使用自动选轨：进入「音质选择增强」，启用模块并为对应网络/下载场景勾选排序音质档位后点击「确定」。
   - 仅手动临时切音质：单独进入「音质选择菜单」，按需开启「扩展音质标识」「快捷音质选择」「更快的音质选择」或「液态玻璃菜单」。
   - 使用实时人声分离：进入「人声分离」，启用模块后按需下载任一模型即可在设置页或 Apple Music 歌词页开启。

---

## 本地构建与验证

在 Windows 上准备 JDK 21、Python 3、Android SDK（`platforms/android-37.0`、`build-tools/37.0.0`）以及包含 `build-dependencies.json` 所列版本的 Gradle 缓存目录，在仓库根目录执行：

```powershell
python build.py --sdk <SDK目录> --gradle-cache <files-2.1目录>
python tests/run.py --sdk <SDK目录> --gradle-cache <files-2.1目录> --plugin-zip AudioEnhancer-1.2.5.zip --ampp-apk <AM-plus-plus-v1.7.3.apk>
```

`build.py` 会编译全部 Kotlin / Compose / Java 源码，执行 R8 优化压缩（`--release --min-api 26`，规则见 `proguard-rules.pro`），并打包生成 `AudioEnhancer-1.2.5.zip`（内含 `plugin.json`、`code.jar`、`assets/licenses/LICENSE` 与 `assets/licenses/THIRD_PARTY_NOTICES.md`）。

### 当前版本验证结果（v1.2.5）

- **全量本地自动化检查（共 952 项全部通过）**：
  - `MenuAndPlayerBadgeTest`：170 项（快捷/更快菜单交互、原生规格排版、扩展标识、Kifranei/AM++ 液态玻璃优先级、宿主 `LiquidButton` 与 18 参数 `drawBackdrop` 签名及黑字保护）
  - `SettingsChecks`：79 项（配置持久化、默认值、旧键向后兼容与保存提示）
  - `StreamSelectionChecks`：217 项（选轨优先级、手动切换、重载与格式识别及生命周期回滚）
  - `NativeQualityPageChecks`：57 项（原生一/二级设置页接管与跳过边界）
  - `UsbOutputChecks`：72 项（`Float PCM` 零误差对齐、小端/大端非破坏转换与写入映射）
  - `SingChecks`：251 项（人声/伴奏混音数学、多格式 PCM、VR 分块、设备探测与后端回退、模型目录与 UI 元数据、SHA-256 校验、ExoPlayer `AudioProcessor` 代理、杜比临时切立体声与音质标识避让）
  - `DolbyCapabilityChecks`：54 项（原生杜比支持/不支持、音频路由变化刷新、历史杜比配置保序留存、Sing 正交性、原生接口异常/缺失降级与原生设置/下载能力门控）
  - `HostCompatibilityChecks`：52 项（跨版本结构化 DEX 解析、`settings2` 兼容、材质策略与模块降级回归）
- **产物体积与 ABI 校验**：`AudioEnhancer-1.2.5.zip` 实测 `442,626 B`（`code.jar` `430,010 B`，`classes.dex` `888,732 B` / `856` 类），通过 AM++ `PluginStore` `validateCode` / `validateDex` 包规则校验，对 `AM-plus-plus-v1.7.3.apk` 的 DEX ABI 校验为 **`0 missing types, 0 missing methods, 0 missing fields`**。

---

## 已知限制

- 在歌曲播放中途首次开启「音质选择菜单」时，若宿主尚未上报当前歌曲的候选或实际格式，需等待下一次切歌、重播或播放状态刷新；菜单不会伪造候选。
- 在播放中途首次开启「USB 音频输出」时，当前已创建的 `AudioTrack` 需待下次播放或切歌新建音轨后才会触发建轨前逐比特混音器请求与高解析 `Float PCM` 对齐。系统接受请求仅代表首选混音器与格式匹配，整条链路是否逐比特一致取决于系统/驱动实现。
- 人声分离的模型权重与推理运行库需联网按需下载；不同设备的 NPU / GPU 驱动表现可能存在差异，不支持的硬件会自动回退至可用后端。

---

## 开源许可与致谢

- 本项目以 **GNU General Public License v3.0 (GPL-3.0)** 开源发布，详见 [LICENSE](LICENSE)。
- 实时人声分离功能移植自 [Sing for Android](https://github.com/22cms/sing-for-android)（GPL-3.0，作者 22cms），并保留所有上游及第三方依赖（MNN、ONNX Runtime、Qualcomm QNN SDK 等）的版权与许可声明，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 液态玻璃菜单样式兼容参考了 [AM++](https://github.com/Zennmn/AM-plus-plus) 与 [Kifranei 媒体插件](https://github.com/Kifranei/AM-plus-plus-media-plugin)。

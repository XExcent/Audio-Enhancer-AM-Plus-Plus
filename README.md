# Better Audio Track Locking for AM++

**更好的音轨锁定 · AM++ 插件**

为 Android 版 Apple Music 自定义音质优先级：分别设置蜂窝网络、Wi-Fi 和下载场景的选轨顺序，在歌曲提供且设备可播放的音轨中按顺序选择，并显示实际播放的音轨格式。

An AM++ plugin for Apple Music on Android with audio track locking, per-network and download quality priorities, configurable fallback, and playback format notifications.

## 功能

- **三套独立配置**：分别管理蜂窝网络流播放、Wi-Fi 流播放和下载歌曲时的音质。
- **五档音质排序**：高解析度无损、无损、高质量、高效、空间音频，使用上下箭头调整优先级。
- **自定义回退路线**：优先音质不可用时，依次尝试下一项已启用音质。
- **按需禁用音质**：关闭的项目移至列表末尾、变灰，不参与选轨；重新开启后加入启用列表末尾。
- **跟随 Wi-Fi 配置**：蜂窝和下载均可启用「与 Wi-Fi 流播放相同」，也可保留各自的独立设置。
- **确认后统一保存**：点击底部「确定」保存全部场景，并显示保存结果提示。
- **播放音轨提示**：开始播放时，通过 Toast 显示实际输入音轨的音质及可获取的采样率、位深和码率。
- **无可用音轨时停止**：在线播放无法匹配任何启用音质时，停止播放并提示；下载无法匹配时，任务失败。
- **Miuix 设置界面**：使用分组卡片，并支持浅色与深色主题。

## 适配环境

| 项目 | 当前版本信息 |
| --- | --- |
| 插件版本 | 0.4.0 |
| Apple Music for Android | 7.0.3（1626） |
| AM++ | 1.7.1 |
| 插件声明的最低 Android 版本 | Android 8.0（API 26）；实际运行还需满足宿主要求 |

当前实现针对上述 Apple Music 与 AM++ 版本进行适配，其他版本尚未确认兼容。

**验证状态：已完成编译、接口核对和模拟测试，尚未完成真机界面、真实歌曲下载及实际播放验证。**

## 安装与升级

1. 准备插件安装包 `StreamQuality-0.4.0.zip`，并传到手机。
2. 在 AM++ 插件管理中导入该 ZIP；如果已安装旧版，确认替换。
3. 启用插件，强制停止并重新打开 Apple Music。
4. 打开插件设置中的「在线音质锁定」。

仓库展示名称为 **Better Audio Track Locking for AM++**。当前 0.4.0 安装包仍使用 `StreamQuality` 文件名，插件内名称仍为「在线音质锁定」。

用于安装的 ZIP 与源码 ZIP 不同：安装包根目录包含 `plugin.json` 和 `code.jar`。请勿将源码压缩包作为插件导入。

## 使用方法

1. 选择要编辑的场景：**蜂窝网络流播放**、**Wi-Fi 流播放**或**下载**。
2. 开启希望使用的音质，关闭不希望选择的音质。
3. 用上下箭头调整顺序。列表越靠上，优先级越高。
4. 如需统一配置，在蜂窝或下载场景开启「与 Wi-Fi 流播放相同」。
5. 点击底部 **「确定」** 保存。

开启跟随 Wi-Fi 后，列表会变灰，并使用 Wi-Fi 的启用项与排序；关闭跟随后，恢复该场景自己保存的配置。

页面修改在确认前只是草稿，离开页面会丢弃未确认的修改。新设置用于后续的播放选轨和下载选轨，已经开始的数据传输继续使用原先选定的音轨。

### 示例：优先杜比全景声，没有则播放无损

按以下顺序启用三项，关闭其他项：

```text
空间音频 → 高解析度无损 → 无损
```

每次选轨先尝试可播放的 Dolby Atmos 音轨；没有则尝试高解析度无损，再尝试普通无损。如果三项都不可用，本次在线播放会停止并提示。

若希望在以上音质均不可用时继续尝试 AAC，可把「高质量」或「高效」加入回退路线。

## 音质如何匹配

以下为插件当前实现中的分类规则：

| 设置项 | 匹配条件 |
| --- | --- |
| 高解析度无损 | ALAC，采样率高于 48 kHz |
| 无损 | ALAC，采样率不高于 48 kHz |
| 高质量 | 普通 AAC，码率至少 256 kb/s |
| 高效 | 普通 AAC，已知码率低于 256 kb/s |
| 空间音频 | Dolby Atmos 的 E-AC-3 JOC 音轨 |

插件按启用顺序查找可用音轨，并在本次播放选轨结果中固定一条音轨。锁定后，带宽不足可能导致缓冲。

回退发生在选轨阶段：插件根据可用音轨选择下一档。它不会因为播放中网速变慢，就自动按回退列表切换到更低音质。

## 播放与下载说明

- **下载设置控制新下载任务保存的音轨**。更改配置不会转换已有下载文件，需要重新下载才能改变保存的版本。
- **已下载歌曲仍使用 Apple Music 的本地选轨流程**，开始播放时也可显示格式提示。
- **播放提示显示播放器的输入音轨**，不代表耳机、蓝牙或 DAC 的最终输出格式。
- **预加载下一首不会提前弹出播放提示**；切换到对应歌曲并开始播放后才提示，相同队列条目的相同格式会去重。
- **全部音质关闭等同于没有允许的音质**，会导致对应场景无法选轨。
- **只能选择实际存在且可播放的音轨**。歌曲未提供的 Hi-Res 或 Dolby Atmos 版本不会因开启选项而生成。

## 默认设置与旧版迁移

全新配置默认启用全部五档，顺序为：

```text
高解析度无损 → 无损 → 高质量 → 高效 → 空间音频
```

蜂窝与下载的「与 Wi-Fi 流播放相同」默认关闭。

升级自 0.3.0 或更早版本时，已保存的播放档位与回退设置会迁移到 Wi-Fi、蜂窝两组配置；旧版关闭的其他音质继续保持禁用。新增的下载配置使用上述默认顺序。

## 从源码构建

当前 `build.py` 使用 Windows 下的 `java.exe` 和 `javac.exe`，以下说明以 Windows 为准。

准备以下环境：

- JDK 21 或以上，确保 `javac` 已加入 PATH。
- Python 3。
- Android SDK Platform 37，对应路径为 `platforms/android-37.0/android.jar`。
- Android SDK Build Tools 37.0.0。
- 源码中的 `lib/ampp-plugin-api-v1.jar`。
- 已缓存所需 AM++ 1.7.1 构建依赖的 Gradle 缓存，具体版本见 `build-dependencies.json`。

在源码根目录运行，并将 SDK 路径替换为本机路径：

```powershell
python build.py --sdk "C:\path\to\Android\Sdk"
```

如需指定依赖缓存目录：

```powershell
python build.py --sdk "C:\path\to\Android\Sdk" --gradle-cache "C:\path\to\.gradle\caches\modules-2\files-2.1"
```

构建产物为源码根目录下的 `StreamQuality-0.4.0.zip`。

构建使用 Kotlin 2.4.10 与 Compose 编译器。脚本依赖已有的本地缓存，不会自动下载全部依赖；Miuix、Compose、Kotlin 和协程运行时由 AM++ 1.7.1 提供。

## 问题反馈

提交 Issue 时，请尽量提供：

- Apple Music、AM++ 和插件版本。
- 手机型号与 Android 版本。
- 出问题的场景：蜂窝播放、Wi-Fi 播放、下载或播放已下载歌曲。
- 已启用的音质、排列顺序，以及是否跟随 Wi-Fi。
- 复现步骤、实际提示，以及预期结果。

## 致谢与许可

感谢 AM++ 提供插件 API 与运行环境。

设置页的 `SettingsHostView.kt` 改编自 [Kifranei/AM-plus-plus-media-plugin](https://github.com/Kifranei/AM-plus-plus-media-plugin) 中的 `PluginGlassHostView.kt`；界面使用宿主提供的 Miuix 与 Compose。

源码包附有 GPL-3.0 许可证文本，许可与第三方来源说明请参阅 [LICENSE](LICENSE) 和 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

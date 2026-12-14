# AM++ 音质增强

为 Android 版 Apple Music 设置播放和下载的音质优先级，在播放器中临时切换音轨，或在歌词页单独调节人声与伴奏。

**[下载 AudioEnhancer-1.5.1.zip](https://github.com/XExcent/Audio-Enhancer-AM-Plus-Plus/releases/download/v1.5.1/AudioEnhancer-1.5.1.zip)** · [更新日志](CHANGELOG.md) · [AM++ 宿主](https://github.com/Zennmn/AM-plus-plus/releases) · [反馈问题](https://github.com/XExcent/Audio-Enhancer-AM-Plus-Plus/issues)

> **需要 AM++ 1.7.4 或支持插件 SDK v2（`2/2` 与 Native `.so`）的更新版本。** 从 1.4.0 升级可直接覆盖导入，既有音质排序与功能开关继续生效；原「USB 音频输出」已调整为「音频输出」。

## 安装与升级

1. 确认 Apple Music 中能打开 AM++ 设置。下载上方的插件 ZIP，保持压缩包完整。
2. 在 **AM++ → 插件管理** 中导入 ZIP，启用「音质增强」，按宿主提示重启 Apple Music。
3. 打开插件设置，按需启用功能。首次安装时所有功能默认关闭。

从 1.3.x 升级可直接覆盖导入，插件 ID 仍为 `com.excent.audioenhancer`。已有音质排序、音轨提示和其他保留功能的开关会继续生效。若人声分离提示运行库需要更新，请在页面内重新安装。

## 从哪里开始

| 想做什么 | 打开设置 | 操作 |
| --- | --- | --- |
| Wi-Fi 优先无损，蜂窝网络节省流量 | 音质选择增强 | 分场景选择音质，拖动排序后点「保存」 |
| 只为正在播放的歌曲切换音质 | 音质选择菜单 | 启用「点按打开完整菜单」或「长按快速切换」 |
| 跟唱、听伴奏或单独听人声 | 人声分离 | 安装运行库并下载一个模型，再点歌词页的麦克风 |
| 使用外接 USB DAC 绕过 SRC 或开启实验性逐比特输出 | 音频输出 | 启用「USB 独占直出（UAC 1.0 / 2.0）」或开启「逐比特输出（Bit-perfect · 实验性）」 |
| 切歌时查看实际音质 | 其他设置 | 开启「音轨提示」 |
| 操作翻译菜单或 Sing 滑块时保留播放面板 | 其他设置 | 开启「操作时保持播放控件显示」 |

### 设置自动选轨

在「蜂窝网络流播放」「Wi-Fi 流播放」「下载」中分别勾选可接受的音质，按优先顺序排列。蜂窝网络和下载也可以选择「沿用 Wi-Fi 设置」。

例如，将 Wi-Fi 设置为 **高解析度无损 → 无损 → 高质量**。如果歌曲没有高解析度无损音轨，插件会依次尝试无损和高质量。未勾选的档位不会参与选择。

- 每个使用中的场景至少选一个档位。没有可匹配的音轨时，在线播放可能停止，新下载可能失败。修改下载设置不会替换已下载的文件。
- 启用后，Apple Music 对应的原生音质设置会置灰。关闭此模块即可交还原生设置。
- 杜比全景声选项取决于 Apple Music 检测到的设备和输出能力。

### 临时切换当前歌曲

音质菜单可以单独启用。点按播放器中的音质标识查看候选音轨，或长按后滑到目标档位，松手切换。可另行开启「扩展音质标识」和「液态玻璃菜单」。

本次手动选择优先于自动排序。选「恢复默认音质」或切换歌曲后，播放器重新使用生效中的自动排序或 Apple Music 原生策略。刚启用菜单时，如果播放器尚未提供音轨信息，请重播或切换歌曲。

### 使用人声分离（Sing）

1. 打开「人声分离」，按提示点「下载并安装」。插件会校验上游安装包并提取必要组件，无需安装另一个应用。
2. 进入「分离模型」，选择版本并点下载。模型及额外依赖按需获取。模型推荐会参考芯片与加速偏好，实际使用的引擎可在「运行详情」中查看。
3. 引擎就绪后点歌词页的麦克风开始跟唱。长按麦克风可分别调节人声和伴奏。

开启「双向音量滑块」后，滑块居中时保留人声和伴奏，向上降低伴奏，向下降低人声。开启「允许将人声音量调至 0%」后，拖到底可静音分离出的人声。分离效果因歌曲和模型而异，伴奏中可能仍有原唱残留。

**为什么切歌后麦克风关了？** AutoMix 或交叉渐入渐出开始时，Sing 自动关闭，过渡期间麦克风暂不可用。过渡结束后，如需继续跟唱，请再次点按麦克风。Sing 播放使用立体声音轨，关闭后恢复原有音质策略。

### 其他设置与音频输出

- **音轨提示**会在切歌或切换音轨时短暂显示音质和音频规格。关闭后仍会显示设置保存反馈和播放错误。
- **操作时保持播放控件显示**会在原生或 tcrrry 翻译菜单打开、按住或拖动 Sing 滑块期间暂停自动隐藏。菜单关闭或手指松开后，从头计算原有的隐藏时间。仍可手动收起面板。
- **USB 独占直出（UAC 1.0 / 2.0）** 直接接管已授权的 USB DAC（支持 Root 及免 Root 嵌入版 AM++，Android 8.0+），绕过 Android SRC，并支持硬件 Feature Unit 音量直控；首次使用时请在「音频输出」内授予 USB 设备访问权限（若未自动弹窗可点击「USB DAC 授权与设备重检」）。
- **逐比特输出（Bit-perfect · 实验性）** 继续保留在「音频输出」内，依赖 Android 14+ 系统 HAL 开放支持，开启「USB 独占直出」后将优先由 USB 独占接管；遇到无声或音量异常时请关闭实验性选项或改用 USB 独占。

## 兼容性与反馈

插件声明的最低系统版本为 Android 8.0（API 26）。具体功能还受 AM++、Apple Music 版本、设备驱动和输出路径影响。

| 验证对象 | 验证范围 |
| --- | --- |
| Apple Music 7.0.3（1626）、7.1.0-beta（1631） | 直接读取实际 APK，核对资源和插件使用的类、字段与方法 |
| Apple Music 7.1.0-beta（1629） | 使用模拟宿主测试混淆类名及结构变化 |
| AM++ 1.7.4 独立版、嵌入版 | 核对插件引用的类型、方法和字段 |

1.5.1 本地 `build.py` 产物 `AudioEnhancer-1.5.1.zip`（`505,434` B，`code.jar` `471,956` B，`classes.dex` `966,540` B / `930` classes，`lib/arm64-v8a/libaudioenhancer_usb.so` `21,272` B，`lib/armeabi-v7a/libaudioenhancer_usb.so` `20,480` B）与 `tests/run.py` 全量 `1175` 项本地校验（`MenuAndPlayerBadgeTest` `170`、`SettingsChecks` `98`、`StreamSelectionChecks` `218`、`NativeQualityPageChecks` `57`、`UsbOutputChecks` `124`、`SingChecks` `400`、`DolbyCapabilityChecks` `54`、`HostCompatibilityChecks` `54`）已全部通过；本轮未传入 `--apk` / `--apk-1631` / `--ampp-apk` 实包参数，**尚未完成 1.5.1 实包复核与 Android 真机联测**（上表实包范围源自 1.4.0 基线验证）。反馈问题时，请附上 Apple Music 构建号、AM++ 版本、Android 版本、设备型号和复现步骤。涉及音频时请注明输出设备。涉及 Sing 时请附上模型版本和实际引擎。

## 本地构建与验证

Windows 环境需要 JDK 21、Python 3、Android SDK 的 `platforms/android-37.0`、`build-tools/37.0.0`、Android NDK（用于编译 `libaudioenhancer_usb.so`），以及包含 [固定版本依赖](build-dependencies.json) 的 Gradle 缓存。请将 `javac` 加入 PATH，并设置 `ANDROID_HOME`。

```powershell
$cache = Join-Path $HOME '.gradle/caches/modules-2/files-2.1'
python build.py --sdk $env:ANDROID_HOME --gradle-cache $cache --output-dir build/dist
python tests/run.py --sdk $env:ANDROID_HOME --gradle-cache $cache --plugin-zip build/dist/AudioEnhancer-1.5.1.zip
```

可向测试命令追加以下参数。未提供 APK 时会跳过对应的实包检查。

| 参数 | 输入文件 |
| --- | --- |
| `--apk` | Apple Music 1626 的原始 base APK |
| `--apk-1631` | Apple Music 1631 的原始 base APK |
| `--ampp-apk` | AM++ 模块 APK，可重复指定 |

插件使用 [AM++ SDK v2](https://github.com/Zennmn/AM-plus-plus/blob/v1.7.4/docs/plugin-development.md)。SDK 仅用于编译。发布包包含 ONNX Runtime 的 Java 绑定，Sing 原生运行库和模型均在使用时下载。

## 许可与致谢

本项目采用 [GPL-3.0](LICENSE)。人声分离基于 [Sing for Android](https://github.com/22cms/sing-for-android)，设置页与菜单参考了 [Kifranei 媒体插件](https://github.com/Kifranei/AM-plus-plus-media-plugin)。详见[第三方许可说明](THIRD_PARTY_NOTICES.md)。

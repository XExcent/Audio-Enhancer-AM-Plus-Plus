# 杜比全景声运行库（OpenJOC + AMDL）

1.3.0 的运行库包含两个 arm64-v8a 库。OpenJOC 0.21.1（提交 `1b5249d3fa427c788f2bda13a129cb2d3ee5512d`，C ABI 1.7，Apache-2.0）负责软件解码与渲染；取自 Kyant0/AMDL（提交 `01b373d`，GPL-3.0）的许可交换与样本解密代码经 JNI 桥编译为 `libamdl_jni.so`。运行库面向 Android API 26，包含 SADIE II D1/KU100 与 D2/KEMAR 两套 HRTF。插件 ZIP 和运行库 ZIP 分开安装。

## 包内容

`build/native/out/atmos-runtime-1-arm64-v8a.zip`：

| 条目 | 说明 |
| --- | --- |
| `arm64-v8a/libopenjoc_jni.so` | OpenJOC C API 与 JNI 薄层：E-AC-3 JOC 解码、双耳与立体声渲染 |
| `arm64-v8a/libamdl_jni.so` | AMDL 的 Widevine 许可交换、内容密钥解析与 CENC / CBCS 样本解密；流式解密：资产边到达边逐样本解密（`src/stream.rs`） |
| `manifest.json` | 两个库的提交、字节数与 SHA-256 |
| `licenses/OpenJOC/`、`licenses/AMDL/` | OpenJOC 的 LICENSE 与 THIRD_PARTY_NOTICES.md、AMDL 的 LICENSE |

## 构建与校验

准备 Rust stable 和 aarch64-linux-android 目标、NDK r28c、Python 3、JDK 21，以及上面指定提交的 OpenJOC 源码。桌面 JNI 还需要设置 JDK_HOME 和 HOST_CC（例如 MinGW GCC）。在仓库根目录运行：

```bash
python -I native/build_android.py --openjoc "$OPENJOC" --ndk "$NDK_HOME" --host --pin
```

只重新校验和打包已有的 arm64 库时，将 `--host` 换成 `--package-only`。脚本检查 ELF 架构、16 KiB 对齐、动态依赖以及 Kotlin 声明的 JNI 导出（`libopenjoc_jni.so` 12 个，`libamdl_jni.so` 17 个），随后生成运行库 ZIP。每次使用 `--pin` 更新 ZIP 大小与三个 SHA-256 后，重新执行根目录的 `build.py`，确保插件与运行库匹配。

## 流式解密

在线接管不等整条音轨下载完。`libamdl_jni.so` 里的 `src/stream.rs` 是本模块在 AMDL 的样本解析与解密之上新写的有状态解密器：按资产顺序喂入字节，解析 `moov` 取轨道号、`trex` 默认值和 `stsd` / `tenc` 保护参数，之后每收到一个完整的 `moof` 就得到其中的样本表，`mdat` 里某个样本的字节全部到达就解密并交出。样本表总在数据之前，所以分片再大也能逐样本流出，整首歌只有一个 `moof` + `mdat` 的资产同样适用。数据偏移在 `tfhd` 带 `base_data_offset` 时按它计算，否则按 `moof` 起点计算，与整轨解密的读法相同。Kotlin 侧通过 `AmdlNative` 的六个绑定使用它：`nativeOpenTrackStream`、`nativeFeedTrackStream`、`nativeFinishTrackStream`、`nativeTakeStreamPayload`、`nativeTakeStreamSizes`、`nativeReleaseTrackStream`。

它与整轨解密（`decrypt.rs`）共用同一套样本解析与解密函数，桌面回归对 64 种保护形态、8 种分片布局和 3 种分块大小逐字节比对两种解密的结果。已知边界：结尾处长度为 0 的 `mdat`（直到文件尾）要等整个文件喂完才能确定，按顺序喂入时不受影响；下载不使用 Range 请求，资产按顺序整条取回。

## 桌面回归

将以下文件保留原名复制到 `build/native/testdata/`。

- `crates/openjoc-wasm/testdata/joc.lifecycle.ec3`
- `crates/openjoc-capi/tests/fixtures/timestamps.ec3`
- `crates/openjoc-cli/tests/fixtures/container/sine-1000hz-48k-3frames.ec3`

执行 README 所列的 `python tests/run.py` 命令时追加 `--openjoc-native build/native`，会加载 host 目录下的 OpenJOC 与 AMDL 桌面桥：参考哈希、时间戳、短流和尾帧、错误恢复、取消、限幅、许可挑战、句柄安全、64 种加密形态的样本解密、流式解密与整轨解密的逐字节等价、端到端渲染，以及双库运行库的安装与损坏修复。流式接收本身（提前出样本、取消、中断、长度不符、错误密钥早退、缓存提交）由 `AtmosChecks` 对一个按块慢发的本地服务器验证，不依赖原生库。省略此选项时只执行不依赖原生库的部分。

## 本地使用

先在 AM++ 插件管理导入主插件，再进入音质增强的杜比全景声软件渲染页面，开启模块并安装运行库：在线下载，或选择「导入本地运行库 ZIP」导入 `atmos-runtime-1-arm64-v8a.zip`。之后可以试听本地 JOC 文件，或在「接管播放」卡片打开「强开杜比全景声」，由模块接管 Apple Music 的在线播放。若要启用在线下载，仓库的 `atmos-runtime-v1` Release 需已有同名且哈希一致的运行库。发布由维护者决定。

桌面验证覆盖解密、解码到 PCM、数据层请求序列以及接管逻辑中不依赖 Android 的部分。Hook 命中、静音与恢复、凭据读取、AudioTrack 跟随和实际听感均需设备验证。

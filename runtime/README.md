# 运行库

插件在线安装的运行库包放在这里，原样分发：不改名，不覆盖。

| 文件 | 用于 | 大小 | SHA-256 |
| --- | --- | --- | --- |
| `atmos-runtime-1-arm64-v8a.zip` | 杜比全景声软件渲染（插件 1.3.0 起） | 31,811,568 字节 | `cc7d9451e2d3fe1b5e8d5c6f39e00b822f70fc9a8efe5cca3d719f0f2d20dc8d` |

- 插件按仓库标签下载这里的包（地址在 `AtmosRuntimeManager.RUNTIME_URL`），核对大小与 SHA-256，不一致就拒绝安装。
- 换运行库时用新的文件名新增一个包，不要改动已有的包：旧版插件仍按原来的文件名和校验值下载。
- 新包先由 `native/build_android.py --pin` 生成并更新校验值，再复制到这里，然后重新执行根目录的 `build.py`。`tests/run.py` 带 `--openjoc-native` 运行时，会核对本目录的包与检查所用的包逐字节相同。

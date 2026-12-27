SettingsHostView.kt is adapted from PluginGlassHostView.kt in Kifranei/AM-plus-plus-media-plugin, licensed under GPL-3.0. See LICENSE.

Reference: https://github.com/Kifranei/AM-plus-plus-media-plugin

Miuix and Compose are supplied by the AM++ host.

The compile-only AM++ plugin SDK v2 JAR was built from the unmodified
[AM++ v1.7.4 plugin-api Java sources](https://github.com/Zennmn/AM-plus-plus/tree/v1.7.4/plugin-api/src/main/java/dev/amenhancer/plugin/api)
with Java 17 bytecode and Android SDK 37. The project is licensed under
[GPL-3.0](https://github.com/Zennmn/AM-plus-plus/blob/v1.7.4/LICENSE).
The SDK classes are provided by the host and excluded from the plugin ZIP.

---

### NeriPlayer USB exclusive output (GPL-3.0)

The USB-exclusive backend incorporates NeriPlayer's USB class driver, Android JNI
transport and selected playback integration code. This plugin uses these sources
under GPL-3.0; it does not rely on NeriPlayer's separate optional Native
Attribution License. Original file notices and third-party terms still apply.

- Project: https://github.com/cwuom/NeriPlayer
- Original author: cwuom / ouom; see the upstream history for individual contributors.
- Imported revision: `a739a8c97f958e9fb6c473b4031fafbd14c4222c`.
- Import locations, local changes and rebuild instructions: [NeriPlayer USB port](docs/NeriPlayer-USB-Port.md).
- License copies: [GPL-3.0](vendor/neriplayer/LICENSE) and
  [upstream Native source license notice](vendor/neriplayer/modules/native/src/main/cpp/README.md).

### libusb (LGPL-2.1-or-later)

The NeriPlayer USB backend statically links the libusb snapshot shipped in its
`modules/native/src/main/cpp/third_party/libusb/` directory. The headers report
libusb 1.0.30, nano 12037; this describes the imported source, not a claim that
the snapshot is byte-identical to the standard v1.0.30 release. Original
copyright statements remain in the vendored files. The
[LGPL-2.1 text](vendor/neriplayer/libusb-LGPL-2.1.txt) is included. Obtain
the corresponding source and rebuild materials for the exact distributed build,
including a way to replace or modify libusb and relink the native output. The
distribution imposes no extra restriction on modifying this combined work for
the recipient's own use or reverse engineering for debugging such modifications.

---

### Sing for Android (GPL-3.0)

Real-time vocal separation DSP bridges, streaming separation engine, ExoPlayer VocalsAudioProcessor
integration, ONNX/MNN/Vi-NNet inference orchestration, and device SoC classification are ported and
adapted from Sing for Android:

- Upstream repository: https://github.com/22cms/sing-for-android
- Copyright (C) 2025-2026 Sing for Android contributors
- License: GNU General Public License v3.0 (see LICENSE)
- Modifications (2026-12-09):
  - Adapted JNI bridges (`org.francasio.sing.*`) for on-demand native library loading (`SingRuntimeManager`) matching upstream v1.2 ABI.
  - Replaced Xposed/ContentProvider hooks with AM++ `PluginHooks` / `HookGroup` (`SingPipelineHooks.kt`), keeping `SVAudioRendererV2.createAudioProcessors()` non-destructive.
  - Added independent Vocal Volume and Accompaniment Volume mixing (`SingStemMixer` / `SingSeparationEngine.kt`), floating mixer overlay (`SingMixerOverlay.kt`), Miuix settings page (`SingModulePage.kt`), and temporary Dolby Atmos -> Stereo switching via `PlaybackSession` / `StreamSelection`.

---

### ONNX Runtime (MIT License)

Java API classes (`ai.onnxruntime.*`) from `com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0`
are bundled in `code.jar`; native `.so` binaries (`onnxruntime-android-qnn:1.29.0` / `onnxruntime-android:1.29.0`)
are downloaded on demand by the user from Maven Central.

- Project: https://github.com/microsoft/onnxruntime
- Copyright (c) Microsoft Corporation
- License: MIT License; full text from upstream v1.29.0 is bundled as [vendor/onnxruntime/LICENSE](vendor/onnxruntime/LICENSE).

---

### Native Libraries Downloaded On Demand (Not Bundled in Base Plugin ZIP)

When the user downloads a Sing model, the plugin downloads and verifies native binaries directly
from upstream official releases / Maven Central into the app cache directory:

1. **Alibaba MNN (`libMNN.so`)** — Apache License 2.0
   - Copyright (c) Alibaba Group Holding Limited
   - Project: https://github.com/alibaba/MNN
2. **KissFFT (statically linked inside `libsing_dsp.so`)** — BSD-3-Clause License
   - Copyright (c) Mark Borgerding
   - Project: https://github.com/mborgerding/kissfft
3. **SpeexDSP (statically linked inside `libsing_dsp.so`)** — BSD-3-Clause License
   - Copyright (c) Jean-Marc Valin / Xiph.Org Foundation
   - Project: https://github.com/xiph/speexdsp
4. **Qualcomm QNN Runtime (`com.qualcomm.qti:qnn-runtime:2.51.0`)** — [Qualcomm AI Hub Model License](https://softwarecenter.qualcomm.com/api/download/software/licenses/ai_model_hub/v1/LICENSE.pdf), as identified in the official QNN Runtime 2.51.0 Maven POM
   - NOT bundled in this plugin package. Downloaded directly by the end user from Maven Central only on supported Qualcomm Snapdragon devices when QNN HTP NPU acceleration is enabled.

---

### Model Weights Downloaded On Demand (Not Bundled in Base Plugin ZIP)

Most separation model weights come from `https://huggingface.co/Francasio/sing-android-weights-db`. The two UVR release files listed below use their original GitHub URLs. All model downloads are initiated by the user. The plugin requires an expected SHA-256 and valid size/path before installing a model. This verifies file identity, not permission to redistribute the weights:

- **UVR-MDX-NET / Kim Instrumental / UVR-VR 3-Band / UVR-MDX-NET Karaoke 1 & 2**:
  Open-source community weights from the Ultimate Vocal Remover (UVR) / MDX-Net ecosystem (MIT License).
- **UVR-MDX-NET-Voc_FT and Kim_Vocal_2** (optional external weights).
  Voc_FT is credited to the Ultimate Vocal Remover developers Anjok07 and aufr33, Kim_Vocal_2 to KimberleyJensen, and the MDX-Net architecture to Woosung Choi and kuielab.
  [Original UVR release](https://github.com/TRvlvr/model_repo/releases/tag/all_public_uvr_models) · [Model parameters](https://github.com/TRvlvr/application_data/blob/main/mdx_model_data/model_data_new.json) · [UVR project and attribution](https://github.com/Anjok07/ultimatevocalremovergui).
  The plugin downloads unchanged FP32 ONNX files from the release only when selected. The plugin ZIP contains no model weights.
- **Vi-NNet (`apple_sing` / `vi_nnet_fp32.vinet`)**:
  Third-party research model weights hosted in the upstream model catalog; not included in this repository or distribution archive. End users are responsible for complying with applicable terms in their jurisdiction.

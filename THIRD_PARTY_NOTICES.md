SettingsHostView.kt is adapted from PluginGlassHostView.kt in Kifranei/AM-plus-plus-media-plugin, licensed under GPL-3.0. See LICENSE.

Reference: https://github.com/Kifranei/AM-plus-plus-media-plugin

Miuix 0.9.4 and Compose are supplied by AM++ 1.7.1.

---

### OpenJOC 0.21.1 and SADIE II

The optional arm64-v8a runtime uses [OpenJOC](https://github.com/chyinan/OpenJOC/tree/1b5249d3fa427c788f2bda13a129cb2d3ee5512d),
Copyright chyinan and OpenJOC contributors, under Apache License 2.0.
The runtime ZIP includes the upstream LICENSE and THIRD_PARTY_NOTICES.md under licenses/OpenJOC.
The Audio Enhancer JNI adapter (`native/openjoc-jni`) and playback integration are GPL-3.0.

SADIE II D1 / KU100 measurements are Copyright University of York.
SADIE II D2 / KEMAR is Copyright 2018, University of York.
Both prepared HRIR datasets are distributed under Apache License 2.0.
Source: [University of York, SADIE II Database](https://www.york.ac.uk/sadie-project/database.html).
The runtime uses OpenJOC's prepared data without further modification.

### Kyant0/AMDL (GPL-3.0)

`native/amdl-jni` adapts the Widevine licence exchange (`drm.rs`) and the sample
decryption (`decrypt.rs`) of [Kyant0/AMDL](https://github.com/Kyant0/AMDL) at commit
`01b373d`, Copyright the AMDL authors and contributors, under GNU General Public License
version 3. The adapted files keep their SPDX and origin headers and list every change in
the file header: JNI symbols bound to `com.excent.audioenhancer.atmos.AmdlNative`, Rust
panics contained at every export, an id-keyed handle table instead of raw pointers, and a
stricter reading of the protection boxes (`tenc` version 0 and both constant-IV layouts,
`senc` consumed exactly by the IV size, a constant IV honoured for `cenc`), and
`parse_moof_mdat` taking the input limit as an argument. `src/stream.rs` is an addition of
this program: a stateful decryptor that reuses the upstream sample parsing and decryption
to decrypt an asset while it arrives. The upstream public L3 device file and the protocol
constant of `decrypt.rs` are compiled in, as in the upstream build. The complete licence text ships with the sources (`native/amdl-jni/LICENSE`)
and inside the runtime ZIP under licenses/AMDL. The resulting `libamdl_jni.so` is part of
this program under GPL-3.0.

Build tools (JDK, NDK and Rust toolchain) are supplied by the developer.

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
are bundled in `code.jar`; native `.so` binaries (`onnxruntime-android-qnn:1.29.0` / `onnxruntime-android:1.30.0`)
are downloaded on demand by the user from Maven Central.

- Project: https://github.com/microsoft/onnxruntime
- Copyright (c) Microsoft Corporation
- License: MIT License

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
4. **Qualcomm QNN Runtime (`com.qualcomm.qti:qnn-runtime:2.51.0`)** — Qualcomm Proprietary Software License
   - NOT bundled in this plugin package. Downloaded directly by the end user from Maven Central only on supported Qualcomm Snapdragon devices when QNN HTP NPU acceleration is enabled.

---

### Model Weights Downloaded On Demand (Not Bundled in Base Plugin ZIP)

Separation model weights are hosted externally at `https://huggingface.co/Francasio/sing-android-weights-db`
and are downloaded strictly on demand by the user with SHA-256 integrity verification:

- **UVR-MDX-NET / Kim Instrumental / UVR-VR 3-Band / UVR-MDX-NET Karaoke 1 & 2**:
  Open-source community weights from the Ultimate Vocal Remover (UVR) / MDX-Net ecosystem (MIT License).
- **Vi-NNet (`apple_sing` / `vi_nnet_fp32.vinet`)**:
  Third-party research model weights hosted in the upstream model catalog; not included in this repository or distribution archive. End users are responsible for complying with applicable terms in their jurisdiction.

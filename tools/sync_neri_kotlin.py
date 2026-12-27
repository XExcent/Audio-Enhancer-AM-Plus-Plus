#!/usr/bin/env python3
"""Refresh the pin's original JNI bridge, report parser, IoGate and pure output
candidate policy from a local NeriPlayer checkout. Read-only verification: --check.
The upstream package name and JVM JNI method descriptors stay unchanged.
"""
import argparse
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]
PIN = "a739a8c97f958e9fb6c473b4031fafbd14c4222c"
RUNTIME = "modules/playback/runtime/src/main/java"
MODEL = "modules/model/src/main/java"
BASE = "moe/ouom/neriplayer"
USB = BASE + "/core/player/usb"
MODELS = BASE + "/data/model/playback/usb"
POLICY = BASE + "/core/player/policy/usb"

def exact_replace(data, old, new):
    if data.count(old) != 1:
        raise ValueError(f"Expected exactly one match for {old[:90]!r}; review upstream update")
    return data.replace(old, new)

def bridge(data):
    data = exact_replace(data, "import moe.ouom.neriplayer.common.logging.NPLogger",
                         "import android.util.Log")
    data = data.replace("NPLogger.e(", "Log.e(")
    data = exact_replace(data, 'System.loadLibrary("_neri")',
                         'System.loadLibrary("audioenhancer_usb")')
    data = exact_replace(data, """        return callNativeInt(
            operation = "nativeWritePlayerPcm",
            context = { "handle=$handle offset=$offset size=$size" }
        ) {
            nativeWritePlayerPcm(
                handle = handle,
                buffer = buffer,
                offset = offset,
                size = size,
                volume = volume
            )
        }""", """        // No generic T? boxing for positive/partial writes on the real-time path.
        return try {
            nativeWritePlayerPcm(handle, buffer, offset, size, volume)
        } catch (error: Exception) {
            logNativeFailure("nativeWritePlayerPcm", "handle=$handle offset=$offset size=$size", error)
            0
        } catch (error: LinkageError) {
            logNativeFailure("nativeWritePlayerPcm", "handle=$handle offset=$offset size=$size", error)
            0
        }""")
    data = exact_replace(data, """        return callNative("nativeGetCompletedAudioFrames", context = { "handle=$handle" }) {
            nativeGetCompletedAudioFrames(handle)
        }?.coerceAtLeast(0L) ?: 0L""", """        return try {
            nativeGetCompletedAudioFrames(handle).coerceAtLeast(0L)
        } catch (error: Exception) {
            logNativeFailure("nativeGetCompletedAudioFrames", "handle=$handle", error)
            0L
        } catch (error: LinkageError) {
            logNativeFailure("nativeGetCompletedAudioFrames", "handle=$handle", error)
            0L
        }""")
    data = exact_replace(data, "    fun hasHardwareVolume(handle: Long): Boolean {", """    // Paired with the integration's native mute/volume safety patch.
    fun hardwareFloorGain(handle: Long): Float {
        if (handle == 0L || !ensureLoaded()) return 0f
        return callNative("nativeHardwareFloorGain", context = { "handle=$handle" }) {
            nativeHardwareFloorGain(handle)
        } ?: 0f
    }

    fun restoreHardwareVolume(handle: Long): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        return callNativeBoolean("nativeRestoreHardwareVolume", { "handle=$handle" }) {
            nativeRestoreHardwareVolume(handle)
        }
    }

    fun hasHardwareVolume(handle: Long): Boolean {""")
    data = exact_replace(data, "    private external fun nativeHasHardwareVolume(handle: Long): Boolean",
                         """    private external fun nativeHasHardwareVolume(handle: Long): Boolean
    private external fun nativeHardwareFloorGain(handle: Long): Float
    private external fun nativeRestoreHardwareVolume(handle: Long): Boolean""")
    data = exact_replace(data, '    private const val TAG = "NERI-UsbExclusiveNative"',
                         '    const val CLOSE_UNKNOWN = 0\n    const val CLOSE_PENDING = 1\n    const val CLOSE_CONFIRMED = 2\n    const val CLOSE_DETACHED = 3\n    const val CLOSE_FAILED = 4\n    const val CLOSE_UNSAFE = 5\n    private const val TAG = "NERI-UsbExclusiveNative"')
    data = exact_replace(data, '    fun close(handle: Long) {',
                         '    fun closeVerified(handle: Long): Int {\n        if (handle == 0L || !ensureLoaded()) return CLOSE_UNKNOWN\n        return callNative("nativeCloseVerified", context = { "handle=$handle" }) { nativeCloseVerified(handle) } ?: CLOSE_FAILED\n    }\n\n    fun closeStatus(handle: Long): Int {\n        if (handle == 0L || !ensureLoaded()) return CLOSE_UNKNOWN\n        return callNative("nativeCloseStatus", context = { "handle=$handle" }) { nativeCloseStatus(handle) } ?: CLOSE_FAILED\n    }\n\n    fun closeBarrier(): Int {\n        if (!ensureLoaded()) return CLOSE_FAILED\n        return callNative("nativeCloseBarrier") { nativeCloseBarrier() } ?: CLOSE_FAILED\n    }\n\n    fun forgetClose(handle: Long) {\n        if (handle != 0L && ensureLoaded()) callNative("nativeForgetClose") { nativeForgetClose(handle) }\n    }\n\n    fun close(handle: Long) {')
    data = exact_replace(data, '    private external fun nativeClose(handle: Long)',
                         '    private external fun nativeClose(handle: Long)\n\n    @JvmStatic private external fun nativeCloseVerified(handle: Long): Int\n    @JvmStatic private external fun nativeCloseStatus(handle: Long): Int\n    @JvmStatic private external fun nativeForgetClose(handle: Long)\n    @JvmStatic private external fun nativeCloseBarrier(): Int')
    return data

def segment(data, start, end):
    if data.count(start) != 1 or data.count(end) != 1:
        raise ValueError("Upstream format policy changed; review extraction boundaries")
    return data[data.index(start):data.index(end, data.index(start) + len(start))]

def layouts(data):
    # Drop Android Media3, device census, rate fallback and preferences. The
    # exact same order/layout algorithm is reused; the caller enforces precision.
    value = """// Generated from the NeriPlayer USB output-format resolver (GPL-3.0).
// Source pin and extraction recipe: tools/sync_neri_kotlin.py.
package moe.ouom.neriplayer.core.player.usb.sink

"""
    value += segment(data, "internal data class ResolvedUsbOutputFormat(",
                     "internal data class UsbOutputFormatResolution(")
    value += "internal object UsbExclusiveOutputFormatResolver {\n"
    value += segment(data, "    internal fun openCandidates(",
                     "    internal fun canReuseEquivalentOutput(")
    value += segment(data, "    private fun String.valueAfterDescriptionKey(",
                     "    private val nativePcmBitDepths =")
    return value + "}\n"

def main():
    arg = argparse.ArgumentParser(description=__doc__)
    arg.add_argument("upstream", type=Path)
    arg.add_argument("--check", action="store_true")
    args = arg.parse_args()
    entries = [
        (MODEL, MODELS + "/UsbExclusiveRuntimeModels.kt", None),
        (RUNTIME, USB + "/transport/UsbExclusiveNativeBridge.kt", bridge),
        (RUNTIME, USB + "/transport/UsbExclusiveRuntimeReport.kt", None),
        (RUNTIME, USB + "/transport/UsbExclusiveIoGate.kt", None),
        (RUNTIME, USB + "/sink/UsbExclusiveOutputFormatResolver.kt", layouts),
        (RUNTIME, USB + "/sink/UsbExclusiveTransportStartPolicy.kt", None),
        (RUNTIME, POLICY + "/UsbExclusiveRecoveryActionPolicy.kt", None),
        (RUNTIME, POLICY + "/UsbExclusiveSameHandleRecoveryPolicy.kt", None),
        (RUNTIME, POLICY + "/UsbExclusiveBufferResizePolicy.kt", None),
        (MODEL, BASE + "/data/model/settings/usb/UsbExclusivePreferences.kt", None),
    ]
    for module, rel, transform in entries:
        source = subprocess.check_output(
            ("git", "-C", args.upstream, "show", f"{PIN}:{module}/{rel}")
        )
        expected = transform(source.decode("utf-8")).encode("utf-8") if transform else source
        out = ROOT / "src" / rel
        if args.check:
            if not out.is_file() or out.read_bytes() != expected:
                raise SystemExit(f"Vendored file does not match pin/transform: {out}")
        else:
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_bytes(expected)
    print("NeriPlayer Kotlin/JNI pin:", PIN)

if __name__ == "__main__":
    main()

#include "usb/exclusive/usb_exclusive_session_internal.h"

#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#include "usb/control/usb_feature_unit.h"

#define LOG_TAG "NeriUsbExclusive"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace neri::usb::exclusive {
namespace {

using neri::usb::control::FeatureUnitControl;
using neri::usb::control::kFeatureUnitVolumeSelector;
using neri::usb::control::FeatureUnitVolume;

// 部分 DAC 不支持某些请求会直接 STALL，超时放短避免拖慢打开
constexpr unsigned int kFeatureUnitTimeoutMs = 300;
constexpr uint8_t kAudioControlSubclass = 0x01;
constexpr uint8_t kAudioStreamingSubclass = 0x02;
constexpr uint8_t kSetCur = 0x01;
constexpr uint8_t kUac1GetCur = 0x81;
constexpr uint8_t kUac1GetMin = 0x82;
constexpr uint8_t kUac1GetMax = 0x83;
constexpr uint8_t kUac1GetRes = 0x84;
constexpr uint8_t kUac2Cur = 0x01;
constexpr uint8_t kUac2Range = 0x02;
constexpr uint16_t kUac2RangeBytes = 14;

int audioControlInterfaceFor(const UsbExclusiveHandle* handle) {
    if (handle->device.audioControlInterface >= 0) return handle->device.audioControlInterface;
    for (const auto& claimed : handle->device.claimedAudioInterfaces) {
        if (claimed.subclass == kAudioControlSubclass) return claimed.interfaceNumber;
    }
    return -1;
}

std::vector<uint8_t> audioControlDescriptors(libusb_device_handle* devh, int interfaceNumber) {
    std::vector<uint8_t> descriptors;
    libusb_config_descriptor* config = nullptr;
    if (libusb_get_active_config_descriptor(libusb_get_device(devh), &config) != LIBUSB_SUCCESS || config == nullptr) {
        return descriptors;
    }
    for (int ifaceIndex = 0; ifaceIndex < config->bNumInterfaces && descriptors.empty(); ++ifaceIndex) {
        const libusb_interface& iface = config->interface[ifaceIndex];
        for (int altIndex = 0; altIndex < iface.num_altsetting; ++altIndex) {
            const libusb_interface_descriptor& alt = iface.altsetting[altIndex];
            if (alt.bInterfaceNumber != interfaceNumber || alt.bInterfaceClass != LIBUSB_CLASS_AUDIO ||
                alt.bInterfaceSubClass != kAudioControlSubclass || alt.extra == nullptr || alt.extra_length <= 0) {
                continue;
            }
            descriptors.assign(alt.extra, alt.extra + alt.extra_length);
            break;
        }
    }
    libusb_free_config_descriptor(config);
    return descriptors;
}

int streamingTerminalLink(UsbExclusiveHandle* handle) {
    libusb_config_descriptor* config = nullptr;
    if (libusb_get_active_config_descriptor(libusb_get_device(handle->device.devh), &config) != LIBUSB_SUCCESS || !config)
        return 0;
    int terminal = 0;
    for (int i=0; i<config->bNumInterfaces; ++i) {
        const auto& iface = config->interface[i];
        for (int j=0; j<iface.num_altsetting; ++j) {
            const auto& alt = iface.altsetting[j];
            if (alt.bInterfaceNumber != handle->device.audioStreamingInterface ||
                alt.bAlternateSetting != handle->device.alternateSetting ||
                alt.bInterfaceClass != LIBUSB_CLASS_AUDIO || alt.bInterfaceSubClass != kAudioStreamingSubclass) continue;
            for (int off=0; alt.extra && off+3<=alt.extra_length;) {
                const auto* d = alt.extra+off;
                const int n = d[0];
                if (n<3 || n>alt.extra_length-off) { terminal=0; break; }
                // AS_GENERAL bTerminalLink, UAC1/UAC2.
                if (d[1]==0x24 && d[2]==1) {
                    if (n<4 || terminal!=0) { terminal=0; break; }
                    terminal=d[3];
                }
                off+=n;
            }
        }
    }
    libusb_free_config_descriptor(config);
    return terminal;
}

int controlRequest(
    libusb_device_handle* devh,
    uint8_t direction,
    uint8_t request,
    const FeatureUnitControl& control,
    int interfaceNumber,
    uint8_t* data,
    uint16_t length
) {
    const auto value = static_cast<uint16_t>((control.selector << 8) | (control.channel & 0xFF));
    const auto index = static_cast<uint16_t>((control.unitId << 8) | (interfaceNumber & 0xFF));
    return libusb_control_transfer(
        devh,
        makeClassInterfaceRequestType(direction),
        request,
        value,
        index,
        data,
        length,
        kFeatureUnitTimeoutMs
    );
}

int setVolume(libusb_device_handle* devh, const FeatureUnitControl& control, int interfaceNumber, int16_t volume) {
    uint8_t value[2] = {};
    neri::usb::control::encodeLittleEndianInt16(volume, value);
    return controlRequest(devh, kLibusbEndpointOut, kSetCur, control, interfaceNumber, value, 2);
}

bool readVolumeRange(
    libusb_device_handle* devh,
    int interfaceNumber,
    int uacVersion,
    FeatureUnitVolume* volume
) {
    const FeatureUnitControl& control = volume->control;
    if (uacVersion == 2) {
        uint8_t range[kUac2RangeBytes] = {};
        const int rc = controlRequest(devh, kLibusbEndpointIn, kUac2Range, control, interfaceNumber, range, kUac2RangeBytes);
        return rc > 0 && neri::usb::control::decodeUac2VolumeRange(
            range,
            static_cast<size_t>(rc),
            &volume->minimum,
            &volume->maximum,
            &volume->resolution
        );
    }
    uint8_t low[2] = {};
    uint8_t high[2] = {};
    if (controlRequest(devh, kLibusbEndpointIn, kUac1GetMin, control, interfaceNumber, low, 2) != 2 ||
        controlRequest(devh, kLibusbEndpointIn, kUac1GetMax, control, interfaceNumber, high, 2) != 2) {
        return false;
    }
    volume->minimum = neri::usb::control::decodeLittleEndianInt16(low);
    volume->maximum = neri::usb::control::decodeLittleEndianInt16(high);
    // 读不到步进时保持 1/256 dB，与原先直接写目标值一致
    uint8_t step[2] = {};
    if (controlRequest(devh, kLibusbEndpointIn, kUac1GetRes, control, interfaceNumber, step, 2) == 2) {
        volume->resolution = static_cast<uint16_t>(step[0] | (step[1] << 8));
    }
    return true;
}

bool readVolume(UsbExclusiveHandle* handle, const FeatureUnitControl& control, int16_t* value) {
    const auto request = handle->device.uacVersion == 2 ? kUac2Cur : kUac1GetCur;
    uint8_t bytes[2] = {};
    if (controlRequest(handle->device.devh, kLibusbEndpointIn, request, control,
                       handle->featureUnits.interfaceNumber, bytes, 2) != 2) return false;
    *value = neri::usb::control::decodeLittleEndianInt16(bytes);
    return true;
}

bool writeVerifiedVolume(UsbExclusiveHandle* handle, const FeatureUnitControl& control, int16_t value) {
    int16_t actual = 0;
    return setVolume(handle->device.devh, control, handle->featureUnits.interfaceNumber, value) == 2 &&
        readVolume(handle, control, &actual) && actual == value;
}

void resetFeatureUnitStateLocked(UsbFeatureUnitState* state) {
    state->active = false;
    state->modified = false;
    state->restore.clear();
    state->hardwareVolume.clear();
    state->appliedFraction = -1.0f;
}

bool restoreVolumeLocked(UsbExclusiveHandle* handle) {
    UsbFeatureUnitState& state = handle->featureUnits;
    if (!state.modified) return true;
    if (handle->device.devh == nullptr || state.restore.empty()) return false;
    bool restored = true;
    for (const auto& entry : state.restore) {
        restored = writeVerifiedVolume(handle, entry.control, entry.value) && restored;
    }
    state.appliedFraction = -1.0f;
    if (restored) state.modified = false;
    else LOGW("Feature Unit volume restore incomplete; do not resume software playback");
    return restored;
}

} // namespace

// Claiming a DAC must not change gain or mute. Discover only readable volume controls.
void applyBitPerfectFeatureUnits(UsbExclusiveHandle* handle) {
    if (handle == nullptr || handle->device.devh == nullptr) return;
    UsbFeatureUnitState& state = handle->featureUnits;
    std::lock_guard<std::mutex> guard(state.lock);
    resetFeatureUnitStateLocked(&state);
    state.interfaceNumber = audioControlInterfaceFor(handle);
    if (state.interfaceNumber < 0) {
        state.status = "no_audio_control_interface";
        return;
    }
    const std::vector<uint8_t> descriptors = audioControlDescriptors(handle->device.devh, state.interfaceNumber);
    const auto controls = neri::usb::control::provenPlaybackVolumeControls(
        descriptors.data(), descriptors.size(), handle->device.uacVersion,
        streamingTerminalLink(handle), handle->device.channelCount
    );
    std::vector<FeatureUnitVolume> volumes;
    for (const auto& control : controls) {
        if (control.selector != kFeatureUnitVolumeSelector) continue;
        FeatureUnitVolume volume { control, 0, 0 };
        if (readVolumeRange(handle->device.devh, state.interfaceNumber, handle->device.uacVersion, &volume) &&
            volume.minimum <= volume.maximum && volume.minimum <= 0) volumes.push_back(volume);
    }
    state.hardwareVolume = neri::usb::control::selectHardwareVolumeControls(volumes);
    if (!state.hardwareVolume.empty() && state.hardwareVolume.front().control.channel != 0) {
        const int unit = state.hardwareVolume.front().control.unitId;
        const auto declared = std::count_if(controls.begin(), controls.end(), [unit](const auto& control) {
            return control.unitId == unit && control.selector == kFeatureUnitVolumeSelector;
        });
        if (static_cast<size_t>(declared) != state.hardwareVolume.size()) state.hardwareVolume.clear();
    }
    if (state.hardwareVolume.size() != controls.size()) state.hardwareVolume.clear();
    for (const auto& volume : state.hardwareVolume) {
        int16_t original = 0;
        if (!readVolume(handle, volume.control, &original)) {
            state.hardwareVolume.clear();
            state.restore.clear();
            break;
        }
        state.restore.push_back({ volume.control, original });
    }
    state.active = !state.hardwareVolume.empty();
    state.status = "preserved:hardware_volume=" + std::to_string(state.hardwareVolume.size());
    LOGI("feature unit defaults preserved: ac=%d uac=%d %s", state.interfaceNumber, handle->device.uacVersion, state.status.c_str());
}

// A requested level can be quieter than some channel's quietest step.
// Report the loudest of those floors; the host applies only the residual.
float hardwareFloorGain(UsbExclusiveHandle* handle) {
    UsbFeatureUnitState& state = handle->featureUnits;
    std::lock_guard<std::mutex> guard(state.lock);
    if (!state.active || state.hardwareVolume.empty()) return 0.0f;
    int16_t floor = state.hardwareVolume.front().minimum;
    for (const auto& volume : state.hardwareVolume) {
        floor = std::max(floor, volume.minimum);
    }
    return static_cast<float>(std::pow(10.0, static_cast<double>(floor) / (256.0 * 20.0)));
}

bool setHardwareVolumeFraction(UsbExclusiveHandle* handle, float fraction) {
    UsbFeatureUnitState& state = handle->featureUnits;
    std::lock_guard<std::mutex> guard(state.lock);
    if (!state.active || state.hardwareVolume.empty() || handle->device.devh == nullptr ||
        !std::isfinite(fraction)) return false;
    const float target = std::clamp(fraction, 0.0f, 1.0f);
    // Hardware steps may change while PCM is running. Never restore an
    // unknown (possibly much louder) original here, even on a partial write.
    // Suspend further output immediately and leave restoration to a stopped
    // and drained handle, or to the normal post-cancellation close path.
    const auto failMuted = [&]() {
        state.appliedFraction = -1.0f;
        handle->player.focusMuted.store(true);
        handle->player.pcmPipeline.setTargetGain(0.0f);
        return false;
    };
    for (const auto& volume : state.hardwareVolume) {
        const auto stepFor = [&](float ratio) {
            return neri::usb::control::hardwareVolumeForFraction(
                ratio, volume.minimum, volume.maximum, volume.resolution);
        };
        const int16_t value = stepFor(target);
        if (value > 0 || value == INT16_MIN) return failMuted();
        if (state.appliedFraction >= 0.0f && stepFor(state.appliedFraction) == value) {
            // Coalesce SETs, not verification. Detect drift or a stale cache.
            int16_t current = 0;
            if (!readVolume(handle, volume.control, &current) || current != value) return failMuted();
        } else {
            state.modified = true;
            if (!writeVerifiedVolume(handle, volume.control, value)) return failMuted();
        }
    }
    state.appliedFraction = target;
    return true;
}

bool restoreHardwareVolume(UsbExclusiveHandle* handle) {
    UsbFeatureUnitState& state = handle->featureUnits;
    std::lock_guard<std::mutex> guard(state.lock);
    if (handle->transfer.running.load() || handle->transfer.inFlightTransfers.load() != 0 ||
        streamResourcesPending(handle) || streamTransfersOutstanding(handle)) return false;
    return restoreVolumeLocked(handle);
}

// Re-arm may change the alternate setting. A DAC can reset its previously
// programmed hardware gain; do not submit PCM until readback matches again.
bool verifyAppliedHardwareVolume(UsbExclusiveHandle* handle) {
    UsbFeatureUnitState& state = handle->featureUnits;
    std::lock_guard<std::mutex> guard(state.lock);
    if (!state.modified) return true;
    if (state.appliedFraction < 0.0f || handle->device.devh == nullptr) return false;
    for (const auto& volume : state.hardwareVolume) {
        const int16_t expected = neri::usb::control::hardwareVolumeForFraction(
            state.appliedFraction, volume.minimum, volume.maximum, volume.resolution
        );
        int16_t actual = 0;
        if (!readVolume(handle, volume.control, &actual) || actual != expected) return false;
    }
    return true;
}

bool hasHardwareVolume(UsbExclusiveHandle* handle) {
    UsbFeatureUnitState& state = handle->featureUnits;
    std::lock_guard<std::mutex> guard(state.lock);
    return state.active && !state.hardwareVolume.empty();
}

bool releaseFeatureUnits(UsbExclusiveHandle* handle, bool restoreDevice) {
    if (handle == nullptr) return false;
    UsbFeatureUnitState& state = handle->featureUnits;
    std::lock_guard<std::mutex> guard(state.lock);
    const bool restored = !restoreDevice || restoreVolumeLocked(handle);
    resetFeatureUnitStateLocked(&state);
    return restored;
}

} // namespace neri::usb::exclusive

using neri::usb::exclusive::acquireHandle;

extern "C"
JNIEXPORT jboolean JNICALL
Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeSetHardwareVolume(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handleValue,
    jfloat fraction
) {
    static_cast<void>(env);
    const auto holder = acquireHandle(handleValue);
    if (holder == nullptr) return JNI_FALSE;
    std::lock_guard<std::mutex> apiGuard(holder->apiLock);
    if (holder->recovery.closing.load() || !holder->recovery.deviceOnline.load()) {
        return JNI_FALSE;
    }
    return neri::usb::exclusive::setHardwareVolumeFraction(holder.get(), static_cast<float>(fraction)) ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeHasHardwareVolume(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handleValue
) {
    static_cast<void>(env);
    const auto holder = acquireHandle(handleValue);
    if (holder == nullptr || holder->recovery.closing.load()) return JNI_FALSE;
    return neri::usb::exclusive::hasHardwareVolume(holder.get()) ? JNI_TRUE : JNI_FALSE;
}


extern "C"
JNIEXPORT jboolean JNICALL
Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeRestoreHardwareVolume(
    JNIEnv*, jclass, jlong handleValue
) {
    const auto holder = acquireHandle(handleValue);
    if (holder == nullptr) return JNI_FALSE;
    std::lock_guard<std::mutex> apiGuard(holder->apiLock);
    if (holder->recovery.closing.load() || !holder->recovery.deviceOnline.load()) {
        return JNI_FALSE;
    }
    return neri::usb::exclusive::restoreHardwareVolume(holder.get()) ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT jfloat JNICALL
Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeHardwareFloorGain(
    JNIEnv*, jclass, jlong handleValue
) {
    const auto holder = acquireHandle(handleValue);
    if (holder == nullptr || holder->recovery.closing.load() || !holder->recovery.deviceOnline.load()) {
        return 0.0f;
    }
    return neri::usb::exclusive::hardwareFloorGain(holder.get());
}

#pragma once

#include <stdint.h>
#include <stddef.h>

// Shared by the Android driver and the host PCM regression harness.
namespace usb_pcm {
constexpr int kEncodingPcm16 = 2;
constexpr int kEncodingPcmFloat = 4;
constexpr int kEncodingPcm24Packed = 21;
constexpr int kEncodingPcm32 = 22;

constexpr double kScaleFloatTo24 = 8388608.0;
constexpr double kScaleFloatTo32 = 2147483648.0;
constexpr double kScaleFloatTo16 = 32768.0;

inline int64_t roundPcm(double value) {
    return static_cast<int64_t>(value < 0 ? value - 0.5 : value + 0.5);
}

inline int32_t clampI32(int64_t v, int32_t lo, int32_t hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return static_cast<int32_t>(v);
}

inline int32_t readLe24(const uint8_t* p) {
    int32_t u = static_cast<int32_t>(p[0]) | (static_cast<int32_t>(p[1]) << 8) |
                (static_cast<int32_t>(static_cast<int8_t>(p[2])) * 65536);
    return u;
}

inline int16_t readLe16(const uint8_t* p) {
    return static_cast<int16_t>(static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8));
}

inline int32_t readLe32(const uint8_t* p) {
    uint32_t u = static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
                 (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
    return static_cast<int32_t>(u);
}

inline float readLeFloat(const uint8_t* p) {
    float v = 0.0f;
    __builtin_memcpy(&v, p, sizeof(float));
    return !__builtin_isfinite(v) ? 0.f : (v < -1.f ? -1.f : (v > 1.f ? 1.f : v));
}

inline void writeLe16(uint8_t* p, int16_t v) {
    uint16_t u = static_cast<uint16_t>(v);
    p[0] = static_cast<uint8_t>(u & 0xFFu);
    p[1] = static_cast<uint8_t>((u >> 8) & 0xFFu);
}

inline void writeLe24(uint8_t* p, int32_t s24) {
    uint32_t u = static_cast<uint32_t>(s24);
    p[0] = static_cast<uint8_t>(u & 0xFFu);
    p[1] = static_cast<uint8_t>((u >> 8) & 0xFFu);
    p[2] = static_cast<uint8_t>((u >> 16) & 0xFFu);
}

inline void writeLe32(uint8_t* p, int32_t s32) {
    uint32_t u = static_cast<uint32_t>(s32);
    p[0] = static_cast<uint8_t>(u & 0xFFu);
    p[1] = static_cast<uint8_t>((u >> 8) & 0xFFu);
    p[2] = static_cast<uint8_t>((u >> 16) & 0xFFu);
    p[3] = static_cast<uint8_t>((u >> 24) & 0xFFu);
}

inline bool isExactContainer(int srcEncoding, int subslotBytes) {
    return (srcEncoding == kEncodingPcm16 && subslotBytes == 2) ||
           (srcEncoding == kEncodingPcm24Packed && subslotBytes == 3) ||
           (srcEncoding == kEncodingPcm32 && subslotBytes == 4);
}

inline int srcBytesPerSample(int srcEncoding) {
    switch (srcEncoding) {
        case kEncodingPcm16: return 2;
        case kEncodingPcm24Packed: return 3;
        case kEncodingPcm32:
        case kEncodingPcmFloat: return 4;
        default: return 0;
    }
}

inline void convertChunkToTarget(
        const uint8_t* src,
        uint8_t* dst,
        size_t frames,
        int channels,
        int srcEncoding,
        int subslotBytes,
        float gain) {
    const size_t samples = frames * static_cast<size_t>(channels);
    const bool unityGain = (gain >= 0.999999f);
    if (unityGain && isExactContainer(srcEncoding, subslotBytes)) {
        __builtin_memcpy(dst, src, frames * static_cast<size_t>(channels * subslotBytes));
        return;
    }

    const int srcBps = srcBytesPerSample(srcEncoding);
    const double g = gain < 0.0f ? 0.0 : (gain > 1.0f ? 1.0 : static_cast<double>(gain));

    for (size_t i = 0; i < samples; ++i) {
        const uint8_t* sp = src + i * static_cast<size_t>(srcBps);
        uint8_t* dp = dst + i * static_cast<size_t>(subslotBytes);

        if (unityGain) {
            if (srcEncoding == kEncodingPcmFloat) {
                float f = readLeFloat(sp);
                if (subslotBytes == 4) {
                    int32_t out = clampI32(
                            roundPcm(static_cast<double>(f) * kScaleFloatTo32),
                            INT32_MIN,
                            INT32_MAX);
                    writeLe32(dp, out);
                } else if (subslotBytes == 3) {
                    int32_t out = clampI32(
                            roundPcm(static_cast<double>(f) * kScaleFloatTo24),
                            -8388608, 8388607);
                    writeLe24(dp, out);
                } else {
                    int32_t out = clampI32(
                            roundPcm(static_cast<double>(f) * kScaleFloatTo16),
                            -32768, 32767);
                    writeLe16(dp, static_cast<int16_t>(out));
                }
            } else if (srcEncoding == kEncodingPcm16) {
                int32_t s16 = readLe16(sp);
                if (subslotBytes == 3) {
                    writeLe24(dp, s16 * 256);
                } else {
                    writeLe32(dp, static_cast<int32_t>(static_cast<uint32_t>(s16) << 16));
                }
            } else if (srcEncoding == kEncodingPcm24Packed) {
                int32_t s24 = readLe24(sp);
                if (subslotBytes == 4) {
                    writeLe32(dp, static_cast<int32_t>(static_cast<uint32_t>(s24) << 8));
                } else {
                    writeLe16(dp, static_cast<int16_t>(s24 >> 8));
                }
            } else if (srcEncoding == kEncodingPcm32) {
                int32_t s32 = readLe32(sp);
                if (subslotBytes == 3) {
                    writeLe24(dp, s32 >> 8);
                } else {
                    writeLe16(dp, static_cast<int16_t>(s32 >> 16));
                }
            }
            continue;
        }

        double norm = 0.0;
        if (srcEncoding == kEncodingPcmFloat) {
            float f = readLeFloat(sp);
            norm = static_cast<double>(f);
        } else if (srcEncoding == kEncodingPcm16) {
            norm = static_cast<double>(readLe16(sp)) / 32768.0;
        } else if (srcEncoding == kEncodingPcm24Packed) {
            norm = static_cast<double>(readLe24(sp)) / 8388608.0;
        } else if (srcEncoding == kEncodingPcm32) {
            norm = static_cast<double>(readLe32(sp)) / 2147483648.0;
        }
        norm *= g;

        if (subslotBytes == 4) {
            int32_t out = clampI32(roundPcm(norm * kScaleFloatTo32),
                                   INT32_MIN,
                                   INT32_MAX);
            writeLe32(dp, out);
        } else if (subslotBytes == 3) {
            int32_t out = clampI32(roundPcm(norm * kScaleFloatTo24), -8388608, 8388607);
            writeLe24(dp, out);
        } else {
            int32_t out = clampI32(roundPcm(norm * kScaleFloatTo16), -32768, 32767);
            writeLe16(dp, static_cast<int16_t>(out));
        }
    }
}

// USB PCM samples are left justified. Apply live system gain to the packets
// (including buffered material) and zero unused low bits in wider containers.
inline void preparePacket(uint8_t* data, size_t samples, int bytes, int bits, float gain) {
    const int padding = 8 * bytes - bits;
    if (gain == 1.f && padding == 0) return;
    const uint32_t mask = ~uint32_t{0} << padding;
    for (size_t i = 0; i < samples; ++i, data += bytes) {
        int32_t v = bytes == 4 ? readLe32(data) : bytes == 3 ? readLe24(data) : readLe16(data);
        if (gain != 1.f) v = static_cast<int32_t>(roundPcm(static_cast<double>(v) * gain));
        v = static_cast<int32_t>(static_cast<uint32_t>(v) & mask);
        if (bytes == 4) writeLe32(data, v);
        else if (bytes == 3) writeLe24(data, v);
        else writeLe16(data, static_cast<int16_t>(v));
    }
}

} // namespace usb_pcm

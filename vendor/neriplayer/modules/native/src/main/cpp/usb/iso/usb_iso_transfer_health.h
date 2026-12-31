#pragma once

#include <algorithm>
#include <cstdint>
#include <limits>

namespace neri::usb {

constexpr unsigned int completedIsoPacketBytes(
    bool packetCompleted,
    unsigned int requestedLength,
    unsigned int actualLength
) {
    if (!packetCompleted || requestedLength == 0 || actualLength == 0) {
        return 0;
    }
    return std::min(requestedLength, actualLength);
}

struct IsoRealAudioSettlement {
    int64_t completedFrames = 0;
    int64_t completedPrefixFrames = 0;
    uint64_t nextOffsetBytes = 0;
    bool prefixOpen = true;

    // Transport shortfall includes bootstrap and padded silence. The playback
    // head only uses completedFrames from the real prefix below.
    int64_t wireLost = 0, leading = 0, trailing = 0, longest = 0;
    uint64_t reportedBytes = 0;
    bool anyDelivered = false;
    bool malformed = false;
};

constexpr uint64_t isoRealAudioBytesLimit(
    int64_t queuedPlayerFrames,
    int frameBytes
) {
    if (queuedPlayerFrames <= 0 || frameBytes <= 0) {
        return 0;
    }
    const uint64_t frames = static_cast<uint64_t>(queuedPlayerFrames);
    const uint64_t stride = static_cast<uint64_t>(frameBytes);
    if (frames > std::numeric_limits<uint64_t>::max() / stride) {
        return std::numeric_limits<uint64_t>::max();
    }
    return frames * stride;
}

constexpr int64_t saturatingAddFrames(int64_t current, uint64_t add) {
    const uint64_t maxI64 = static_cast<uint64_t>(std::numeric_limits<int64_t>::max());
    const uint64_t base = current > 0 ? static_cast<uint64_t>(current) : 0ULL;
    if (add >= maxI64 - base) {
        return std::numeric_limits<int64_t>::max();
    }
    return static_cast<int64_t>(base + add);
}

constexpr IsoRealAudioSettlement accumulateIsoPacketRealAudio(
    IsoRealAudioSettlement state,
    bool packetCompleted,
    unsigned int requestedBytes,
    unsigned int actualBytes,
    uint64_t realAudioBytes,
    int frameBytes
) {
    const uint64_t packetStart = state.nextOffsetBytes;
    const uint64_t requested = static_cast<uint64_t>(requestedBytes);
    state.nextOffsetBytes =
        requested > std::numeric_limits<uint64_t>::max() - packetStart
            ? std::numeric_limits<uint64_t>::max()
            : packetStart + requested;

    if (frameBytes > 0) {
        const auto stride = static_cast<unsigned>(frameBytes);
        const auto bytes = completedIsoPacketBytes(packetCompleted, requestedBytes, actualBytes);
        state.malformed |= requestedBytes % stride != 0 ||
            (packetCompleted && actualBytes % stride != 0);
        if (packetCompleted) state.reportedBytes += actualBytes;
        const auto sent = bytes / stride;
        const auto missing = requestedBytes / stride - sent;
        if (sent > 0) {
            state.anyDelivered = true;
            state.trailing = 0;
        }
        if (!state.anyDelivered) state.leading += missing;
        state.wireLost += missing;
        state.trailing += missing;
        state.longest = std::max(state.longest, state.trailing);
    } else {
        state.malformed = true;
    }

    if (!packetCompleted) {
        state.prefixOpen = false;
        return state;
    }

    const uint64_t completed = static_cast<uint64_t>(
        completedIsoPacketBytes(true, requestedBytes, actualBytes)
    );
    const bool fullPacketCompleted = completed == requested && completed > 0;
    if (frameBytes <= 0 || completed == 0 || packetStart >= realAudioBytes) {
        if (!fullPacketCompleted) {
            state.prefixOpen = false;
        }
        return state;
    }

    const uint64_t packetEnd =
        completed > std::numeric_limits<uint64_t>::max() - packetStart
            ? std::numeric_limits<uint64_t>::max()
            : packetStart + completed;
    const uint64_t realEnd = std::min(packetEnd, realAudioBytes);
    if (realEnd > packetStart) {
        const uint64_t stride = static_cast<uint64_t>(frameBytes);
        const uint64_t rem = packetStart % stride;
        const uint64_t span = realEnd - packetStart;
        if (rem == 0 || (stride - rem) <= span) {
            const uint64_t alignedStart =
                rem == 0 ? packetStart : packetStart + (stride - rem);
            const uint64_t wholeFrames = (realEnd - alignedStart) / stride;
            state.completedFrames = saturatingAddFrames(
                state.completedFrames,
                wholeFrames
            );
            if (state.prefixOpen) {
                state.completedPrefixFrames = saturatingAddFrames(
                    state.completedPrefixFrames,
                    wholeFrames
                );
            }
        }
    }
    if (!fullPacketCompleted) {
        state.prefixOpen = false;
    }
    return state;
}

// PCM adaptation of usbdac v0.2.6 loss accounting. The transport run is
// measured in missing frames across packet and URB boundaries, not callbacks.
// A frame budget refills linearly in 10 seconds. Only real music spends it.
struct IsoFrameBudget {
    static constexpr int64_t refillMs = 10000;
    static constexpr int64_t outageMs = 24; // original 3 fully lost 8 ms requests
    int64_t lost = 0, held = 0, units = 0, lastMs = 0;
    int64_t trailing = 0, runUs = 0, limit = 0;
    bool invalid = false;

    constexpr int64_t recentFrames() const {
        return units / refillMs + (units % refillMs != 0);
    }

    constexpr bool failed() const {
        return invalid || runUs >= outageMs * 1000 || units > limit * refillMs;
    }

    constexpr const char* reason() const {
        return invalid ? "invalid" : runUs >= outageMs * 1000 ? "gap" :
            units > limit * refillMs ? "budget" : "ok";
    }

    constexpr IsoFrameBudget next(const IsoRealAudioSettlement& b, int64_t queued,
                                  int rate, int64_t nowMs) const {
        if (failed()) return *this; // preserve first terminal cause while draining
        IsoFrameBudget n = *this;
        n.invalid = b.malformed || rate <= 0 || b.reportedBytes > b.nextOffsetBytes ||
            queued < b.completedFrames || queued - b.completedFrames > b.wireLost;
        if (rate <= 0 || queued < b.completedFrames) return n;
        const auto missing = queued - b.completedFrames;
        n.lost = saturatingAddFrames(lost, missing);
        n.held = saturatingAddFrames(held, std::max<int64_t>(0,b.wireLost - missing));
        n.limit = rate / 10; // 100 ms of PCM
        n.lastMs = std::max(lastMs, nowMs);
        const auto elapsed = std::min(refillMs, n.lastMs - lastMs);
        const auto remaining = std::max<int64_t>(0, units - elapsed * n.limit);
        n.units = remaining + std::min(missing, n.limit + 1) * refillMs;

        // The previous tail can join only the missing prefix of this batch.
        // Preserve a gap that crosses the limit then recovers inside one batch.
        const int64_t joined = trailing + b.leading;
        n.trailing = b.anyDelivered ? b.trailing : joined;
        const int64_t longest = std::max(joined, b.longest);
        n.runUs = longest * 1000000 / rate;
        return n;
    }
};

} // namespace neri::usb

#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <string>

// Defaults for non-AE consumers of the patched source.
#ifndef AE_USB_BATCH
#define AE_USB_BATCH 1
#endif
#ifndef AE_USB_ADPF
#define AE_USB_ADPF 0
#endif
#ifndef AE_OUT_PACKETS
#define AE_OUT_PACKETS 0
#define AE_OUT_REQUESTS 0
#endif

namespace neri::usb::exclusive {

// The same worker services feedback between OUT completions. Budget the
// successful refill work against the next service interval, without polling faster.
constexpr int64_t usbWorkTargetNs(int packets, int intervals, uint64_t feedbackNs) noexcept {
    if (packets <= 0 || intervals <= 0) return 0;
    const int64_t outNs = 1'000'000'000LL * packets / intervals;
    return feedbackNs && feedbackNs < static_cast<uint64_t>(outNs)
        ? static_cast<int64_t>(feedbackNs) : outNs;
}

// One instance per handle. Reset only between joined event-thread generations.
// The audio thread never formats strings or performs IPC to publish diagnostics.
struct UsbTransferTiming {
    std::atomic<int64_t> lastCallbackNs{0}, hintTargetNs{0};
    std::atomic<int> maxLoopUs{0}, maxCallbackUs{0}, maxSubmitUs{0};
    std::atomic<int> nice{0}, policy{-1}, priorityError{0};
    std::atomic<int> hintStatus{0}, eventTid{0};
    std::atomic<int> fatalScore{-1}, fatalStatus{-1}, fatalPackets{0}, fatalDebtUs{0};
    // Only the event thread touches this accumulator, even when a synchronous
    // libusb control transfer dispatches audio completions from another thread.
    int64_t loopAudioWorkNs = 0;

    void reset() {
        lastCallbackNs = hintTargetNs = 0;
        maxLoopUs = maxCallbackUs = maxSubmitUs = 0;
        eventTid = 0;
        nice = priorityError = hintStatus = 0;
        policy = fatalScore = fatalStatus = -1;
        fatalPackets = fatalDebtUs = 0;
        loopAudioWorkNs = 0;
    }

    static void recordMax(std::atomic<int>& peak, int64_t elapsedNs) {
        if (elapsedNs <= 0) return;
        int value = static_cast<int>(std::min<int64_t>(elapsedNs / 1000, INT32_MAX));
        int prev = peak.load(std::memory_order_relaxed);
        while (prev < value && !peak.compare_exchange_weak(prev, value, std::memory_order_relaxed)) {}
    }

    void callback(int64_t now) {
        const int64_t prev = lastCallbackNs.exchange(now, std::memory_order_relaxed);
        if (prev > 0) recordMax(maxCallbackUs, now - prev);
    }

    // First fatal callback only. Subsequent completions still settle their frames.
    void capture(int score, int status, int packets, int64_t debtUs) {
        int empty = -1;
        if (!fatalScore.compare_exchange_strong(empty, -2)) return;
        fatalStatus = status;
        fatalPackets = packets;
        fatalDebtUs = static_cast<int>(std::min<int64_t>(debtUs, INT32_MAX));
        fatalScore.store(score, std::memory_order_release);
    }

    std::string summary(int packets, int count) const {
        const int fatal = fatalScore.load(std::memory_order_acquire);
        return " aeUsb=win:" + std::to_string(packets) + "x" + std::to_string(count)
            + ",batch:" + std::to_string(AE_USB_BATCH)
            + ",adpf:" + std::to_string(AE_USB_ADPF) + "/" + std::to_string(hintStatus.load())
            + ",targetUs:" + std::to_string(hintTargetNs.load() / 1000)
            + ",nice:" + std::to_string(nice.load()) + ",policy:" + std::to_string(policy.load())
            + ",prioErr:" + std::to_string(priorityError.load())
            + ",loopUs:" + std::to_string(maxLoopUs.load())
            + ",cbUs:" + std::to_string(maxCallbackUs.load())
            + ",submitUs:" + std::to_string(maxSubmitUs.load())
            + ",fatal:" + std::to_string(fatal) + "/" + std::to_string(fatalStatus.load())
            + "/" + std::to_string(fatalPackets.load()) + "/" + std::to_string(fatalDebtUs.load());
    }
};
} // namespace neri::usb::exclusive

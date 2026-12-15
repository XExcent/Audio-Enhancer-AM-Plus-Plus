#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cmath>
#include <cstdint>
#include <limits>
#include <mutex>
#include <shared_mutex>
#include <new>

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif

#include "usb_pcm.h"

namespace {
using namespace usb_pcm;

constexpr const char* kTag = "AmppUsbUac";
constexpr int kMaxOutUrbs = 8;
constexpr int kMaxFeedbackUrbs = 2;
constexpr int kMaxPacketsPerUrb = 8;

// Feedback shares the existing I/O thread. Never sleep between OUT completions.
constexpr int64_t kFeedbackRetryMinNs = 10'000'000;
constexpr int64_t kFeedbackRetryMaxNs = 160'000'000;
constexpr int64_t kFeedbackMissingNs = 250'000'000;
// We know the OUT interval, not the IN refresh interval. A queued IN may be slow.
constexpr int64_t kFeedbackQuietNs = 5'000'000'000LL;

constexpr jint kErrDeadObject = -6;
constexpr jint kErrInvalidOp = -3;
constexpr jint kErrBadValue = -2;

struct AdpfApi {
    void* lib = nullptr;
    void* (*getManager)() = nullptr;
    void* (*createSession)(void* mgr, const int32_t* tids, size_t size, int64_t initialTargetNs) = nullptr;
    int (*reportActualWorkDuration)(void* session, int64_t actualDurationNs) = nullptr;
    void (*closeSession)(void* session) = nullptr;
    void* session = nullptr;

    void initForCurrentThread(int64_t targetNs) {
        lib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        if (!lib) return;
        getManager = reinterpret_cast<void* (*)()>(dlsym(lib, "APerformanceHint_getManager"));
        createSession = reinterpret_cast<void* (*)(void*, const int32_t*, size_t, int64_t)>(
                dlsym(lib, "APerformanceHint_createSession"));
        reportActualWorkDuration = reinterpret_cast<int (*)(void*, int64_t)>(
                dlsym(lib, "APerformanceHint_reportActualWorkDuration"));
        closeSession = reinterpret_cast<void (*)(void*)>(
                dlsym(lib, "APerformanceHint_closeSession"));
        if (!getManager || !createSession || !closeSession) return;
        void* mgr = getManager();
        if (!mgr) return;
        int32_t tid = static_cast<int32_t>(gettid());
        session = createSession(mgr, &tid, 1, targetNs);
    }

    void report(int64_t actualNs) {
        if (session && reportActualWorkDuration) {
            reportActualWorkDuration(session, actualNs);
        }
    }

    void destroy() {
        if (session && closeSession) {
            closeSession(session);
            session = nullptr;
        }
        if (lib) {
            dlclose(lib);
            lib = nullptr;
        }
    }
};

struct OutUrbSlot {
    struct usbdevfs_urb* urb = nullptr;
    uint8_t* buffer = nullptr;
    uint32_t packetRealFrames[kMaxPacketsPerUrb] = {};
    bool active = false;
};

struct FeedbackUrbSlot {
    struct usbdevfs_urb* urb = nullptr;
    uint8_t buffer[8] = {};
    bool active = false;
    int64_t retryAtNs = 0;
    int64_t retryDelayNs = kFeedbackRetryMinNs;
};

struct UsbStreamSession {
    int fd = -1;
    int outEp = 0;
    int feedbackEp = 0;
    int feedbackBytes = 0;
    int uacVersion = 2;
    int sampleRate = 48000;
    int channels = 2;
    int subslotBytes = 4;
    int outFrameBytes = 8;
    int validBits = 32;
    std::mutex writer;
    std::mutex transport;
    std::mutex clockLock;
    std::atomic<float> systemGain{0.0f};
    std::atomic<bool> quiescent{true};
    uint64_t playedBase = 0;
    int maxPacketBytes = 512;
    int bInterval = 1;
    int syncType = 0;
    int packetsPerSecond = 8000;
    int packetsPerUrb = 8;

    uint8_t* ring = nullptr;
    uint64_t ringCapacityFrames = 0;
    uint64_t ringMask = 0;
    std::atomic<uint64_t> writeFrames{0};
    std::atomic<uint64_t> readFrames{0};

    std::atomic<uint64_t> framesPlayed{0};
    std::atomic<uint64_t> lastTimestampFrames{0};
    std::atomic<int64_t> lastTimestampNanos{0};
    std::atomic<uint64_t> inFlightFrames{0};
    std::atomic<uint32_t> underrunCount{0};
    std::atomic<bool> hasAudioData{false};

    std::atomic<float> softwareGain{1.0f};
    std::atomic<double> measuredFeedbackHz{0.0};
    std::atomic<double> activeTargetHz{48000.0};
    std::atomic<int64_t> lastGoodFeedbackNs{0};
    std::atomic<int64_t> feedbackMissingSinceNs{0};

    std::atomic<bool> paused{true};
    std::atomic<bool> closing{false};
    std::atomic<bool> disconnected{false};


    pthread_mutex_t writeMutex = PTHREAD_MUTEX_INITIALIZER;
    pthread_cond_t writeCond = PTHREAD_COND_INITIALIZER;
    pthread_mutex_t lifecycleMutex = PTHREAD_MUTEX_INITIALIZER;
    pthread_cond_t stateCond = PTHREAD_COND_INITIALIZER;

    bool threadStarted = false;
    pthread_t ioThread{};

    OutUrbSlot outUrbs[kMaxOutUrbs]{};
    FeedbackUrbSlot fbUrbs[kMaxFeedbackUrbs]{};
    uint32_t frameAccum16_16 = 0;
    uint64_t framesPerPkt16_16 = 0;
    uint64_t nominalFramesPerPkt16_16 = 0;
};

int64_t monotonicNanos() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

bool feedbackFresh(const UsbStreamSession* s, int64_t nowNs) {
    const int64_t last = s->lastGoodFeedbackNs.load(std::memory_order_acquire);
    const int64_t missing = s->feedbackMissingSinceNs.load(std::memory_order_relaxed);
    return last != 0 && nowNs - last < kFeedbackQuietNs &&
           (missing == 0 || nowNs - missing < kFeedbackMissingNs);
}

// Only the I/O thread modifies packet cadence. Keep the fractional OUT phase.
void useNominalFeedbackClock(UsbStreamSession* s) {
    s->lastGoodFeedbackNs.store(0, std::memory_order_release);
    s->measuredFeedbackHz.store(0.0, std::memory_order_relaxed);
    s->framesPerPkt16_16 = s->nominalFramesPerPkt16_16;
    s->activeTargetHz.store(static_cast<double>(s->sampleRate), std::memory_order_relaxed);
}

void beginFeedback(UsbStreamSession* s) {
    useNominalFeedbackClock(s);
    s->feedbackMissingSinceNs.store(0, std::memory_order_relaxed);
    for (auto& slot : s->fbUrbs) {
        slot.retryAtNs = 0;
        slot.retryDelayNs = kFeedbackRetryMinNs;
    }
}

void decodeAndApplyFeedback(UsbStreamSession* s, const uint8_t* data, int actualLength,
                            int64_t nowNs) {
    if (actualLength != 3 && actualLength != 4) return;
    uint32_t raw3 = static_cast<uint32_t>(data[0]) |
                    (static_cast<uint32_t>(data[1]) << 8) |
                    (static_cast<uint32_t>(data[2]) << 16);
    uint32_t raw4 = raw3;
    if (actualLength >= 4) {
        raw4 |= (static_cast<uint32_t>(data[3]) << 24);
    }

    const double nominal = static_cast<double>(s->sampleRate);
    const double lo = nominal * 0.97;
    const double hi = nominal * 1.03;

    const double pps = static_cast<double>(s->packetsPerSecond);
    const double candidates[] = {
            (static_cast<double>(raw4) / 65536.0) * pps,
            (static_cast<double>(raw4) / 65536.0) * 8000.0,
            (static_cast<double>(raw4) / 65536.0) * 1000.0,
            (static_cast<double>(raw3) / 16384.0) * 1000.0,
            (static_cast<double>(raw3) / 16384.0) * pps,
            (static_cast<double>(raw4) / 16384.0) * 1000.0,
    };

    double detectedHz = 0.0;
    double bestDiff = 1e18;
    for (double cand : candidates) {
        if (cand >= lo && cand <= hi) {
            double diff = std::fabs(cand - nominal);
            if (diff < bestDiff) {
                bestDiff = diff;
                detectedHz = cand;
            }
        }
    }
    if (detectedHz <= 0.0) return;

    uint64_t target16 = static_cast<uint64_t>(llround((detectedHz * 65536.0) / pps));
    if (target16 == 0) return;
    s->measuredFeedbackHz.store(detectedHz, std::memory_order_relaxed);
    s->framesPerPkt16_16 = (s->framesPerPkt16_16 * 3ULL + target16) / 4ULL;
    s->activeTargetHz.store(
            static_cast<double>(s->framesPerPkt16_16) * pps / 65536.0,
            std::memory_order_relaxed);
    s->lastGoodFeedbackNs.store(nowNs, std::memory_order_release);
}

void discardAllActiveUrbs(UsbStreamSession* s) {
    for (int i = 0; i < kMaxOutUrbs; ++i) {
        if (s->outUrbs[i].active && s->outUrbs[i].urb) {
            ioctl(s->fd, USBDEVFS_DISCARDURB, s->outUrbs[i].urb);
        }
    }
    for (int i = 0; i < kMaxFeedbackUrbs; ++i) {
        if (s->fbUrbs[i].active && s->fbUrbs[i].urb) {
            ioctl(s->fd, USBDEVFS_DISCARDURB, s->fbUrbs[i].urb);
        }
    }
    for (int tries = 0; tries < 32; ++tries) {
        bool any = false;
        for (int i = 0; i < kMaxOutUrbs; ++i) any |= s->outUrbs[i].active;
        for (int i = 0; i < kMaxFeedbackUrbs; ++i) any |= s->fbUrbs[i].active;
        if (!any) break;

        void* reaped = nullptr;
        if (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &reaped) == 0 && reaped != nullptr) {
            auto* urb = static_cast<struct usbdevfs_urb*>(reaped);
            auto slotIdx = reinterpret_cast<uintptr_t>(urb->usercontext);
            if (urb->endpoint == static_cast<uint8_t>(s->outEp) && slotIdx < kMaxOutUrbs) {
                if (s->outUrbs[slotIdx].active) {
                    s->outUrbs[slotIdx].active = false;
                }
            } else if (slotIdx < kMaxFeedbackUrbs) {
                s->fbUrbs[slotIdx].active = false;
            }
        } else {
            if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
                for (int i = 0; i < kMaxOutUrbs; ++i) s->outUrbs[i].active = false;
                for (int i = 0; i < kMaxFeedbackUrbs; ++i) s->fbUrbs[i].active = false;
                break;
            }
            struct pollfd pfd{s->fd, POLLOUT, 0};
            poll(&pfd, 1, 5);
        }
    }
    for (const auto& slot : s->outUrbs) if (slot.active) s->disconnected.store(true);
    for (const auto& slot : s->fbUrbs) if (slot.active) s->disconnected.store(true);
    s->inFlightFrames.store(0, std::memory_order_release);
}

bool submitOutUrb(UsbStreamSession* s, int slotIdx) {
    OutUrbSlot& slot = s->outUrbs[slotIdx];
    struct usbdevfs_urb* urb = slot.urb;
    if (!urb || !slot.buffer) return false;

    const uint32_t maxFramesPkt = static_cast<uint32_t>(s->maxPacketBytes / s->outFrameBytes);
    if (maxFramesPkt == 0) return false;

    uint64_t rPos = s->readFrames.load(std::memory_order_relaxed);
    uint64_t wPos = s->writeFrames.load(std::memory_order_acquire);
    uint64_t avail = (wPos > rPos) ? (wPos - rPos) : 0;

    int offset = 0;
    uint32_t totalReal = 0;
    for (int p = 0; p < s->packetsPerUrb; ++p) {
        uint64_t acc = static_cast<uint64_t>(s->frameAccum16_16) + s->framesPerPkt16_16;
        uint32_t pktFrames = static_cast<uint32_t>(acc >> 16);
        s->frameAccum16_16 = static_cast<uint32_t>(acc & 0xFFFFULL);
        if (pktFrames > maxFramesPkt) return false;
        if (pktFrames == 0) pktFrames = 1;

        const uint32_t pktBytes = pktFrames * static_cast<uint32_t>(s->outFrameBytes);
        uint32_t copyFrames = (avail >= pktFrames) ? pktFrames : static_cast<uint32_t>(avail);

        if (copyFrames > 0) {
            uint64_t idx = (rPos & s->ringMask);
            uint64_t first = s->ringCapacityFrames - idx;
            if (copyFrames <= first) {
                memcpy(slot.buffer + offset,
                       s->ring + idx * static_cast<uint64_t>(s->outFrameBytes),
                       static_cast<size_t>(copyFrames) * static_cast<size_t>(s->outFrameBytes));
            } else {
                size_t part1 = static_cast<size_t>(first) * static_cast<size_t>(s->outFrameBytes);
                size_t part2 = static_cast<size_t>(copyFrames - first) * static_cast<size_t>(s->outFrameBytes);
                memcpy(slot.buffer + offset,
                       s->ring + idx * static_cast<uint64_t>(s->outFrameBytes),
                       part1);
                memcpy(slot.buffer + offset + part1, s->ring, part2);
            }
            preparePacket(slot.buffer + offset, copyFrames * s->channels,
                          s->subslotBytes, s->validBits, s->systemGain.load(std::memory_order_relaxed));
            rPos += copyFrames;
            avail -= copyFrames;
        }
        if (copyFrames < pktFrames) {
            uint32_t padBytes = (pktFrames - copyFrames) * static_cast<uint32_t>(s->outFrameBytes);
            memset(slot.buffer + offset + static_cast<size_t>(copyFrames) * static_cast<size_t>(s->outFrameBytes),
                   0,
                   padBytes);
            if (s->hasAudioData.load(std::memory_order_acquire) &&
                !s->paused.load(std::memory_order_acquire)) {
                s->underrunCount.fetch_add(1, std::memory_order_relaxed);
            }
        }
        slot.packetRealFrames[p] = copyFrames;
        totalReal += copyFrames;

        urb->iso_frame_desc[p].length = pktBytes;
        urb->iso_frame_desc[p].actual_length = 0;
        urb->iso_frame_desc[p].status = 0;
        offset += static_cast<int>(pktBytes);
    }

    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = static_cast<uint8_t>(s->outEp);
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->status = 0;
    urb->buffer = slot.buffer;
    urb->buffer_length = offset;
    urb->actual_length = 0;
    urb->number_of_packets = s->packetsPerUrb;
    urb->usercontext = reinterpret_cast<void*>(static_cast<uintptr_t>(slotIdx));

    if (ioctl(s->fd, USBDEVFS_SUBMITURB, urb) < 0) {
        if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF || errno == EPIPE) {
            s->disconnected.store(true, std::memory_order_release);
        }
        return false;
    }
    if (rPos != s->readFrames.load(std::memory_order_relaxed)) {
        s->readFrames.store(rPos, std::memory_order_release);
        pthread_mutex_lock(&s->writeMutex);
        pthread_cond_signal(&s->writeCond);
        pthread_mutex_unlock(&s->writeMutex);
    }

    slot.active = true;
    s->inFlightFrames.fetch_add(totalReal, std::memory_order_relaxed);
    return true;
}

enum class FeedbackSubmit { Skipped, Submitted, Retry, Fatal };

bool feedbackEnabled(const UsbStreamSession* s) {
    return s->feedbackEp != 0 && s->syncType == 1 &&
           !s->paused.load(std::memory_order_acquire) &&
           !s->closing.load(std::memory_order_acquire) &&
           !s->disconnected.load(std::memory_order_acquire);
}

FeedbackSubmit submitFeedbackUrb(UsbStreamSession* s, int slotIdx, int64_t nowNs) {
    FeedbackUrbSlot& slot = s->fbUrbs[slotIdx];
    if (slot.active || nowNs < slot.retryAtNs || !feedbackEnabled(s)) return FeedbackSubmit::Skipped;
    struct usbdevfs_urb* urb = slot.urb;
    if (!urb) {
        s->disconnected.store(true, std::memory_order_release);
        return FeedbackSubmit::Fatal;
    }

    const int len = s->feedbackBytes >= 4 ? 4 : 3;
    memset(slot.buffer, 0, sizeof(slot.buffer));
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = static_cast<uint8_t>(s->feedbackEp);
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->status = 0;
    urb->buffer = slot.buffer;
    urb->buffer_length = len;
    urb->error_count = 0;
    urb->actual_length = 0;
    urb->number_of_packets = 1;
    urb->usercontext = reinterpret_cast<void*>(static_cast<uintptr_t>(slotIdx));
    urb->iso_frame_desc[0].length = static_cast<unsigned int>(len);
    urb->iso_frame_desc[0].actual_length = 0;
    urb->iso_frame_desc[0].status = 0;

    if (ioctl(s->fd, USBDEVFS_SUBMITURB, urb) < 0) {
        if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
            s->disconnected.store(true, std::memory_order_release);
            return FeedbackSubmit::Fatal;
        }
        // Failed SUBMITURB cannot produce a completion. Rearm from the normal poll
        // loop even if both IN slots failed; repeated errors have bounded cost.
        slot.retryAtNs = nowNs + slot.retryDelayNs;
        if (slot.retryDelayNs < kFeedbackRetryMaxNs) slot.retryDelayNs *= 2;
        return FeedbackSubmit::Retry;
    }
    slot.active = true;
    slot.retryAtNs = 0;
    slot.retryDelayNs = kFeedbackRetryMinNs;
    return FeedbackSubmit::Submitted;
}

// False means the existing disconnect/teardown path must run. Transient IN
// failure never blocks or tears down a healthy OUT stream.
bool serviceFeedback(UsbStreamSession* s, int64_t nowNs) {
    if (!feedbackEnabled(s)) return !s->disconnected.load(std::memory_order_acquire);
    if (s->lastGoodFeedbackNs.load(std::memory_order_relaxed) && !feedbackFresh(s, nowNs)) {
        useNominalFeedbackClock(s);
    }
    bool queued = false;
    for (int i = 0; i < kMaxFeedbackUrbs; ++i) {
        auto& slot = s->fbUrbs[i];
        if (!slot.active && nowNs >= slot.retryAtNs &&
            submitFeedbackUrb(s, i, nowNs) == FeedbackSubmit::Fatal) return false;
        queued |= slot.active;
    }
    const int64_t missing = s->feedbackMissingSinceNs.load(std::memory_order_relaxed);
    if (queued && missing) s->feedbackMissingSinceNs.store(0, std::memory_order_relaxed);
    if (!queued && !missing) s->feedbackMissingSinceNs.store(nowNs, std::memory_order_relaxed);
    return true;
}

bool completeFeedback(UsbStreamSession* s, int slotIdx, int64_t nowNs) {
    auto& slot = s->fbUrbs[slotIdx];
    auto* urb = slot.urb;
    slot.active = false; // REAP returned ownership to us.
    if (!feedbackEnabled(s)) return !s->disconnected.load(std::memory_order_acquire);
    if (urb->status == 0 && urb->error_count == 0 && urb->number_of_packets == 1 &&
        urb->iso_frame_desc[0].status == 0) {
        decodeAndApplyFeedback(s, slot.buffer,
                               static_cast<int>(urb->iso_frame_desc[0].actual_length), nowNs);
    }
    return serviceFeedback(s, nowNs);
}

void* ioThreadLoop(void* arg) {
    auto* s = static_cast<UsbStreamSession*>(arg);
    setpriority(PRIO_PROCESS, 0, -19);
    struct sched_param sp{};
    sp.sched_priority = 2;
    pthread_setschedparam(pthread_self(), SCHED_FIFO, &sp);

    const int64_t urbDurationNs =
            (static_cast<int64_t>(s->packetsPerUrb) * 1000000000LL) /
            (s->packetsPerSecond > 1 ? s->packetsPerSecond : 1);
    AdpfApi adpf;
    adpf.initForCurrentThread(urbDurationNs);
    int64_t lastAdpfReportNs = 0;

    while (!s->closing.load(std::memory_order_acquire) &&
           !s->disconnected.load(std::memory_order_acquire)) {
        pthread_mutex_lock(&s->lifecycleMutex);
        while (s->paused.load() && !s->closing.load() && !s->disconnected.load()) {
            s->quiescent.store(true);
            pthread_cond_broadcast(&s->stateCond);
            pthread_cond_wait(&s->stateCond, &s->lifecycleMutex);
        }
        s->quiescent.store(false);
        pthread_mutex_unlock(&s->lifecycleMutex);
        if (s->closing.load() || s->disconnected.load()) break;
        s->frameAccum16_16 = 0;
        beginFeedback(s);
        bool submitOk = serviceFeedback(s, monotonicNanos());
        for (int i = 0; i < kMaxOutUrbs && submitOk; ++i) {
            if (!submitOutUrb(s, i)) submitOk = false;
        }
        if (!submitOk) {
            discardAllActiveUrbs(s);
            s->disconnected.store(true, std::memory_order_release);
            s->paused.store(true, std::memory_order_release);
            pthread_mutex_lock(&s->writeMutex);
            pthread_cond_broadcast(&s->writeCond);
            pthread_mutex_unlock(&s->writeMutex);
            break;
        }

        int64_t lastOutput = monotonicNanos();
        while (!s->closing.load(std::memory_order_acquire) &&
               (!s->paused.load() || s->inFlightFrames.load() != 0) &&
               !s->disconnected.load(std::memory_order_acquire)) {
            struct pollfd pfd{s->fd, POLLOUT, 0};
            int pr = poll(&pfd, 1, 20);
            if (monotonicNanos() - lastOutput > 500000000LL) {
                s->disconnected.store(true);
                break;
            }
            if (pr < 0) {
                if (errno == EINTR) continue;
                s->disconnected.store(true, std::memory_order_release);
                break;
            }
            if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
                s->disconnected.store(true, std::memory_order_release);
                break;
            }

            int64_t workStart = monotonicNanos();
            if (!serviceFeedback(s, workStart)) break;
            for (;;) {
                void* reaped = nullptr;
                if (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
                    if (errno == EAGAIN) break;
                    if (errno == EINTR) continue;
                    s->disconnected.store(true, std::memory_order_release);
                    break;
                }
                if (!reaped) break;
                auto* urb = static_cast<struct usbdevfs_urb*>(reaped);
                auto slotIdx = reinterpret_cast<uintptr_t>(urb->usercontext);

                if (urb->endpoint == static_cast<uint8_t>(s->outEp) && slotIdx < kMaxOutUrbs) {
                    lastOutput = monotonicNanos();
                    OutUrbSlot& slot = s->outUrbs[slotIdx];
                    slot.active = false;
                    uint32_t urbReal = 0;
                    bool complete = urb->status == 0 && urb->error_count == 0;
                    for (int p = 0; p < urb->number_of_packets && p < kMaxPacketsPerUrb; ++p) {
                        const auto& desc = urb->iso_frame_desc[p];
                        if (desc.status != 0 || desc.actual_length != desc.length) complete = false;
                        urbReal += slot.packetRealFrames[p];
                    }
                    uint64_t prevFlight = s->inFlightFrames.load(std::memory_order_relaxed);
                    s->inFlightFrames.store(prevFlight >= urbReal ? (prevFlight - urbReal) : 0,
                                            std::memory_order_relaxed);
                    if (!complete) {
                        s->disconnected.store(true);
                        break;
                    }
                    if (urbReal > 0) {
                        std::lock_guard<std::mutex> clock(s->clockLock);
                        uint64_t played = s->framesPlayed.fetch_add(urbReal, std::memory_order_release) + urbReal;
                        s->lastTimestampFrames.store(played, std::memory_order_relaxed);
                        s->lastTimestampNanos.store(monotonicNanos(), std::memory_order_release);
                    }
                    if (!s->closing.load(std::memory_order_acquire) &&
                        !s->paused.load(std::memory_order_acquire)) {
                        if (!submitOutUrb(s, static_cast<int>(slotIdx))) {
                            s->disconnected.store(true);
                            break;
                        }
                    }
                } else if (s->feedbackEp != 0 &&
                           urb->endpoint == static_cast<uint8_t>(s->feedbackEp) &&
                           slotIdx < kMaxFeedbackUrbs) {
                    if (!completeFeedback(s, static_cast<int>(slotIdx), monotonicNanos())) break;
                }
            }
            int64_t workEnd = monotonicNanos();
            if (workEnd - lastAdpfReportNs >= 100000000LL) {
                adpf.report(workEnd - workStart);
                lastAdpfReportNs = workEnd;
            }
        }
        discardAllActiveUrbs(s);
        if (s->disconnected.load(std::memory_order_acquire)) {
            pthread_mutex_lock(&s->writeMutex);
            pthread_cond_broadcast(&s->writeCond);
            pthread_mutex_unlock(&s->writeMutex);
        }
    }

    pthread_mutex_lock(&s->lifecycleMutex);
    s->quiescent.store(true);
    pthread_cond_broadcast(&s->stateCond);
    pthread_mutex_unlock(&s->lifecycleMutex);
    adpf.destroy();
    return nullptr;
}

uint64_t nextPowerOfTwo(uint64_t v) {
    uint64_t p = 1;
    while (p < v && p < (1ULL << 30)) p <<= 1;
    return p;
}

jint writePcmInternal(
        UsbStreamSession* s,
        const uint8_t* srcBytes,
        jint byteLen,
        jint srcEncoding,
        jboolean blocking) {
    if (!s || s->closing.load(std::memory_order_acquire)) return kErrInvalidOp;
    if (s->disconnected.load(std::memory_order_acquire)) return kErrDeadObject;
    if (byteLen <= 0 || !srcBytes) return 0;

    std::unique_lock<std::mutex> writeLock(s->writer, std::defer_lock);
    if (blocking) writeLock.lock();
    else if (!writeLock.try_lock()) return 0;
    const int srcBps = srcBytesPerSample(srcEncoding);
    if (srcBps <= 0) return kErrBadValue;
    const int srcFrameBytes = srcBps * s->channels;
    const uint64_t reqFrames = static_cast<uint64_t>(byteLen / srcFrameBytes);
    if (reqFrames == 0) return kErrBadValue;

    uint64_t writtenFrames = 0;
    const float gain = s->softwareGain.load(std::memory_order_relaxed);

    while (writtenFrames < reqFrames) {
        if (s->closing.load(std::memory_order_acquire)) break;
        if (s->disconnected.load(std::memory_order_acquire)) {
            return writtenFrames > 0
                    ? static_cast<jint>(writtenFrames * static_cast<uint64_t>(srcFrameBytes))
                    : kErrDeadObject;
        }

        uint64_t rPos = s->readFrames.load(std::memory_order_acquire);
        uint64_t wPos = s->writeFrames.load(std::memory_order_relaxed);
        uint64_t freeFrames = (wPos >= rPos && s->ringCapacityFrames > (wPos - rPos))
                ? (s->ringCapacityFrames - (wPos - rPos))
                : 0;

        if (freeFrames == 0) {
            if (!blocking || s->paused.load(std::memory_order_acquire)) break;
            struct timespec ts{};
            clock_gettime(CLOCK_REALTIME, &ts);
            ts.tv_nsec += 50000000L;
            if (ts.tv_nsec >= 1000000000L) {
                ts.tv_sec += 1;
                ts.tv_nsec -= 1000000000L;
            }
            pthread_mutex_lock(&s->writeMutex);
            rPos = s->readFrames.load(std::memory_order_acquire);
            wPos = s->writeFrames.load(std::memory_order_relaxed);
            if (s->ringCapacityFrames <= (wPos - rPos) &&
                !s->closing.load(std::memory_order_acquire) &&
                !s->paused.load(std::memory_order_acquire) &&
                !s->disconnected.load(std::memory_order_acquire)) {
                pthread_cond_timedwait(&s->writeCond, &s->writeMutex, &ts);
            }
            pthread_mutex_unlock(&s->writeMutex);
            continue;
        }

        uint64_t todo = reqFrames - writtenFrames;
        if (todo > freeFrames) todo = freeFrames;

        uint64_t idx = wPos & s->ringMask;
        uint64_t first = s->ringCapacityFrames - idx;
        if (todo <= first) {
            convertChunkToTarget(
                    srcBytes + writtenFrames * static_cast<uint64_t>(srcFrameBytes),
                    s->ring + idx * static_cast<uint64_t>(s->outFrameBytes),
                    static_cast<size_t>(todo),
                    s->channels,
                    srcEncoding,
                    s->subslotBytes,
                    gain);
        } else {
            convertChunkToTarget(
                    srcBytes + writtenFrames * static_cast<uint64_t>(srcFrameBytes),
                    s->ring + idx * static_cast<uint64_t>(s->outFrameBytes),
                    static_cast<size_t>(first),
                    s->channels,
                    srcEncoding,
                    s->subslotBytes,
                    gain);
            convertChunkToTarget(
                    srcBytes + (writtenFrames + first) * static_cast<uint64_t>(srcFrameBytes),
                    s->ring,
                    static_cast<size_t>(todo - first),
                    s->channels,
                    srcEncoding,
                    s->subslotBytes,
                    gain);
        }

        s->writeFrames.store(wPos + todo, std::memory_order_release);
        s->hasAudioData.store(true, std::memory_order_release);
        writtenFrames += todo;

        if (!blocking) break;
    }

    return static_cast<jint>(writtenFrames * static_cast<uint64_t>(srcFrameBytes));
}

void destroySession(UsbStreamSession* s) {
    if (!s) return;
    s->closing.store(true, std::memory_order_release);

    pthread_mutex_lock(&s->lifecycleMutex);
    pthread_cond_broadcast(&s->stateCond);
    pthread_mutex_unlock(&s->lifecycleMutex);

    pthread_mutex_lock(&s->writeMutex);
    pthread_cond_broadcast(&s->writeCond);
    pthread_mutex_unlock(&s->writeMutex);

    if (s->threadStarted) {
        pthread_join(s->ioThread, nullptr);
        s->threadStarted = false;
    }
    for (int i = 0; i < kMaxOutUrbs; ++i) {
        free(s->outUrbs[i].urb);
        free(s->outUrbs[i].buffer);
    }
    for (int i = 0; i < kMaxFeedbackUrbs; ++i) {
        free(s->fbUrbs[i].urb);
    }
    free(s->ring);
    pthread_mutex_destroy(&s->writeMutex);
    pthread_cond_destroy(&s->writeCond);
    pthread_mutex_destroy(&s->lifecycleMutex);
    pthread_cond_destroy(&s->stateCond);
    delete s;
}

// Never expose pointers as handles. A close wakes pending operations, then
// waits for every in-flight JNI call before joining the USB worker.
std::shared_mutex sessions;
UsbStreamSession* current = nullptr;
jlong generation = 0;

struct SessionRef {
    std::shared_lock<std::shared_mutex> lock{sessions};
    UsbStreamSession* ptr;
    explicit SessionRef(jlong id) : ptr(id == generation ? current : nullptr) {}
};

void setPaused(UsbStreamSession* s, bool paused) {
    pthread_mutex_lock(&s->lifecycleMutex);
    s->paused.store(paused);
    pthread_cond_broadcast(&s->stateCond);
    pthread_mutex_unlock(&s->lifecycleMutex);
    pthread_mutex_lock(&s->writeMutex);
    pthread_cond_broadcast(&s->writeCond);
    pthread_mutex_unlock(&s->writeMutex);
}

void resetStream(UsbStreamSession* s, bool drain) {
    std::lock_guard<std::mutex> command(s->transport);
    const bool resume = !s->paused.load() && !drain;
    if (!drain) setPaused(s, true);
    std::lock_guard<std::mutex> writer(s->writer);
    const uint64_t end = s->writeFrames.load();
    if (drain && !s->paused.load()) {
        const int64_t deadline = monotonicNanos() + 300000000LL +
                static_cast<int64_t>(s->ringCapacityFrames) * 1000000000LL / s->sampleRate;
        while (s->framesPlayed.load() + s->playedBase < end && !s->closing.load() &&
               !s->disconnected.load() && monotonicNanos() < deadline) usleep(1000);
    }
    setPaused(s, true);
    pthread_mutex_lock(&s->lifecycleMutex);
    while (!s->quiescent.load() && !s->closing.load() && !s->disconnected.load()) {
        pthread_cond_wait(&s->stateCond, &s->lifecycleMutex);
    }
    pthread_mutex_unlock(&s->lifecycleMutex);
    if (s->closing.load() || s->disconnected.load()) return;
    s->readFrames.store(end);
    std::lock_guard<std::mutex> clock(s->clockLock);
    s->playedBase = end;
    s->framesPlayed.store(0);
    s->lastTimestampFrames.store(0);
    s->lastTimestampNanos.store(0);
    s->hasAudioData.store(false);
    if (resume) setPaused(s, false);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeOpen(
        JNIEnv*, jclass,
        jint fd, jint outEp, jint feedbackEp, jint feedbackBytes,
        jint uacVersion, jint sampleRate, jint channels, jint subslotBytes,
        jint validBits, jint maxPacketSize, jint bInterval, jint syncType,
        jint ringFramesHint) {
    if (fd < 0 || sampleRate <= 0 || channels <= 0 || channels > 8 ||
        (subslotBytes != 2 && subslotBytes != 3 && subslotBytes != 4) ||
        validBits < 16 || validBits > subslotBytes * 8 || maxPacketSize <= 0) {
        return 0;
    }

    std::unique_lock<std::shared_mutex> lock(sessions);
    if (current) return 0;
    auto* s = new (std::nothrow) UsbStreamSession();
    if (!s) return 0;
    s->validBits = validBits;
    s->fd = fd;
    s->outEp = outEp;
    s->feedbackEp = feedbackEp;
    s->feedbackBytes = feedbackBytes;
    s->uacVersion = uacVersion;
    s->sampleRate = sampleRate;
    s->channels = channels;
    s->subslotBytes = subslotBytes;
    s->outFrameBytes = channels * subslotBytes;
    s->maxPacketBytes = maxPacketSize;
    s->bInterval = bInterval;
    s->syncType = syncType;

    int detectedSpeed = ioctl(fd, USBDEVFS_GET_SPEED, nullptr);
    // A UAC version is not a bus speed. Guessing wrong changes packet cadence by 8x.
    if (detectedSpeed < 2) {
        destroySession(s);
        return 0;
    }
    bool hs = detectedSpeed >= 3;
    int interval = bInterval < 1 ? 1 : bInterval;
    if (hs) {
        int shift = interval - 1;
        if (shift > 6) shift = 6;
        s->packetsPerSecond = 8000 >> shift;
    } else {
        int shift = interval - 1;
        if (shift > 4) shift = 4;
        s->packetsPerSecond = 1000 >> shift;
    }
    if (s->packetsPerSecond < 125) s->packetsPerSecond = 125;

    if (maxPacketSize / s->outFrameBytes <
            (sampleRate + s->packetsPerSecond - 1) / s->packetsPerSecond) {
        destroySession(s);
        return 0;
    }
    if (s->packetsPerSecond >= 4000) {
        s->packetsPerUrb = 8;
    } else if (s->packetsPerSecond >= 2000) {
        s->packetsPerUrb = 4;
    } else {
        s->packetsPerUrb = 2;
    }
    if (s->packetsPerUrb > kMaxPacketsPerUrb) s->packetsPerUrb = kMaxPacketsPerUrb;

    s->nominalFramesPerPkt16_16 =
            (static_cast<uint64_t>(sampleRate) << 16) / static_cast<uint64_t>(s->packetsPerSecond);
    if (s->nominalFramesPerPkt16_16 == 0) s->nominalFramesPerPkt16_16 = 65536ULL;
    s->framesPerPkt16_16 = s->nominalFramesPerPkt16_16;
    s->activeTargetHz.store(static_cast<double>(sampleRate), std::memory_order_relaxed);
    s->measuredFeedbackHz.store(0.0, std::memory_order_relaxed);

    uint64_t minFrames = static_cast<uint64_t>(ringFramesHint > 1024 ? ringFramesHint : (sampleRate / 4));
    s->ringCapacityFrames = nextPowerOfTwo(minFrames);
    s->ringMask = s->ringCapacityFrames - 1;
    s->ring = static_cast<uint8_t*>(
            calloc(static_cast<size_t>(s->ringCapacityFrames), static_cast<size_t>(s->outFrameBytes)));
    if (!s->ring) {
        destroySession(s);
        return 0;
    }

    const size_t urbSize = sizeof(struct usbdevfs_urb) +
                           static_cast<size_t>(s->packetsPerUrb) * sizeof(struct usbdevfs_iso_packet_desc);
    const size_t urbBufBytes = static_cast<size_t>(s->packetsPerUrb) * static_cast<size_t>(maxPacketSize);
    for (int i = 0; i < kMaxOutUrbs; ++i) {
        s->outUrbs[i].urb = static_cast<struct usbdevfs_urb*>(calloc(1, urbSize));
        s->outUrbs[i].buffer = static_cast<uint8_t*>(calloc(1, urbBufBytes));
        if (!s->outUrbs[i].urb || !s->outUrbs[i].buffer) {
            destroySession(s);
            return 0;
        }
    }
    if (feedbackEp != 0 && syncType == 1) {
        const size_t fbSize = sizeof(struct usbdevfs_urb) + sizeof(struct usbdevfs_iso_packet_desc);
        for (int i = 0; i < kMaxFeedbackUrbs; ++i) {
            s->fbUrbs[i].urb = static_cast<struct usbdevfs_urb*>(calloc(1, fbSize));
            if (!s->fbUrbs[i].urb) {
                destroySession(s);
                return 0;
            }
        }
    }

    s->softwareGain.store(1.0f, std::memory_order_release);
    s->paused.store(true, std::memory_order_release);
    s->lastTimestampNanos.store(monotonicNanos(), std::memory_order_release);

    if (pthread_create(&s->ioThread, nullptr, ioThreadLoop, s) != 0) {
        destroySession(s);
        return 0;
    }
    s->threadStarted = true;
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Opened UAC%d stream rate=%d ch=%d bits=%d pps=%d pkt=%d maxPkt=%d sync=%d hs=%d",
                        uacVersion, sampleRate, channels, subslotBytes * 8,
                        s->packetsPerSecond, s->packetsPerUrb, maxPacketSize, syncType, hs ? 1 : 0);
    current = s;
    return ++generation;
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeStart(JNIEnv*, jclass, jlong handle) {
    SessionRef ref(handle);
    UsbStreamSession* s = ref.ptr;
    if (!s || s->closing.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> command(s->transport);
    setPaused(s, false);
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativePause(JNIEnv*, jclass, jlong handle) {
    SessionRef ref(handle);
    if (!ref.ptr) return;
    std::lock_guard<std::mutex> command(ref.ptr->transport);
    setPaused(ref.ptr, true);
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeStop(JNIEnv*, jclass, jlong handle) {
    SessionRef ref(handle);
    if (ref.ptr) resetStream(ref.ptr, true);
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeFlush(JNIEnv*, jclass, jlong handle) {
    SessionRef ref(handle);
    if (ref.ptr) resetStream(ref.ptr, false);
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeClose(JNIEnv*, jclass, jlong handle) {
    {
        SessionRef ref(handle);
        if (!ref.ptr || ref.ptr->closing.exchange(true)) return;
        setPaused(ref.ptr, true);
    }
    std::unique_lock<std::shared_mutex> lock(sessions);
    destroySession(current);
    current = nullptr;
}

JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeWriteDirect(
        JNIEnv* env, jclass, jlong handle,
        jobject buffer, jint offset, jint length, jint srcEncoding, jboolean blocking) {
    SessionRef ref(handle);
    UsbStreamSession* s = ref.ptr;
    if (!s || !buffer || offset < 0 || length < 0) return kErrBadValue;
    auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    jlong cap = env->GetDirectBufferCapacity(buffer);
    if (!base || cap < static_cast<jlong>(offset) + static_cast<jlong>(length)) return kErrBadValue;
    return writePcmInternal(s, base + offset, length, srcEncoding, blocking);
}

JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeWriteArray(
        JNIEnv* env, jclass, jlong handle,
        jbyteArray array, jint offset, jint length, jint srcEncoding, jboolean blocking) {
    SessionRef ref(handle);
    UsbStreamSession* s = ref.ptr;
    if (!s || !array || offset < 0 || length < 0) return kErrBadValue;
    jsize arrLen = env->GetArrayLength(array);
    if (length > arrLen - offset) return kErrBadValue;
    if (length == 0) return 0;

    auto* tmp = static_cast<uint8_t*>(malloc(static_cast<size_t>(length)));
    if (!tmp) return kErrInvalidOp;
    env->GetByteArrayRegion(array, offset, length, reinterpret_cast<jbyte*>(tmp));
    jint res = writePcmInternal(s, tmp, length, srcEncoding, blocking);
    free(tmp);
    return res;
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeSetSoftwareGain(
        JNIEnv*, jclass, jlong handle, jfloat gain) {
    SessionRef ref(handle);
    UsbStreamSession* s = ref.ptr;
    if (!s) return;
    float clamped = !std::isfinite(gain) || gain < 0.0f ? 0.0f : (gain > 1.0f ? 1.0f : gain);
    s->softwareGain.store(clamped, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeSetSystemGain(
        JNIEnv*, jclass, jlong handle, jfloat gain) {
    SessionRef ref(handle);
    if (ref.ptr) ref.ptr->systemGain.store(std::isfinite(gain) && gain >= 0 && gain <= 1 ? gain : 0.f);
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeGetClockSnapshot(
        JNIEnv* env, jclass, jlong handle, jlongArray out) {
    if (!out || env->GetArrayLength(out) < 5) return;
    jlong vals[5] = {0, 0, monotonicNanos(), 0, 0};
    SessionRef ref(handle);
    UsbStreamSession* s = ref.ptr;
    if (s) {
        uint64_t rPos = s->readFrames.load(std::memory_order_acquire);
        uint64_t wPos = s->writeFrames.load(std::memory_order_acquire);
        uint64_t queued = wPos > rPos ? (wPos - rPos) : 0;
        uint64_t flight = s->inFlightFrames.load(std::memory_order_relaxed);
        std::lock_guard<std::mutex> clock(s->clockLock);
        vals[0] = static_cast<jlong>(s->framesPlayed.load(std::memory_order_acquire));
        vals[1] = static_cast<jlong>(s->lastTimestampFrames.load(std::memory_order_relaxed));
        vals[2] = static_cast<jlong>(s->lastTimestampNanos.load(std::memory_order_acquire));
        vals[3] = static_cast<jlong>(queued + flight);
        vals[4] = static_cast<jlong>(s->underrunCount.load(std::memory_order_relaxed));
    }
    env->SetLongArrayRegion(out, 0, 5, vals);
}

JNIEXPORT jboolean JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeIsDisconnected(JNIEnv*, jclass, jlong handle) {
    SessionRef ref(handle);
    UsbStreamSession* s = ref.ptr;
    return (!s || s->closing.load() || s->disconnected.load(std::memory_order_acquire)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_UsbNativeBridge_nativeGetDiagnostics(
        JNIEnv* env, jclass, jlong handle, jdoubleArray out) {
    if (!out || env->GetArrayLength(out) < 2) return;
    jdouble vals[2] = {0.0, 0.0};
    SessionRef ref(handle);
    UsbStreamSession* s = ref.ptr;
    if (s) {
        const bool fresh = feedbackEnabled(s) && feedbackFresh(s, monotonicNanos());
        vals[0] = fresh ? s->measuredFeedbackHz.load(std::memory_order_relaxed) : 0.0;
        vals[1] = fresh ? s->activeTargetHz.load(std::memory_order_relaxed) : s->sampleRate;
    }
    env->SetDoubleArrayRegion(out, 0, 2, vals);
}

}  // extern "C"

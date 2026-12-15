// Linux, JAVA_HOME pointing to a JDK. Build from repo root with:
// g++ -std=c++17 -O2 -Itests/usb_test_stubs -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" tests/usb_feedback_test.cpp -pthread -ldl -o /tmp/usb-feedback-test
// /tmp/usb-feedback-test
// Compile the actual worker helpers, substituting only ioctl and the Android logger.
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <cassert>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <initializer_list>

static int errorFor[2], attempts[2];
static int fakeIoctl(int, unsigned long op, void* data) {
    assert(op == USBDEVFS_SUBMITURB);
    auto* urb = static_cast<usbdevfs_urb*>(data);
    assert(urb->endpoint == 0x81 && urb->number_of_packets == 1);
    const auto idx = reinterpret_cast<unsigned long>(urb->usercontext);
    assert(idx < 2);
    ++attempts[idx];
    if (!errorFor[idx]) return 0;
    errno = errorFor[idx];
    return -1;
}

#define ioctl fakeIoctl
#include "../native/usb_uac_engine.cpp"
#undef ioctl

namespace {
constexpr int64_t ms = 1'000'000;
constexpr int64_t start = 1000 * ms;

struct Fixture {
    UsbStreamSession s;
    Fixture() {
        s.feedbackEp = 0x81;
        s.feedbackBytes = 4;
        s.syncType = 1;
        s.paused = false;
        s.nominalFramesPerPkt16_16 = 6 * 65536; // 48 kHz, 8000 packets/s
        for (int i = 0; i < 2; ++i) {
            attempts[i] = errorFor[i] = 0;
            s.fbUrbs[i].urb = static_cast<usbdevfs_urb*>(
                    calloc(1, sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc)));
            assert(s.fbUrbs[i].urb);
        }
        beginFeedback(&s);
    }

    ~Fixture() {
        for (auto& slot : s.fbUrbs) free(slot.urb);
    }

    bool reap(int slotIdx, int64_t when, unsigned raw = 6 * 65536 + 64, unsigned len = 4) {
        auto& slot = s.fbUrbs[slotIdx];
        assert(slot.active);
        for (unsigned i = 0; i < 4; ++i) slot.buffer[i] = static_cast<uint8_t>(raw >> (8 * i));
        slot.urb->iso_frame_desc[0].actual_length = len;
        return completeFeedback(&s, slotIdx, when);
    }
};

void retryAfterBothReaped() {
    Fixture f;
    auto& s = f.s;
    assert(serviceFeedback(&s, start));
    assert(s.fbUrbs[0].active && s.fbUrbs[1].active);
    errorFor[0] = errorFor[1] = EAGAIN;
    assert(f.reap(0, start + ms) && f.reap(1, start + ms));
    assert(!s.fbUrbs[0].active && !s.fbUrbs[1].active && !s.disconnected);
    assert(attempts[0] == 2 && attempts[1] == 2);
    errorFor[0] = errorFor[1] = 0;
    // No more IN completions are possible. The ordinary poll tick alone must re-arm both.
    assert(serviceFeedback(&s, start + 10 * ms));
    assert(attempts[0] == 2 && attempts[1] == 2);
    assert(serviceFeedback(&s, start + 11 * ms));
    assert(s.fbUrbs[0].active && s.fbUrbs[1].active && !s.disconnected);
    assert(submitFeedbackUrb(&s, 0, start + 12 * ms) == FeedbackSubmit::Skipped);
    assert(serviceFeedback(&s, start + 12 * ms));
    assert(attempts[0] == 3 && attempts[1] == 3);
    assert(s.feedbackMissingSinceNs == 0 && s.fbUrbs[0].retryAtNs == 0);
    assert(f.reap(1, start + 13 * ms));
    assert(s.lastGoodFeedbackNs == start + 13 * ms && s.measuredFeedbackHz > 48000.0);
}

void expiryAndRecovery() {
    Fixture f;
    auto& s = f.s;
    assert(serviceFeedback(&s, start));
    errorFor[0] = errorFor[1] = EAGAIN;
    const auto lost = start + ms;
    assert(f.reap(0, lost) && f.reap(1, lost));
    s.frameAccum16_16 = 123;
    s.readFrames = 41;
    s.writeFrames = 1234;
    s.inFlightFrames = 36;
    s.outUrbs[0].active = true;
    for (int tick = 1; tick < 250; ++tick) assert(serviceFeedback(&s, lost + tick * ms));
    assert(feedbackFresh(&s, lost + 249 * ms) && !feedbackFresh(&s, lost + 250 * ms));
    assert(s.activeTargetHz > 48000.0 && s.measuredFeedbackHz > 48000.0);
    // Initial submission, failed rearm, then 10, 30, 70, 150 ms.
    assert(attempts[0] == 6 && attempts[1] == 6);
    assert(s.fbUrbs[0].retryDelayNs == 160 * ms);
    assert(serviceFeedback(&s, lost + 250 * ms));
    assert(s.measuredFeedbackHz == 0.0 && s.activeTargetHz == 48000.0);
    assert(s.framesPerPkt16_16 == s.nominalFramesPerPkt16_16 && s.frameAccum16_16 == 123);
    errorFor[0] = 0;
    assert(serviceFeedback(&s, lost + 310 * ms));
    assert(s.fbUrbs[0].active && !s.fbUrbs[1].active);
    assert(!feedbackFresh(&s, lost + 310 * ms)); // Enqueued != valid data.
    assert(f.reap(0, lost + 311 * ms));
    assert(feedbackFresh(&s, lost + 311 * ms) && s.activeTargetHz > 48000.0);
    errorFor[1] = 0;
    assert(serviceFeedback(&s, lost + 470 * ms));
    assert(attempts[0] == 8 && attempts[1] == 8 && s.fbUrbs[1].active);
    assert(s.fbUrbs[1].retryDelayNs == 10 * ms);
    assert(s.readFrames == 41 && s.writeFrames == 1234 && s.inFlightFrames == 36);
    assert(s.outUrbs[0].active && s.underrunCount == 0 && s.frameAccum16_16 == 123);
}

void slowEndpointAndInvalidPackets() {
    Fixture f;
    auto& s = f.s;
    assert(serviceFeedback(&s, start));
    assert(f.reap(0, start));
    assert(serviceFeedback(&s, start + 600 * ms));
    assert(feedbackFresh(&s, start + 600 * ms)); // No 250ms expiry while IN is still queued.
    assert(f.reap(1, start + 700 * ms, 0));
    assert(f.reap(1, start + 800 * ms, 1, 2));
    s.fbUrbs[1].urb->iso_frame_desc[0].status = -EIO;
    assert(f.reap(1, start + 900 * ms));
    assert(s.lastGoodFeedbackNs == start);
    assert(serviceFeedback(&s, start + 5000 * ms));
    assert(!feedbackFresh(&s, start + 5000 * ms) && s.measuredFeedbackHz == 0);
    assert(f.reap(1, start + 5001 * ms, 48 * 16384, 3)); // 10.14 full-speed form
    assert(feedbackFresh(&s, start + 5001 * ms) && s.measuredFeedbackHz == 48000.0);
}

void lifecycle() {
    Fixture f;
    auto& s = f.s;
    s.feedbackEp = 0;
    assert(serviceFeedback(&s, start));
    s.feedbackEp = 0x81;
    s.syncType = 2;
    assert(serviceFeedback(&s, start));
    assert(attempts[0] == 0 && attempts[1] == 0);
    s.syncType = 1;
    errorFor[0] = EAGAIN;
    assert(submitFeedbackUrb(&s, 0, start) == FeedbackSubmit::Retry);
    assert(serviceFeedback(&s, start));
    assert(attempts[0] == 1 && attempts[1] == 1);
    s.paused = true;
    assert(f.reap(1, start + ms));
    assert(serviceFeedback(&s, start + 20 * ms));
    assert(attempts[0] == 1 && attempts[1] == 1 && !s.lastGoodFeedbackNs.load());
    s.paused = false;
    errorFor[0] = 0;
    beginFeedback(&s);
    assert(s.fbUrbs[0].retryAtNs == 0 && s.fbUrbs[0].retryDelayNs == 10 * ms);
    assert(serviceFeedback(&s, start + 21 * ms));
    assert(f.reap(0, start + 22 * ms) && s.lastGoodFeedbackNs != 0);
    s.closing = true;
    assert(f.reap(1, start + 23 * ms));
    assert(serviceFeedback(&s, start + 24 * ms));
    assert(attempts[0] == 3 && attempts[1] == 2);
    assert(f.reap(0, start + 25 * ms));
    beginFeedback(&s);
    assert(!feedbackFresh(&s, start + 26 * ms) && s.measuredFeedbackHz == 0);
}

void fatalErrors() {
    for (int error : {ENODEV, ESHUTDOWN, EBADF}) {
        Fixture f;
        auto& s = f.s;
        assert(serviceFeedback(&s, start));
        errorFor[1] = error;
        assert(!f.reap(1, start + ms) && s.disconnected);
        assert(!serviceFeedback(&s, start + 1000 * ms));
        assert(attempts[1] == 2 && !s.fbUrbs[1].active);
    }
}
} // namespace

int main() {
    retryAfterBothReaped();
    expiryAndRecovery();
    slowEndpointAndInvalidPackets();
    lifecycle();
    fatalErrors();
    std::puts("USB feedback injection checks passed (fake ioctl, production engine).");
}

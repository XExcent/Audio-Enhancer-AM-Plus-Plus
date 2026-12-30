#include "usb/iso/usb_iso_transfer_health.h"

#include <cassert>
#include <limits>

int main() {
    using neri::usb::kIsoPacketErrorFailureScore;
    using neri::usb::completedIsoPacketBytes;
    using neri::usb::isoPacketErrorPenalty;
    using neri::usb::shouldFailForIsoPacketErrors;
    using neri::usb::updateIsoPacketErrorScore;

    int score = updateIsoPacketErrorScore(0, 1);
    assert(score == 1);
    assert(!shouldFailForIsoPacketErrors(score));

    score = updateIsoPacketErrorScore(score, 0);
    assert(score == 0);

    score = updateIsoPacketErrorScore(0, kIsoPacketErrorFailureScore - 1);
    assert(!shouldFailForIsoPacketErrors(score));

    score = updateIsoPacketErrorScore(score, 1);
    assert(shouldFailForIsoPacketErrors(score));

    score = updateIsoPacketErrorScore(kIsoPacketErrorFailureScore, 0);
    assert(score == kIsoPacketErrorFailureScore - 1);

    // High-Speed interval=1 (8000 intervals/s, 64 packets = 8 ms per transfer):
    // a 1 ms (8-packet) or 2 ms (16-packet) partial jitter must not kill a healthy stream.
    assert(isoPacketErrorPenalty(0, 64, 8000) == 0);
    assert(isoPacketErrorPenalty(1, 64, 8000) == 1);
    assert(isoPacketErrorPenalty(8, 64, 8000) == 1);
    assert(isoPacketErrorPenalty(9, 64, 8000) == 2);
    assert(isoPacketErrorPenalty(63, 64, 8000) == 2);
    assert(isoPacketErrorPenalty(64, 64, 8000) == 3);

    int hsScore = updateIsoPacketErrorScore(0, 16, 64, 8000);
    assert(hsScore == 2 && !shouldFailForIsoPacketErrors(hsScore));
    hsScore = updateIsoPacketErrorScore(hsScore, 0, 64, 8000);
    assert(hsScore == 1);
    hsScore = updateIsoPacketErrorScore(hsScore, 0, 64, 8000);
    assert(hsScore == 0);

    // 4 consecutive severe partial High-Speed transfers (32 ms storm) fail fast.
    for (int i = 0; i < 3; ++i) {
        hsScore = updateIsoPacketErrorScore(hsScore, 16, 64, 8000);
        assert(!shouldFailForIsoPacketErrors(hsScore));
    }
    hsScore = updateIsoPacketErrorScore(hsScore, 16, 64, 8000);
    assert(shouldFailForIsoPacketErrors(hsScore));

    // 3 consecutive completely dead 8 ms transfers (24 ms) fail fast.
    int deadScore = 0;
    deadScore = updateIsoPacketErrorScore(deadScore, 64, 64, 8000);
    assert(deadScore == 3 && !shouldFailForIsoPacketErrors(deadScore));
    deadScore = updateIsoPacketErrorScore(deadScore, 64, 64, 8000);
    assert(deadScore == 6 && !shouldFailForIsoPacketErrors(deadScore));
    deadScore = updateIsoPacketErrorScore(deadScore, 64, 64, 8000);
    assert(deadScore == kIsoPacketErrorFailureScore && shouldFailForIsoPacketErrors(deadScore));

    // Full-Speed (1000 intervals/s) and extreme integer bounds stay overflow-safe.
    assert(isoPacketErrorPenalty(1, 8, 1000) == 1);
    assert(isoPacketErrorPenalty(4, 8, 1000) == 2);
    assert(isoPacketErrorPenalty(8, 8, 1000) == 3);
    assert(isoPacketErrorPenalty(std::numeric_limits<int>::max(), 64, 8000) == 3);
    assert(isoPacketErrorPenalty(1, 0, 0) == 1);
    assert(updateIsoPacketErrorScore(-5, 0, 64, 8000) == 0);

    assert(completedIsoPacketBytes(true, 192, 192) == 192);
    assert(completedIsoPacketBytes(true, 192, 96) == 96);
    assert(completedIsoPacketBytes(true, 192, 384) == 192);
    assert(completedIsoPacketBytes(true, 192, 0) == 0);
    assert(completedIsoPacketBytes(false, 192, 192) == 0);
    assert(completedIsoPacketBytes(
        true,
        std::numeric_limits<unsigned int>::max(),
        192U
    ) == 192U);

    return 0;
}

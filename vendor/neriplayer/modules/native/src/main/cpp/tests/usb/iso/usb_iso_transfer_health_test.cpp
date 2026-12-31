#include "usb/iso/usb_iso_transfer_health.h"

#include <cassert>
#include <limits>

int main() {
    using namespace neri::usb;
    // At 48 kHz, 8 ms per submission. Charge actual missing music and
    // independently stop sustained complete loss even during bootstrap silence.
    for (int rate : {44100, 48000, 96000, 192000}) {
        const int limit = rate / 10;
        IsoFrameBudget budget{};
        assert(!budget.failed() && budget.lost == 0);
        // Partial losses with a clean boundary do not grow a continuous outage.
        for (int i=0;i<100;++i) {
            int frames = (i+1)*limit/100 - i*limit/100;
            IsoRealAudioSettlement part{};
            part = accumulateIsoPacketRealAudio(part,true,(frames+1)*4,4,(frames+1)*4,4);
            budget = budget.next(part,frames+1,rate,100);
        }
        assert(!budget.failed() && budget.recentFrames()==limit);
        auto one = accumulateIsoPacketRealAudio({},true,8,4,8,4);
        assert(budget.next(one,2,rate,100).failed());
        auto aged = budget.next(one,2,rate,10100);
        assert(!aged.failed() && aged.lost==limit+1 && aged.recentFrames()==1);
        assert(aged.next({},0,rate,1).recentFrames()==1);
    }
    for (int music : {0,384}) {
        IsoFrameBudget dead{};
        auto full = accumulateIsoPacketRealAudio({},false,1536,1536,music*4,4);
        for (int i=1;i<=3;++i) {
            dead = dead.next(full,music,48000,8*i);
            assert(dead.failed()==(i==3));
            assert(dead.lost==music*i && dead.held==(384-music)*i);
        }
    }
    for (int fail : {17,63,64}) {
        IsoFrameBudget periodic{};
        for (int i=0;i<100 && !periodic.failed();++i) {
            IsoRealAudioSettlement x{};
            for(int j=0;j<64;++j) x=accumulateIsoPacketRealAudio(x,j>=fail,24,24,1536,4);
            periodic=periodic.next(x,384,48000,i*24);
            if (!periodic.failed()) periodic=periodic.next(
                accumulateIsoPacketRealAudio({},true,1536,1536,1536,4),384,48000,i*24+8);
        }
        assert(periodic.failed());
    }
    auto invalid = accumulateIsoPacketRealAudio({},true,24,22,24,4);
    assert(invalid.malformed && IsoFrameBudget{}.next(invalid,6,44100,8).failed());
    auto zero = accumulateIsoPacketRealAudio({},true,24,0,24,4);
    assert(IsoFrameBudget{}.next(zero,6,44100,8).lost==6);
    auto across = accumulateIsoPacketRealAudio({},true,24,28,48,4);
    across = accumulateIsoPacketRealAudio(across,false,24,20,48,4);
    assert(IsoFrameBudget{}.next(across,12,44100,8).lost==6);

    // Real-audio interval settlement (192 real frames = 32 x 24B packets, followed by 32 x 24B silence).
    const int frameBytes = 4;
    const uint64_t real192 = isoRealAudioBytesLimit(192, frameBytes);
    assert(real192 == 768ULL);

    // 1) First 17 music packets fail (102 frames), remaining 15 music (90 frames) + 32 silence succeed.
    IsoRealAudioSettlement frontFail;
    for (int i = 0; i < 64; ++i) {
        frontFail = accumulateIsoPacketRealAudio(frontFail, i >= 17, 24U, 24U, real192, frameBytes);
    }
    assert(frontFail.completedFrames == 90 && frontFail.completedPrefixFrames == 0);

    // 2) Last 17 silence packets fail, all music packets succeed -> 192 confirmed, 0 dropped.
    IsoRealAudioSettlement tailFail;
    for (int i = 0; i < 64; ++i) {
        tailFail = accumulateIsoPacketRealAudio(tailFail, i < 47, 24U, 24U, real192, frameBytes);
    }
    assert(tailFail.completedFrames == 192 && tailFail.completedPrefixFrames == 192);

    // 3) All silence transfer (queuedPlayerFrames == 0) -> 0 confirmed, 0 dropped.
    IsoRealAudioSettlement allSilence;
    for (int i = 0; i < 64; ++i) {
        allSilence = accumulateIsoPacketRealAudio(allSilence, i >= 17, 24U, 24U, 0ULL, frameBytes);
    }
    assert(allSilence.completedFrames == 0 && allSilence.completedPrefixFrames == 0);

    // 4) Short packets confirm only whole frames and never stitch across packet boundaries;
    //    short packet also closes cancel-replay contiguous prefix.
    IsoRealAudioSettlement shortPkts;
    shortPkts = accumulateIsoPacketRealAudio(shortPkts, true, 24U, 22U, real192, frameBytes);
    shortPkts = accumulateIsoPacketRealAudio(shortPkts, true, 24U, 22U, real192, frameBytes);
    assert(shortPkts.completedFrames == 10 && shortPkts.completedPrefixFrames == 5);
    assert(!shortPkts.prefixOpen && shortPkts.nextOffsetBytes == 48ULL);

    // 5) Cancelled transfer preserves contiguous completed prefix only.
    IsoRealAudioSettlement cancelled;
    for (int i = 0; i < 10; ++i) {
        cancelled = accumulateIsoPacketRealAudio(cancelled, true, 24U, 24U, real192, frameBytes);
    }
    cancelled = accumulateIsoPacketRealAudio(cancelled, false, 24U, 0U, real192, frameBytes);
    cancelled = accumulateIsoPacketRealAudio(cancelled, true, 24U, 24U, real192, frameBytes);
    assert(cancelled.completedPrefixFrames == 60 && cancelled.completedFrames == 66);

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

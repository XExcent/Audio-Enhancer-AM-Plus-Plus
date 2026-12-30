#include "usb/pcm/usb_pcm_pipeline.h"
#include "usb/iso/usb_iso_transfer_health.h"
#include "usb/feedback/usb_feedback_packet_scheduler.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#ifdef NDEBUG
#error tests require assertions
#endif

using neri::usb::PcmPipeline;
constexpr std::array<int, 6> kRates{44100,48000,88200,96000,176400,192000};
constexpr size_t kFrames = 4096;

struct Case {
    int encoding, inputBytes, outputBytes, bits;
    const char* name;
};
constexpr Case kCases[] = {
    {2,2,2,16,"s16"}, {21,3,3,24,"s24-packed"}, {22,4,4,32,"s32"},
    {21,3,4,24,"s24-packed-to-24-in-32"}, {22,4,4,24,"s24-in-32"},
    {4,4,4,32,"exact-f32-to-s32"}
};

void matrix(int rate, Case spec) {
    PcmPipeline pipe;
    std::string error;
    const size_t inputFrame = spec.inputBytes * 2;
    const size_t outputFrame = spec.outputBytes * 2;
    pipe.setBitPerfect(true);
    assert(pipe.configure({{rate,2,spec.outputBytes,spec.bits,int(outputFrame)},
                           {rate,2,spec.encoding},3,64,2}, &error));
    std::vector<uint8_t> input(kFrames * inputFrame), expected(kFrames * outputFrame);
    uint32_t random = 0xf8a531dc;
    for (size_t i = 0; i < kFrames*2; ++i) {
        random ^= random << 13; random ^= random >> 17; random ^= random << 5;
        uint32_t integer = random;
        if (spec.bits == 24 && spec.outputBytes == 4) integer &= 0xffffff00u;
        uint32_t representation = spec.inputBytes == 3 && spec.outputBytes == 4
            ? integer >> 8 : integer;
        if (spec.encoding == 4) {
            // Exact dyadic fractions avoid relying on a coincidentally rounded float sample.
            const int dyadic = static_cast<int>(random & 0xffff) - 32768;
            const float value = static_cast<float>(dyadic) / 32768.0f;
            integer = uint32_t(int64_t(dyadic) * 65536);
            std::memcpy(&representation, &value, sizeof(value));
        }
        for (int b = 0; b < spec.inputBytes; ++b)
            input[i*spec.inputBytes+b] = uint8_t(representation >> (b*8));
        for (int b = 0; b < spec.outputBytes; ++b)
            expected[i*spec.outputBytes+b] = uint8_t(integer >> (b*8));
    }

    // Subframe input has no consumable data. For an oversized write consume only the ring prefix.
    assert(pipe.write(input.data(), inputFrame-1, &error) == 0);
    std::vector<uint8_t> actual(expected.size());
    size_t offset = 0, played = 0;
    int partialWrites = 0;
    while (offset < input.size()) {
        const auto n = pipe.write(input.data()+offset, input.size()-offset, &error);
        assert(error.empty() && n > 0 && n % inputFrame == 0);
        offset += n;
        if (offset < input.size()) {
            ++partialWrites;
            assert(pipe.write(input.data()+offset,input.size()-offset,&error) == 0);
        }
        auto bytes = pipe.queuedFrames() * outputFrame;
        assert(pipe.fill(actual.data()+played, bytes, true) == bytes);
        played += bytes;
    }
    assert(partialWrites > 0 && played == actual.size());
    if (expected != actual) {
        const auto first = size_t(std::mismatch(expected.begin(), expected.end(), actual.begin()).first - expected.begin());
        std::fprintf(stderr,"FAIL %d %s byte %zu: %u != %u\n",
                     rate,spec.name,first,unsigned(expected[first]),unsigned(actual[first]));
        std::abort();
    }
    std::vector<uint8_t> scratch(outputFrame * 4, 0xa5);
    assert(pipe.fill(scratch.data(),scratch.size(),true) == 0);
    assert(std::all_of(scratch.begin(),scratch.end(),[](auto x){return x == 0;}));
    const auto state = pipe.snapshot();
    assert(state.backpressureEvents > 0 && state.underrunBytes == int64_t(scratch.size()));
    assert(state.droppedBytes == 0 && pipe.queuedFrames() == 0);
    // A real short read preserves the valid input prefix and zero-fills only the tail.
    assert(pipe.write(input.data(),inputFrame*2,&error) == inputFrame*2);
    assert(pipe.fill(scratch.data(),scratch.size(),true) == outputFrame*2);
    assert(std::equal(scratch.begin(),scratch.begin()+outputFrame*2,expected.begin()));
    assert(std::all_of(scratch.begin()+outputFrame*2,scratch.end(),[](auto x){return x == 0;}));
    // Preserve mute in the pipeline through a reconfiguration then feed nonzero PCM.
    pipe.setTargetGain(0);
    assert(pipe.configure({{rate,2,spec.outputBytes,spec.bits,int(outputFrame)},
                           {rate,2,spec.encoding},3,64,2}, &error));
    assert(pipe.write(input.data(),inputFrame*4,&error) == inputFrame*4);
    std::fill(scratch.begin(),scratch.end(),0xa5);
    assert(pipe.fill(scratch.data(),scratch.size(),true) == scratch.size());
    assert(std::all_of(scratch.begin(),scratch.end(),[](auto x){return x == 0;}));
}

void scheduler() {
    using namespace neri::usb::feedback;
    constexpr uint32_t service = 8000;
    constexpr std::array<unsigned,6> switchOrder{44100,176400,192000,48000,96000,44100};
    FeedbackPacketScheduler scheduler;
    for (auto rate : switchOrder) {
        FeedbackRateQ32 q32 = 0;
        assert(makeFeedbackRateQ32(rate, service, &q32) == FeedbackMathStatus::Ok);
        assert(scheduler.configure(q32, 6, 32*6) == FeedbackMathStatus::Ok);
        uint64_t sum = 0;
        for (uint32_t i=0; i<60*service; ++i) {
            auto plan = scheduler.next();
            assert(plan.status == FeedbackMathStatus::Ok);
            assert(plan.frames >= rate/service && plan.frames <= (rate+service-1)/service);
            assert(plan.bytes == plan.frames * 6 && plan.bytes <= 32*6);
            sum += plan.frames;
        }
        const uint64_t ideal = 60ull*rate;
        assert(sum <= ideal && sum + 1 >= ideal);
    }
    FeedbackRateQ32 desired = 0, tooHigh = 0;
    assert(makeFeedbackRateQ32(176400, service, &desired) == FeedbackMathStatus::Ok);
    assert(makeFeedbackRateQ32(192000, service, &tooHigh) == FeedbackMathStatus::Ok);
    assert(scheduler.configure(desired,6,22*6) == FeedbackMathStatus::CapacityExceeded);
    assert(scheduler.configure(desired,6,23*6) == FeedbackMathStatus::Ok);
    uint64_t sum = 0;
    for (int i=0;i<20;++i) sum += scheduler.next().frames;
    assert(sum == 441);
    auto before = scheduler.snapshot();
    assert(scheduler.updateRate(tooHigh) == FeedbackMathStatus::CapacityExceeded);
    assert(scheduler.snapshot().phaseQ32 == before.phaseQ32);
    assert(scheduler.snapshot().rateQ32 == desired);
    assert(scheduler.snapshot().capacityRejects == before.capacityRejects+1);
}

void errorAccounting() {
    using namespace neri::usb;
    // Actual completion bytes, not submitted bytes, are authoritative.
    assert(completedIsoPacketBytes(true, 138, 132) == 132);
    assert(completedIsoPacketBytes(true, 138, 0) == 0);
    assert(completedIsoPacketBytes(false,138,132) == 0);
    assert(completedIsoPacketBytes(true,138,144) == 138);
    int score = 0;
    for (int i=0;i<7;++i) {
        score = updateIsoPacketErrorScore(score,1);
        assert(!shouldFailForIsoPacketErrors(score));
    }
    assert(shouldFailForIsoPacketErrors(updateIsoPacketErrorScore(score,1)));
    score = updateIsoPacketErrorScore(score,0);
    assert(score==6);

    // High-Speed microframe-normalized burst scoring (e.g. 8000 intervals/s, 64 pkts = 8 ms).
    int hs = updateIsoPacketErrorScore(0, 8, 64, 8000);
    assert(hs == 1 && !shouldFailForIsoPacketErrors(hs));
    hs = updateIsoPacketErrorScore(0, 17, 64, 8000);
    assert(hs == 2 && !shouldFailForIsoPacketErrors(hs));
    for (int i = 0; i < 2; ++i) hs = updateIsoPacketErrorScore(hs, 0, 64, 8000);
    assert(hs == 0);
    for (int i = 0; i < 3; ++i) {
        hs = updateIsoPacketErrorScore(hs, 16, 64, 8000);
        assert(!shouldFailForIsoPacketErrors(hs));
    }
    assert(shouldFailForIsoPacketErrors(updateIsoPacketErrorScore(hs, 16, 64, 8000)));
    int dead = 0;
    for (int i = 0; i < 2; ++i) {
        dead = updateIsoPacketErrorScore(dead, 64, 64, 8000);
        assert(!shouldFailForIsoPacketErrors(dead));
    }
    assert(shouldFailForIsoPacketErrors(updateIsoPacketErrorScore(dead, 64, 64, 8000)));
}

int main() {
    for (int rate : kRates) for (auto spec : kCases) matrix(rate,spec);
    scheduler();
    errorAccounting();
    std::puts("36 PCM cases, 6 virtual 60s rate epochs, 176.4 kHz endpoint/feedback capacity and ISO completion/loss accounting passed");
}

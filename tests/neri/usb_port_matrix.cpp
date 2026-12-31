#include "usb/pcm/usb_pcm_pipeline.h"
#include "usb/exclusive/usb_transfer_timing.h"
#include "usb/iso/usb_iso_transfer_health.h"
#include "usb/iso/usb_iso_trace.h"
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
    // Real-audio settlement excludes silence tail and short-packet fractional fragments.
    const uint64_t realBytes = isoRealAudioBytesLimit(192, 4);
    IsoRealAudioSettlement frontFail;
    for (int i = 0; i < 64; ++i) frontFail = accumulateIsoPacketRealAudio(frontFail, i >= 17, 24U, 24U, realBytes, 4);
    assert(frontFail.completedFrames == 90 && frontFail.completedPrefixFrames == 0);
    IsoRealAudioSettlement tailFail;
    for (int i = 0; i < 64; ++i) tailFail = accumulateIsoPacketRealAudio(tailFail, i < 47, 24U, 24U, realBytes, 4);
    assert(tailFail.completedFrames == 192 && tailFail.completedPrefixFrames == 192);
    IsoRealAudioSettlement shortPkt;
    shortPkt = accumulateIsoPacketRealAudio(shortPkt, true, 24U, 22U, realBytes, 4);
    shortPkt = accumulateIsoPacketRealAudio(shortPkt, true, 24U, 22U, realBytes, 4);
    assert(shortPkt.completedFrames == 10 && shortPkt.completedPrefixFrames == 5);
}

static void transferTiming() {
    using neri::usb::exclusive::UsbTransferTiming;
    using neri::usb::exclusive::usbWorkTargetNs;
    static_assert(usbWorkTargetNs(64, 8000, 0) == 8000000);
    static_assert(usbWorkTargetNs(64, 8000, 1000000) == 1000000);
    static_assert(usbWorkTargetNs(64, 8000, 16000000) == 8000000);
    static_assert(usbWorkTargetNs(64, 8000, UINT64_MAX) == 8000000);
    static_assert(usbWorkTargetNs(0, 8000, 1000000) == 0);
    static_assert(usbWorkTargetNs(64, 0, 1000000) == 0);
    static_assert(usbWorkTargetNs(-8, 8000, 1000000) == 0);
    assert(usbWorkTargetNs(64, 8000, 0) == 8000000);
    assert(usbWorkTargetNs(64, 8000, 1000000) == 1000000);
    assert(usbWorkTargetNs(64, 8000, UINT64_MAX) == 8000000);
    assert(usbWorkTargetNs(0, 8000, 1000000) == 0);
    assert(usbWorkTargetNs(64, 0, 1000000) == 0);
    UsbTransferTiming stats;
    unsigned seed = 0x1a775;
    for (int trial = 0; trial < 2048; ++trial) {
        stats.reset();
        assert(stats.fatalScore == -1 && stats.maxCallbackUs == 0);
        assert(stats.hintTargetNs == 0);
        const int packets = 1 << (seed % 8);
        const int intervals = (seed & 128) ? 1000 : 8000;
        const int64_t out = packets * (1000000000 / intervals);
        const int64_t period = (seed % 65) * 125000LL;
        stats.hintTargetNs = usbWorkTargetNs(packets, intervals, period);
        assert(stats.hintTargetNs == (period > 0 ? std::min(period, out) : out));
        assert(stats.summary(packets, 16).find(",targetUs:" +
            std::to_string(stats.hintTargetNs.load() / 1000) + ",") != std::string::npos);
        stats.callback(1000);
        int64_t time = 1000;
        int peak = 0;
        for (int i = 0; i < 64; ++i) {
            seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5;
            const int delay = static_cast<int>(seed % 200000);
            peak = std::max(peak, delay);
            time += delay * 1000LL;
            stats.callback(time);
            if (i == 9) stats.capture(8, 1, 17, 1111);
            if (i >= 10) stats.capture(3, 2, 64, 50000);
            assert(stats.maxCallbackUs == peak);
        }
        assert(stats.summary(64,16).find("fatal:8/1/17/1111") != std::string::npos);
    }
    stats.reset();
    UsbTransferTiming::recordMax(stats.maxLoopUs, INT64_MAX);
    assert(stats.maxLoopUs == INT32_MAX);
}

// Actual KA13 gen 8 status masks. Replay at different request boundaries.
static void windowReplay() {
    using namespace neri::usb;
    constexpr uint64_t masks[] = {1, 0x0000100000000100ULL, 0x0004000000000000ULL,
        0, 0, 0, 0x800, 0x2100000000000000ULL, 0x0010000000000100ULL, 0x200, 0x20,
        0x0088000000000000ULL};
    for (int width : {64,32,16,8}) {
        IsoFrameBudget state{};
        int missing = 0;
        for (int start = 0; start < 768; start += width) {
            IsoRealAudioSettlement batch{};
            for (int j = 0; j < width; ++j) {
                int i = start+j;
                bool ok = ((masks[i/64] >> (i%64)) & 1) == 0;
                missing += !ok;
                batch = accumulateIsoPacketRealAudio(batch,ok,48,ok ? 48 : 0,width*48,8);
            }
            state = state.next(batch, width*6, 44100, (start+width)/8);
            assert(!state.failed());
        }
        assert(missing == 13 && state.lost == 78 && state.held == 0);
    }
    unsigned seed = 0x178b;
    for (int trial = 0; trial < 2048; ++trial) {
        const int rate = kRates[trial%kRates.size()];
        const int stride = 2*(2+trial%3);
        IsoFrameBudget state{};
        int lost = 0, held = 0;
        for (int step=1;step<=32;++step) {
            IsoRealAudioSettlement batch{};
            seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5;
            int real = seed%385;
            int confirmed = 0;
            for (int i=0;i<64;++i) {
                seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5;
                const int music = std::clamp(real-6*i,0,6);
                const bool ok = seed%17 != 0;
                const int sent = seed%13 == 0 ? seed%6 : 6;
                const int delivered = ok ? sent : 0;
                confirmed += std::min(delivered,music);
                lost += std::max(music-delivered,0);
                held += 6-std::max(music,delivered);
                batch = accumulateIsoPacketRealAudio(batch,ok,6*stride,sent*stride,real*stride,stride);
            }
            state = state.next(batch,real,rate,step*8);
            assert(batch.completedFrames==confirmed && state.lost==lost && state.held==held);
            assert(!state.failed());
        }
        auto recovered = state.next({},0,rate,11000);
        assert(!recovered.failed() && recovered.recentFrames()==0 && recovered.lost==lost);
    }
}

static void traceChecks() {
    using namespace neri::usb;
    IsoTrace trace;
    trace.reset(91);
    trace.feedback(91, 1000000, 4, 0, 0, 4, 4);
    trace.output(91, 1000000, 16, 0, {}, 12, false);
    IsoTrace::Batch anomaly{};
    anomaly.observe(3, 1, 48, 0, 8);
    // Real feedback error (packet=1, interval=5000) must NOT be overwritten by a later
    // harmless zero-length feedback packet (packet=0, actual=0, interval=9000).
    trace.feedback(91, 6000000, 4, 0, 1, 4, 0);
    trace.feedback(91, 15000000, 4, 0, 0, 4, 0);
    trace.output(91, 21000000, 16, 0, anomaly, 27, false);
    for (int i = 1; i <= 40; ++i) {
        trace.feedback(91, 15000000 + i * 1000000LL, 4, 0, 0, 4, 4);
        trace.output(91, 21000000 + i * 8000000LL, 16, 0, {}, 10, false);
    }
    // Subsequent steady-state 8ms anomalous callbacks stay visible in recentBadOut
    // even while badOut preserves the earlier 20ms worst-interval anomaly!
    trace.output(91, 349000000, 16, 0, anomaly, 42, false);
    IsoTrace::Batch shortShape{};
    shortShape.observe(7, 0, 48, 24, 8);
    trace.output(91, 357000000, 16, 0, shortShape, 19, false);
    const auto report = trace.summary(false);
    assert(report.find(",badOut:21000/20000/27/16/0/1/3/48/0/0000000000000008") != std::string::npos);
    assert(report.find(",recentBadOut:21000/20000/27/16/0/1/3/48/0/0000000000000008|"
                       "349000/8000/42/16/0/1/3/48/0/0000000000000008|"
                       "357000/8000/19/16/0/0/7/48/24/0") != std::string::npos);
    assert(report.find(",badIn:6000/5000/4/0/1/4/0") != std::string::npos);
    assert(report.size() < 400);
    trace.reset(92);
    trace.output(91, 500000000, 16, 0, anomaly, 12, false);
    assert(trace.summary(false).find(",bad") == std::string::npos);
    assert(trace.summary(false).find(",recentBadOut:") == std::string::npos);
    unsigned seed = 0x178acc;
    for (int trial = 1; trial <= 2048; ++trial) {
        trace.reset(trial);
        assert(trace.summary(true).find(",out:") == std::string::npos);
        int counts[4]{};
        for (int step = 1; step <= 22; ++step) {
            seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5;
            const unsigned lengths[] = {0, 20, 22, 24, 28};
            unsigned bytes = lengths[seed % 5];
            IsoTrace::Batch b{};
            b.observe(0, 0, 24, bytes, 4);
            b.observe(63, 1, 24, 0, 4);
            b.observe(127, 2, 24, 0, 4);
            assert(b.mask[0] == (1ULL << 63) && b.mask[1] == (1ULL << 63));
            counts[0] += bytes == 0;
            counts[1] += bytes > 0 && bytes < 24;
            counts[2] += bytes % 4 != 0;
            counts[3] += bytes > 24;
            int64_t ns = step * 8000000LL;
            trace.feedback(trial, ns-1000000, 4, 0, 1, 4, 0);
            trace.output(trial-1, ns, 99, 0, b, 12, true);
            trace.output(trial, ns, 16, 0, b, 12, step == 22);
        }
        auto compact = trace.summary(false);
        auto full = trace.summary(true);
        assert(full.find(",shape:" + std::to_string(counts[0]) + "/" +
            std::to_string(counts[1]) + "/" + std::to_string(counts[2]) +
            "/" + std::to_string(counts[3])) != std::string::npos);
        assert(full.find(",out:") != std::string::npos && full.find(",in:") != std::string::npos);
        assert(compact.find(",out:") == std::string::npos && full.size() < 2200);
        assert(full.find("80000000000000008000000000000000") != std::string::npos);
        trace.feedback(trial, 180000000, 4, 0, 1, 4, 0);
        trace.output(trial, 181000000, 16, 0, {}, 12, false);
        assert(trace.summary(true) == full);
    }
}

int main() {
    traceChecks();
    windowReplay();
    transferTiming();
    for (int rate : kRates) for (auto spec : kCases) matrix(rate,spec);
    scheduler();
    errorAccounting();
    std::puts("36 PCM cases, 6 virtual 60s rate epochs, 176.4 kHz endpoint/feedback capacity and ISO completion/loss accounting passed");
}

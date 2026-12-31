#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>

namespace neri::usb {

// Diagnostic only. No PCM, ownership or policy. libusb can also dispatch on a
// control thread. Writers never wait, and contention is visible in the report.
class IsoTrace {
public:
    struct Batch {
        uint64_t mask[2]{};
        int index = -1, status = 0;
        unsigned requested = 0, actual = 0;
        unsigned zero = 0, shortNonzero = 0, unaligned = 0, over = 0;

        void observe(int i, int code, unsigned length, unsigned bytes, int stride) noexcept {
            if (code != 0) {
                if (i >= 0 && i < 128) mask[i / 64] |= uint64_t{1} << (i % 64);
            } else {
                if (bytes == length && (stride <= 0 || bytes % stride == 0)) return;
                zero += length != 0 && bytes == 0;
                shortNonzero += bytes != 0 && bytes < length;
                unaligned += stride > 0 && bytes % stride != 0;
                over += bytes > length;
            }
            if (index < 0) {
                index = i;
                status = code;
                requested = length;
                actual = bytes;
            }
        }
    };

    // Called only at the existing drained generation boundary.
    void reset(uint64_t generation) {
        std::lock_guard<std::mutex> guard(lock_);
        generation_ = generation;
        data_ = {};
        frozen_ = false;
        missed_ = 0;
        zero_ = short_ = unaligned_ = over_ = 0;
    }

    void output(uint64_t generation, int64_t ns, int flight, int transfer,
                const Batch& batch, int64_t submitUs, bool fatal) noexcept {
        std::unique_lock<std::mutex> guard(lock_, std::try_to_lock);
        if (!guard) { ++missed_; return; }
        if (generation == 0 || generation != generation_ || frozen_) return;
        auto& d = data_;
        const Out event{ns, gap(ns, d.lastOut), flight, transfer, batch, submitUs};
        d.out.push(event);
        // Preserve both the longest-interval anomalous callback and a bounded 4-slot
        // recent anomaly ring even after the normal 12-slot ring wraps.
        if (batch.index >= 0 || transfer != 0) {
            d.recentBadOut.push(event);
            if (!d.badOut.ns || event.interval >= d.badOut.interval) d.badOut = event;
        }
        if (batch.zero) zero_ += batch.zero;
        if (batch.shortNonzero) short_ += batch.shortNonzero;
        if (batch.unaligned) unaligned_ += batch.unaligned;
        if (batch.over) over_ += batch.over;
        frozen_ = fatal;
    }

    void feedback(uint64_t generation, int64_t ns, int flight, int transfer,
                  int packet, unsigned requested, unsigned actual) noexcept {
        std::unique_lock<std::mutex> guard(lock_, std::try_to_lock);
        if (!guard) { ++missed_; return; }
        if (generation == 0 || generation != generation_ || frozen_) return;
        auto& d = data_;
        const auto interval = gap(ns, d.lastIn);
        // A valid feedback payload can be shorter than endpoint capacity.
        // Prioritize real transfer/packet/overrun errors over zero-length packets.
        const bool hardError = transfer != 0 || packet != 0 || actual > requested;
        if (hardError || !actual) {
            const In event{ns, interval, flight, transfer, packet, requested, actual};
            d.in.push(event);
            const bool prevHard = d.badIn.ns != 0 &&
                (d.badIn.transfer != 0 || d.badIn.packet != 0 || d.badIn.actual > d.badIn.requested);
            if (!d.badIn.ns || (hardError && !prevHard) ||
                (hardError == prevHard && interval >= d.badIn.interval)) {
                d.badIn = event;
            }
        }
    }

    // Invoked only by the existing native report. Keep normal reports compact.
    std::string summary(bool terminal) const {
        using std::to_string;
        std::string text = ",shape:" + to_string(zero_.load()) + "/" + to_string(short_.load())
            + "/" + to_string(unaligned_.load()) + "/" + to_string(over_.load())
            + ",miss:" + to_string(missed_.load());
        if (!terminal) {
            Out worstOut{};
            Ring<Out, 4> recentOut{};
            In worstIn{};
            {
                std::lock_guard<std::mutex> guard(lock_);
                worstOut = data_.badOut;
                recentOut = data_.recentBadOut;
                worstIn = data_.badIn;
            }
            if (worstOut.ns) {
                text += ",badOut:";
                appendOut(text, worstOut, 0);
            }
            recentOut.each([&](const Out& o, bool first) {
                text += first ? ",recentBadOut:" : "|";
                appendOut(text, o, 0);
            });
            if (worstIn.ns) {
                text += ",badIn:";
                appendIn(text, worstIn, 0);
            }
            return text;
        }
        History d;
        {
            std::lock_guard<std::mutex> guard(lock_);
            d = data_;
        }
        const int64_t base = d.lastOut > d.lastIn ? d.lastOut : d.lastIn;
        text += ",atUs:" + to_string(base / 1000);
        text += ",lastIn:" + to_string(d.lastIn ? (d.lastIn - base) / 1000 : INT64_MIN);
        d.out.each([&](const Out& o, bool first) {
            text += first ? ",out:" : "|";
            appendOut(text, o, base);
        });
        d.in.each([&](const In& i, bool first) {
            text += first ? ",in:" : "|";
            appendIn(text, i, base);
        });
        return text;
    }

private:
    struct Out {
        int64_t ns, interval;
        int flight, transfer;
        Batch batch;
        int64_t submitUs;
    };
    struct In {
        int64_t ns, interval;
        int flight, transfer, packet;
        unsigned requested, actual;
    };
    template<class T, size_t N> struct Ring {
        std::array<T, N> values{};
        size_t cursor = 0, size = 0;
        void push(const T& event) {
            values[cursor] = event;
            cursor = (cursor + 1) % N;
            if (size < N) ++size;
        }
        template<class F> void each(F emit) const {
            for (size_t i = 0; i < size; ++i) emit(values[(cursor + N - size + i) % N], i == 0);
        }
    };
    struct History {
        Ring<Out, 12> out;
        Ring<Out, 4> recentBadOut;
        Ring<In, 8> in;
        Out badOut{};
        In badIn{};
        int64_t lastOut = 0, lastIn = 0;
    };
    static int64_t gap(int64_t now, int64_t& previous) {
        const int64_t elapsed = previous ? (now - previous) / 1000 : -1;
        previous = now;
        return elapsed;
    }
    static void appendHex(std::string& text, uint64_t bits) {
        for (int i = 60; i >= 0; i -= 4) text += "0123456789abcdef"[(bits >> i) & 15];
    }
    static void appendOut(std::string& text, const Out& o, int64_t base) {
        using std::to_string;
        const auto& b = o.batch;
        text += to_string((o.ns - base) / 1000) + "/" + to_string(o.interval) + "/"
            + to_string(o.submitUs) + "/" + to_string(o.flight) + "/" + to_string(o.transfer)
            + "/" + to_string(b.status) + "/" + to_string(b.index) + "/"
            + to_string(b.requested) + "/" + to_string(b.actual) + "/";
        if (b.mask[1]) appendHex(text, b.mask[1]);
        if (b.mask[0] || b.mask[1]) appendHex(text, b.mask[0]);
        else text += '0';
    }
    static void appendIn(std::string& text, const In& i, int64_t base) {
        using std::to_string;
        text += to_string((i.ns - base) / 1000) + "/" + to_string(i.interval) + "/"
            + to_string(i.flight) + "/" + to_string(i.transfer) + "/"
            + to_string(i.packet) + "/" + to_string(i.requested) + "/" + to_string(i.actual);
    }

    mutable std::mutex lock_;
    uint64_t generation_ = 0;
    History data_{};
    bool frozen_ = false;
    std::atomic<unsigned> zero_{0}, short_{0}, unaligned_{0}, over_{0}, missed_{0};
};
} // namespace neri::usb

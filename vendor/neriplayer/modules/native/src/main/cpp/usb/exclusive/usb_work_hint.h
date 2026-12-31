#pragma once
#include "usb/exclusive/usb_transfer_timing.h"
#if AE_USB_ADPF
#include <dlfcn.h>
#include <unistd.h>
#include <android/performance_hint.h>

namespace neri::usb::exclusive {
// Owned by the USB event thread. No hard dependency on API 31 symbols.
// Only actual successful OUT/IN callback work on the event thread is reported, never poll sleep.
class UsbWorkHint {
    void* lib_ = nullptr;
    APerformanceHintSession* session_ = nullptr;
    int (*report_)(APerformanceHintSession*, int64_t) = nullptr;
    void (*close_)(APerformanceHintSession*) = nullptr;
    std::atomic<int>& status_;

    void finish() {
        if (session_) close_(session_);
        session_ = nullptr;
    }
public:
    UsbWorkHint(std::atomic<int>& status, int64_t targetNs) : status_(status) {
        status_ = -1;
        if (targetNs <= 0) return;
        lib_ = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        if (!lib_) return;
        using Manager = APerformanceHintManager* (*)();
        using Create = APerformanceHintSession* (*)(APerformanceHintManager*, const int32_t*, size_t, int64_t);
        auto get = reinterpret_cast<Manager>(dlsym(lib_, "APerformanceHint_getManager"));
        auto create = reinterpret_cast<Create>(dlsym(lib_, "APerformanceHint_createSession"));
        report_ = reinterpret_cast<decltype(report_)>(dlsym(lib_, "APerformanceHint_reportActualWorkDuration"));
        close_ = reinterpret_cast<decltype(close_)>(dlsym(lib_, "APerformanceHint_closeSession"));
        if (!get || !create || !report_ || !close_) return;
        auto* manager = get();
        if (!manager) return;
        const int32_t tid = gettid();
        session_ = create(manager, &tid, 1, targetNs);
        status_ = session_ ? 1 : -2;
    }
    UsbWorkHint(const UsbWorkHint&) = delete;
    UsbWorkHint& operator=(const UsbWorkHint&) = delete;
    ~UsbWorkHint() {
        finish();
        if (lib_) dlclose(lib_);
    }
    void report(int64_t workNs) {
        if (!session_ || workNs <= 0) return;
        if (report_(session_, workNs) != 0) {
            status_ = -3;
            finish();
        } else if (status_.load(std::memory_order_relaxed) == 1) status_ = 2;
    }
};
} // namespace neri::usb::exclusive
#endif

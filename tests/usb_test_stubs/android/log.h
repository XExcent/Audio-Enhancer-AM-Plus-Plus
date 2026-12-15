#pragma once
// Linux-only shim for compiling the production engine in usb_feedback_test.cpp.
constexpr int ANDROID_LOG_INFO = 4;
inline int __android_log_print(int, const char*, const char*, ...) { return 0; }

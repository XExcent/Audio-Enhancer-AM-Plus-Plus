#include "usb/exclusive/usb_exclusive_session_internal.h"
#include <cassert>
#include <cstdio>
#include <thread>
#include <atomic>
#include <stdexcept>
#include <cstring>
using namespace neri::usb::exclusive;
extern "C" jint Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseVerified(JNIEnv*, jclass, jlong);
extern "C" jint Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseStatus(JNIEnv*, jclass, jlong);
extern "C" void Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeMarkDeviceDetached(JNIEnv*, jclass, jlong);
extern "C" void Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeForgetClose(JNIEnv*, jclass, jlong);
static int altResult, releaseResult, closes, releases;
static std::atomic<bool> delayed{false}, callback{false};
static std::atomic<int> freed{0};
static std::atomic<bool> failFree{false};
static bool restored=true;
extern "C" int __android_log_print(int, const char*, const char*, ...) { return 0; }
extern "C" int LIBUSB_CALL libusb_set_interface_alt_setting(libusb_device_handle*,int,int alt){assert(alt==0);return altResult;}
extern "C" int LIBUSB_CALL libusb_release_interface(libusb_device_handle*,int){++releases;return releaseResult;}
extern "C" void LIBUSB_CALL libusb_close(libusb_device_handle*){++closes;}
extern "C" void LIBUSB_CALL libusb_exit(libusb_context*){}
extern "C" int LIBUSB_CALL libusb_handle_events_timeout_completed(libusb_context*, timeval*,int*){
    std::this_thread::sleep_for(std::chrono::milliseconds(1));return LIBUSB_SUCCESS;
}
namespace neri::usb::exclusive {
const char* libusbErrName(int){return "fake";}
bool releaseFeatureUnits(UsbExclusiveHandle*,bool restore){return !restore||restored;}
void requestDeviceStop(UsbExclusiveHandle* h,bool detach){h->recovery.detachBroadcastConfirmed.store(detach);h->recovery.deviceOnline.store(false);}
void requestNoDeviceStop(UsbExclusiveHandle* h){h->recovery.deviceOnline.store(false);}
void interruptUsbEventHandler(UsbExclusiveHandle*){}
const char* sourceName(StreamSource){return "fake";}
bool stopStreamingInternal(UsbExclusiveHandle*){return !delayed.load();}
bool streamTransfersOutstanding(const UsbExclusiveHandle*){return delayed.load()&&!callback.load();}
void freeTransfers(UsbExclusiveHandle*){assert(!streamTransfersOutstanding(nullptr));++freed;if(failFree)throw std::runtime_error("partial free");}
void markTransportFailed(UsbExclusiveHandle*){}
void setError(UsbExclusiveHandle*,const char*){}
bool shouldLogRepeatedError(int){return false;}
timeval timeoutFromMilliseconds(int){return {};}
}
static auto fakeHandle(){
    auto h=std::make_shared<UsbExclusiveHandle>();
    h->device.devh=reinterpret_cast<libusb_device_handle*>(h.get());
    h->device.ctx=reinterpret_cast<libusb_context*>(h.get());
    h->device.audioStreamingInterface=2;h->device.alternateSetting=1;
    h->device.streamingAlternateActive=true;h->device.claimedAudioInterfaces.push_back({2,2});
    return h;
}
static int close(jlong h){return Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseVerified(nullptr,nullptr,h);}
static int status(jlong h){return Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseStatus(nullptr,nullptr,h);}
static void forget(jlong h){Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeForgetClose(nullptr,nullptr,h);}
int main(int argc,char**argv){
    if(argc>1 && std::strcmp(argv[1],"partial-free")==0){
        auto h=fakeHandle();auto token=registerHandle(h);
        delayed=true;callback=false;failFree=true;
        assert(close(token)==CLOSE_PENDING);callback=true;
        for(int i=0;i<200&&status(token)==CLOSE_PENDING;++i) std::this_thread::sleep_for(std::chrono::milliseconds(5));
        assert(status(token)==CLOSE_FAILED && closeBarrier()==CLOSE_FAILED && freed==1);
        failFree=false;
        for(int i=0;i<10;++i){assert(status(token)==CLOSE_FAILED);assert(close(token)==CLOSE_FAILED);}
        assert(freed==1 && closes==0);
        forget(token);assert(status(token)==CLOSE_FAILED);
        puts("PASS partial quarantine finalizer failure retained; no retry or false confirmation");return 0;
    }
    if(argc>1){
        auto h=fakeHandle();altResult=LIBUSB_ERROR_IO;
        assert(!closeHandleInternal(h)); assert(closeBarrier()==CLOSE_UNSAFE);
        puts("PASS failed unpublished open cleanup blocks global admission"); return 0;
    }
    assert(closeBarrier()==CLOSE_CONFIRMED && close(999)==CLOSE_UNKNOWN);
    // Alternate errors are not successful parking.
    auto h=fakeHandle();altResult=LIBUSB_ERROR_PIPE;
    assert(!parkStreamingAlternate(h.get(),"test") && h->device.streamingAlternateActive);
    altResult=LIBUSB_SUCCESS;
    assert(parkStreamingAlternate(h.get(),"test") && !h->device.streamingAlternateActive);
    auto token=registerHandle(h);assert(closeBarrier()==CLOSE_CONFIRMED);
    assert(close(token)==CLOSE_CONFIRMED && status(token)==CLOSE_CONFIRMED);
    assert(close(token)==CLOSE_CONFIRMED && closes==1 && releases==1);
    forget(token);assert(status(token)==CLOSE_UNKNOWN);
    // Transport cancel issued but callback not yet delivered. Duplicate close cannot free twice.
    h=fakeHandle();token=registerHandle(h);delayed=true;
    assert(close(token)==CLOSE_PENDING && closeBarrier()==CLOSE_PENDING);
    assert(close(token)==CLOSE_PENDING && closes==1 && freed==0);
    forget(token);assert(status(token)==CLOSE_PENDING);
    callback=true;
    for(int i=0;i<200&&status(token)==CLOSE_PENDING;++i) std::this_thread::sleep_for(std::chrono::milliseconds(5));
    assert(status(token)==CLOSE_CONFIRMED && closeBarrier()==CLOSE_CONFIRMED && closes==2 && freed==1);
    forget(token);delayed=false;
    // No exposed token: clean failed-open cleanup does not poison the barrier.
    h=fakeHandle();assert(closeHandleInternal(h));assert(closeBarrier()==CLOSE_CONFIRMED);
    h=fakeHandle();delayed=true;callback=false;assert(!closeHandleInternal(h));
    assert(closeBarrier()==CLOSE_PENDING);callback=true;
    for(int i=0;i<200&&closeBarrier()==CLOSE_PENDING;++i) std::this_thread::sleep_for(std::chrono::milliseconds(5));
    assert(closeBarrier()==CLOSE_CONFIRMED);delayed=false;
    // Detach skips USB I/O, releases resources and yields a separate confirmed result.
    h=fakeHandle();h->recovery.detachBroadcastConfirmed=true;token=registerHandle(h);
    assert(close(token)==CLOSE_DETACHED && releases==4 && closes==5);
    forget(token);
    h=fakeHandle();token=registerHandle(h);delayed=true;callback=false;
    assert(close(token)==CLOSE_PENDING);
    Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeMarkDeviceDetached(nullptr,nullptr,token);
    assert(h->recovery.detachBroadcastConfirmed.load());callback=true;
    for(int i=0;i<200&&status(token)==CLOSE_PENDING;++i) std::this_thread::sleep_for(std::chrono::milliseconds(5));
    assert(status(token)==CLOSE_DETACHED && closeBarrier()==CLOSE_CONFIRMED);
    forget(token);delayed=false;
    // Direct finalizer statuses verify failures independently.
    h=fakeHandle();releaseResult=LIBUSB_ERROR_BUSY;
    assert(finishClosedUsbResources(h.get())==CLOSE_UNSAFE);
    releaseResult=LIBUSB_SUCCESS;restored=false;h=fakeHandle();
    assert(finishClosedUsbResources(h.get())==CLOSE_UNSAFE);restored=true;
    h=fakeHandle();altResult=LIBUSB_ERROR_IO;token=registerHandle(h);
    assert(close(token)==CLOSE_UNSAFE && closeBarrier()==CLOSE_UNSAFE);
    forget(token);assert(status(token)==CLOSE_UNSAFE);
    puts("PASS actual close registry/finalizer: pending delayed callback, idempotency, detach, idle-alt, restore/release failures");
}

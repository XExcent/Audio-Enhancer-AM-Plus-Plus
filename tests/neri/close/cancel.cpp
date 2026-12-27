#include "usb/exclusive/usb_exclusive_session_internal.h"
#include <cassert>
#include <cstdlib>
#include <cstdio>
using namespace neri::usb::exclusive;
namespace neri::usb::exclusive {void LIBUSB_CALL transferCallback(libusb_transfer*) noexcept;}
extern "C" jint Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseVerified(JNIEnv*,jclass,jlong);
extern "C" jint Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseStatus(JNIEnv*,jclass,jlong);
static std::shared_ptr<UsbExclusiveHandle> session;
static jlong token;
static std::atomic<int> cancelled{0}, waiters{0}, eventCalls{0}, callbacks{0}, frees{0}, closed{0};
static std::atomic<bool> oldEntered{false};
static libusb_transfer* transfers[2];
static int status(){return Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseStatus(nullptr,nullptr,token);}
extern "C" int __android_log_print(int,const char*,const char*,...){return 0;}
extern "C" void LIBUSB_CALL libusb_interrupt_event_handler(libusb_context*){}
extern "C" int LIBUSB_CALL libusb_cancel_transfer(libusb_transfer* t){
    assert(t==transfers[0]||t==transfers[1]);
    assert(session->recovery.stopRequested.load() && session->transfer.inFlightTransfers.load()==2);
    ++cancelled;
    return t==transfers[0]?LIBUSB_SUCCESS:LIBUSB_ERROR_NOT_FOUND;
}
extern "C" int LIBUSB_CALL libusb_submit_transfer(libusb_transfer*){assert(false && "resubmit during close");return LIBUSB_ERROR_IO;}
extern "C" int LIBUSB_CALL libusb_handle_events_timeout_completed(libusb_context*,timeval*,int*){
    assert(waiters.fetch_add(1)==0); // no second event waiter
    int n=eventCalls.fetch_add(1); assert(n<2);
    if(n==0){
        oldEntered=true;
        while(cancelled.load()!=2) std::this_thread::yield();
    }
    int slot=n==0?1:0; // NOT_FOUND callback races cancellation, then SUCCESS arrives after old waiter joins
    assert(status()==CLOSE_PENDING && closeBarrier()==CLOSE_PENDING && frees==0 && closed==0);
    auto* t=transfers[slot];
    t->status=slot==1?LIBUSB_TRANSFER_COMPLETED:LIBUSB_TRANSFER_CANCELLED;
    t->iso_packet_desc[0].status=LIBUSB_TRANSFER_COMPLETED; t->iso_packet_desc[0].actual_length=4;
    t->iso_packet_desc[1].status=slot==1?LIBUSB_TRANSFER_COMPLETED:LIBUSB_TRANSFER_CANCELLED;
    t->iso_packet_desc[1].actual_length=slot==1?4:0;
    t->callback(t);
    ++callbacks;
    assert(session->transfer.inFlightTransfers.load()==1-n);
    assert(session->player.stagedPlayerFrames.load()==(n==0?2:0));
    assert(session->player.completedAudioFrames.load()==(n==0?2:3));
    assert(status()==CLOSE_PENDING && frees==0 && closed==0);
    assert(waiters.fetch_sub(1)==1);
    return LIBUSB_SUCCESS;
}
extern "C" void LIBUSB_CALL libusb_free_transfer(libusb_transfer* t){
    assert(waiters==0 && callbacks==2 && status()==CLOSE_PENDING);
    assert(session->transfer.inFlightTransfers.load()==0 && session->player.stagedPlayerFrames.load()==0);
    assert(t==transfers[0]||t==transfers[1]); ++frees;free(t);
}
extern "C" int LIBUSB_CALL libusb_set_interface_alt_setting(libusb_device_handle*,int,int alt){
    assert(alt==0 && frees==2 && status()==CLOSE_PENDING);return LIBUSB_SUCCESS;
}
extern "C" int LIBUSB_CALL libusb_release_interface(libusb_device_handle*,int){
    assert(frees==2 && status()==CLOSE_PENDING);return LIBUSB_SUCCESS;
}
extern "C" void LIBUSB_CALL libusb_close(libusb_device_handle*){
    assert(frees==2 && waiters==0 && status()==CLOSE_PENDING); ++closed;
}
extern "C" void LIBUSB_CALL libusb_exit(libusb_context*){assert(closed==1 && status()==CLOSE_PENDING);}
int main(){
    session=std::make_shared<UsbExclusiveHandle>();
    auto& h=*session; h.device.ctx=reinterpret_cast<libusb_context*>(&h);
    h.device.devh=reinterpret_cast<libusb_device_handle*>(&h);
    h.device.audioStreamingInterface=2;h.device.alternateSetting=1;
    h.device.streamingAlternateActive=true;h.device.claimedAudioInterfaces.push_back({2,2});
    h.device.frameBytes=4; h.recovery.nativeStreamGeneration=1;
    h.transfer.running=true;h.transfer.inFlightTransfers=2;h.transfer.streamSource=StreamSource::PlayerPcm;
    assert(h.player.pcmPipeline.configure({{48000,2,2,16,4},{48000,2,2},100,64,2},nullptr));
    h.player.stagedPlayerFrames=4;
    h.transfer.transferUserData.resize(2);h.transfer.transferBuffers.resize(2);
    h.transfer.transferStatuses.resize(2);h.transfer.transferSubmitted={1,1};
    for(int i=0;i<2;++i){
        auto* t=static_cast<libusb_transfer*>(calloc(1,sizeof(libusb_transfer)+2*sizeof(libusb_iso_packet_descriptor)));assert(t);
        transfers[i]=t;h.transfer.transfers.push_back(t);
        auto& data=h.transfer.transferUserData[i];data.handle=&h;data.slot=i;data.generation=1;data.queuedPlayerFrames=2;
        h.transfer.transferBuffers[i].resize(8,0);
        t->user_data=&data;t->buffer=h.transfer.transferBuffers[i].data();t->num_iso_packets=2;t->length=8;t->callback=transferCallback;
        for(int j=0;j<2;++j)t->iso_packet_desc[j].length=4;
    }
    token=registerHandle(session);
    h.transfer.eventThread=std::thread([&]{timeval t{};libusb_handle_events_timeout_completed(h.device.ctx,&t,nullptr);});
    while(!oldEntered.load()) std::this_thread::yield();
    assert(Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseVerified(nullptr,nullptr,token)==CLOSE_CONFIRMED);
    assert(frees==2 && closed==1 && callbacks==2 && eventCalls==2 && cancelled==2 && waiters==0);
    assert(h.player.completedAudioFrames.load()==3 && h.player.pcmPipeline.snapshot().droppedBytes==4);
    assert(status()==CLOSE_CONFIRMED && closeBarrier()==CLOSE_CONFIRMED);
    assert(Java_moe_ouom_neriplayer_core_player_usb_transport_UsbExclusiveNativeBridge_nativeCloseVerified(nullptr,nullptr,token)==CLOSE_CONFIRMED);
    assert(frees==2 && closed==1);
    puts("PASS actual audio stop/callback/close: SUCCESS late cancellation, NOT_FOUND completion race; one waiter, settled before free & close receipt");
}

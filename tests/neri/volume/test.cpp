#include "usb/exclusive/usb_exclusive_session_internal.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdio>
#include <cmath>
namespace neri::usb::exclusive {
    uint8_t makeClassInterfaceRequestType(uint8_t direction) { return direction | 0x21; }
    float hardwareFloorGain(UsbExclusiveHandle*);
    bool restoreHardwareVolume(UsbExclusiveHandle*);
    bool streamResourcesPending(const UsbExclusiveHandle* h) { return !h->transfer.transfers.empty() || h->transfer.eventThread.joinable(); }
    bool streamTransfersOutstanding(const UsbExclusiveHandle* h) { return h->transfer.inFlightTransfers.load() != 0; }
}
extern "C" int __android_log_print(int, const char*, const char*, ...) { return 0; }
static int sets, reads, failChannel;
static int16_t levels[3];
extern "C" int LIBUSB_CALL libusb_control_transfer(
        libusb_device_handle*, uint8_t type, uint8_t request, uint16_t value, uint16_t,
        unsigned char* data, uint16_t length, unsigned int) {
    assert(length == 2 && request == 1 && (value >> 8) == 2);
    int ch = value & 255;
    assert(ch < 3);
    if (type == 0x21) {
        ++sets;
        levels[ch] = neri::usb::control::decodeLittleEndianInt16(data);
    } else {
        assert(type == 0xa1);
        ++reads;
        if (ch == failChannel) return 1;
        neri::usb::control::encodeLittleEndianInt16(levels[ch], data);
    }
    return 2;
}
using namespace neri::usb::exclusive;
static void liveControls() {
    UsbExclusiveHandle h;
    h.device.devh = reinterpret_cast<libusb_device_handle*>(&h);
    h.device.uacVersion = 2;
    auto& state = h.featureUnits;
    state.active = true;
    state.interfaceNumber = 0;
    for (int ch : {1, 2}) {
        neri::usb::control::FeatureUnitControl ctrl { 2, ch, 2 };
        state.hardwareVolume.push_back({ctrl, static_cast<int16_t>((ch == 1 ? -20 : -30) * 256), 0, 256});
        state.restore.push_back({ctrl, 0});
    }
    assert(std::abs(hardwareFloorGain(&h) - .1f) < 1e-6);
    h.transfer.running.store(true);
    assert(setHardwareVolumeFraction(&h, .5f) && sets == 2 && reads == 2);
    assert(setHardwareVolumeFraction(&h, .5f) && sets == 2 && reads == 4);
    assert(setHardwareVolumeFraction(&h, .1f) && sets == 4 && reads == 6);
    assert(levels[1] == -20 * 256 && levels[2] == -30 * 256);
    assert(h.transfer.running.load() && !h.player.focusMuted.load());
    failChannel = 2;
    assert(!setHardwareVolumeFraction(&h, .4f) && sets == 6 && reads == 8);
    assert(h.player.focusMuted.load() && h.player.pcmPipeline.targetMuted());
    assert(state.modified && state.appliedFraction < 0 && levels[1] < 0 && levels[2] < 0);
    assert(!restoreHardwareVolume(&h) && sets == 6);
    h.transfer.running.store(false);
    h.transfer.inFlightTransfers.store(1);
    assert(!restoreHardwareVolume(&h) && sets == 6);
    h.transfer.inFlightTransfers.store(0);
    h.transfer.transfers.push_back(nullptr);
    assert(!restoreHardwareVolume(&h) && sets == 6);
    h.transfer.transfers.clear();
    failChannel = 0;
    assert(restoreHardwareVolume(&h) && sets == 8 && levels[1] == 0 && levels[2] == 0);
    assert(!state.modified && h.player.focusMuted.load());
    h.device.devh = nullptr;
    puts("Verified live hardware steps, drift readback, failed stereo update stays muted until quiescent restore");
}
int main() {
    liveControls();
    UsbExclusiveHandle h;
    h.device.frameBytes.store(4);
    h.player.playbackEnabled.store(true);
    auto& pipe = h.player.pcmPipeline;
    std::array<uint8_t, 32> replay, out;
    replay.fill(0x27); out.fill(0x55);
    assert(h.player.playerReplayBuffer.push(1, replay.data(), replay.size()));
    assert(pipe.configure({{48000,2,2,16,4},{48000,2,2},100,64,2}, nullptr));
    pipe.setTargetGain(0.0f);
    TransferUserData frame;
    assert(fillPlayerTransfer(&h, &frame, out.data(), out.size()));
    assert(std::all_of(out.begin(),out.end(),[](auto b){return b==0;}));
    assert(frame.queuedPlayerFrames==8 && h.player.stagedPlayerFrames.load()==8);
    assert(h.player.playerReplayBuffer.queuedBytes()==0);
    settlePreparedPlayerFrames(&h,&frame,true);
    assert(h.player.completedAudioFrames.load()==8 && h.player.stagedPlayerFrames.load()==0);
    pipe.setTargetGain(1.0f);
    assert(pipe.configure({{48000,2,2,16,4},{48000,2,2},100,64,2}, nullptr));
    // Initial configure at unity, change to 10% before the first actual transport.
    pipe.setTargetGain(0.1f);
    pipe.armTransportStartRamp();
    std::array<uint8_t,16384> bytes, rendered;
    for(size_t i=0;i<bytes.size();i+=2) { bytes[i]=0x10; bytes[i+1]=0x27; }
    assert(pipe.write(bytes.data(),bytes.size(),nullptr)==bytes.size());
    assert(fillPlayerTransfer(&h,&frame,rendered.data(),rendered.size()));
    int peak=0;
    for(size_t i=0;i<rendered.size();i+=2) peak=std::max(peak,int(rendered[i])+(int(rendered[i+1])<<8));
    std::printf("peak=%d\n",peak); assert(peak==1000);
    puts("Replay mute preserves 8 completions; first-restart gain peak = 1000/10000");
    // Simulate already packed full-gain audio held on pause, then a quieter
    // setting at resume, including bytes past the normal transport ramp.
    pipe.setTargetGain(1.0f);
    pipe.armTransportStartRamp();
    assert(pipe.write(bytes.data(),bytes.size(),nullptr)==bytes.size());
    assert(fillPlayerTransfer(&h,&frame,rendered.data(),rendered.size()));
    assert(h.player.playerReplayBuffer.push(2, bytes.data(), bytes.size()));
    pipe.setTargetGain(0.1f);
    pipe.armTransportStartRamp();
    assert(fillPlayerTransfer(&h,&frame,rendered.data(),rendered.size()));
    peak=0;
    for(size_t i=0;i<rendered.size();i+=2) peak=std::max(peak,int(rendered[i])+(int(rendered[i+1])<<8));
    assert(peak==1000 && frame.queuedPlayerFrames==4096);
    puts("Quieter replay peak <= 1000/10000, with all 4096 replayed frames accounted");
    h.device.frameBytes.store(8);
    pipe.setTargetGain(1.0f);
    assert(pipe.configure({{48000,2,4,32,8},{48000,2,22},100,64,2}, nullptr));
    pipe.armTransportStartRamp();
    std::array<uint8_t, 3840 * 8> ramp {};
    pipe.applyTransportStartRamp(ramp.data(), ramp.size());
    std::array<uint8_t, 8> exact {0x01,0x00,0x00,0x40,0xff,0xff,0xff,0xbf}, actual {};
    assert(h.player.playerReplayBuffer.push(3, exact.data(), exact.size()));
    assert(fillPlayerTransfer(&h,&frame,actual.data(),actual.size()));
    assert(actual == exact && frame.queuedPlayerFrames == 1);
    puts("Int32 replay identity: +1073741825 and -1073741825 preserved after ramp");
}

// Linux, from the repository root (JAVA_HOME points to a JDK):
// g++ -std=c++17 -O2 -Itests/usb_test_stubs -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" tests/usb_drain_test.cpp -pthread -ldl -o /tmp/usb-drain-test
// /tmp/usb-drain-test
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <unistd.h>
#include <cassert>
#include <cstdio>

static int fakeIoctl(int, unsigned long op, void*) {
    assert(op == USBDEVFS_SUBMITURB);
    return 0;
}
static void drainTick(unsigned);
#define ioctl fakeIoctl
#define usleep drainTick
#include "../native/usb_uac_engine.cpp"
#undef usleep
#undef ioctl

// Deterministically schedule the last USB packet *inside* the real nativeStop wait.
// Only ioctl and the completion clock are simulated; packet conversion is production.
static int ticks;
static void drainTick(unsigned micros) {
    assert(micros == 1000 && ++ticks == 1 && !current->paused);
    assert(submitOutUrb(current, 0));
    assert(current->inFlightFrames == 5 && current->outUrbs[0].packetRealFrames[0] == 5);
    current->framesPlayed += current->inFlightFrames.exchange(0);
    current->outUrbs[0].active = false;
}

static void checkTail(float gain, int expected, bool paused = false, bool lost = false) {
    UsbStreamSession s;
    current = &s;
    ticks = 0;
    ++generation;
    uint8_t ring[8 * 4]{}, input[5 * 4]{}, out[6 * 4]{};
    s.ring = ring;
    s.ringCapacityFrames = 8;
    s.ringMask = 7;
    s.readFrames = s.writeFrames = s.playedBase = 6; // last packet wraps the ring
    s.subslotBytes = 2;
    s.validBits = 16;
    s.outFrameBytes = 4;
    s.packetsPerUrb = 1;
    s.framesPerPkt16_16 = 6 * 65536; // one zero-padded frame
    s.outUrbs[0].urb = static_cast<usbdevfs_urb*>(
            calloc(1, sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc)));
    assert(s.outUrbs[0].urb);
    s.outUrbs[0].buffer = out;
    writeLe16(input + 16, 16384);
    writeLe16(input + 18, -16384);
    assert(writePcmInternal(&s, input, sizeof(input), kEncodingPcm16, false) == sizeof(input));
    s.paused = paused;
    s.disconnected = lost;
    Java_com_excent_audioenhancer_UsbNativeBridge_nativeSetSystemGain(nullptr, nullptr, generation, gain);
    Java_com_excent_audioenhancer_UsbNativeBridge_nativeStop(nullptr, nullptr, generation);
    assert(s.paused && ticks == (paused || lost ? 0 : 1));
    assert(readLe16(out + 16) == expected && readLe16(out + 18) == -expected);
    assert(readLe32(out + 20) == 0);
    free(s.outUrbs[0].urb);
    current = nullptr;
}

int main() {
    checkTail(0.f, 0);          // old ordering: mute before drain loses the impulse
    checkTail(.25f, 4096);      // software volume 5/10, squared
    checkTail(1.f, 16384);      // hardware attenuation, digital unity
    checkTail(.25f, 0, true);   // paused: do not submit
    checkTail(.25f, 0, false, true); // disconnected: do not submit
    puts("USB native drain: 5 cases passed");
}

// Run as a desktop executable, or export verifyUsbPcm from a standalone wasm module.
#include "../native/usb_pcm.h"
using namespace usb_pcm;

extern "C" int verifyUsbPcm() {
    const int formats[] = {2, 4, 21, 22};
    const int samples[] = {-32768, 32767, -1, 0, 123, -8192, 16384, -23456};
    uint8_t input[32], output[32];
    for (int encoding : formats) {
        for (int i = 0; i < 8; ++i) {
            int v = samples[i];
            if (encoding == 2) writeLe16(input + 2*i, v);
            if (encoding == 21) writeLe24(input + 3*i, v * 256);
            if (encoding == 22) writeLe32(input + 4*i, v * 65536);
            if (encoding == 4) {
                float f = v / 32768.f;
                __builtin_memcpy(input + 4*i, &f, sizeof(f));
            }
        }
        for (int bytes = 2; bytes <= 4; ++bytes) {
            convertChunkToTarget(input, output, 4, 2, encoding, bytes, 1.f);
            for (int i = 0; i < 8; ++i) {
                uint32_t raw = static_cast<uint32_t>(samples[i]) << (8*(bytes-2));
                for (int j = 0; j < bytes; ++j) {
                    if (output[i*bytes+j] != static_cast<uint8_t>(raw >> (8*j))) return 1;
                }
            }
            preparePacket(output, 8, bytes, bytes*8, 0.f);
            for (int i = 0; i < 8*bytes; ++i) if (output[i] != 0) return 2;
        }
    }
    writeLe32(output, 0x12345678);
    writeLe32(output+4, -1);
    preparePacket(output, 2, 4, 24, 1.f);
    if (readLe32(output) != 0x12345600 || readLe32(output+4) != -256) return 3;
    writeLe32(input, 0x7fc00000);
    writeLe32(input+4, 0x7f800000);
    convertChunkToTarget(input, output, 1, 2, 4, 4, 1.f);
    if (readLe32(output) || readLe32(output+4)) return 4;
    writeLe16(input, 16000);
    writeLe16(input+2, -16000);
    convertChunkToTarget(input, output, 1, 2, 2, 2, .5f);
    preparePacket(output, 2, 2, 16, .25f);
    if (readLe16(output) != 2000 || readLe16(output+2) != -2000) return 5;
    return 0;
}

int main() { return verifyUsbPcm(); }

package com.apple.android.music.playback.renderer;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.audio.AudioSink;
public final class SVAudioRendererV2 {
    public AudioSink audioSink;
    public boolean isSoundCheckEnabled;
    public int decoderOutputNumOfChannels = 2, decoderOutputSampleRate = 96000, decoderOutputBitsPerChannel = 24;
    private void initializeAudioSink(Format format) {}
    public void render(long position, long elapsed) {}
}

package com.google.android.exoplayer2.audio;

import android.media.AudioTrack;
import java.nio.ByteBuffer;
import java.util.function.Consumer;

interface AudioProcessor {}
final class FloatResamplingAudioProcessor implements AudioProcessor {}
final class AudioAttributes {}
final class AudioTrackPositionTracker {
    public void setAudioTrack(AudioTrack track, int encoding, int frame, int size) {}
}

public final class DefaultAudioSink implements AudioSink {
    public Configuration configuration, pendingConfiguration;
    public boolean tunneling;
    public float volume = 1f;
    private void initialize(long time) {}
    public boolean handleBuffer(ByteBuffer input, long time) { return true; }
    public static Consumer<AudioTrack> register;
    public static boolean fail24;
    public static final class Configuration {
        public final int inputPcmFrameSize, inputSampleRate, outputPcmFrameSize, outputSampleRate,
                outputChannelConfig, outputEncoding, bufferSize;
        public final boolean isInputPcm, processingEnabled, canApplyPlaybackParameters;
        private final AudioProcessor[] availableAudioProcessors;
        public Configuration(boolean pcm, int in, int rate, int frame, int out, int mask, int encoding,
                             int size, boolean process, boolean apply, AudioProcessor[] processors) {
            isInputPcm = pcm; inputPcmFrameSize = in; inputSampleRate = rate; outputPcmFrameSize = frame;
            outputSampleRate = out; outputChannelConfig = mask; outputEncoding = encoding; bufferSize = size;
            processingEnabled = process; canApplyPlaybackParameters = apply; availableAudioProcessors = processors;
        }
        public static Configuration stock() {
            return new Configuration(true, 6, 96000, 8, 96000, 12, 4, 192000, true, false,
                    new AudioProcessor[]{new FloatResamplingAudioProcessor()});
        }
        public AudioTrack buildAudioTrack(boolean tunneling, AudioAttributes attrs, int id) {
            if (outputEncoding == 21 && fail24) throw new IllegalStateException("no PCM24");
            if (outputEncoding == 21 && (availableAudioProcessors.length != 0 || id != 73))
                throw new AssertionError("processors or session");
            AudioTrack track = new AudioTrack(outputSampleRate, outputEncoding);
            if (register != null) register.accept(track);
            return track;
        }
        public boolean canReuseAudioTrack(Configuration other) { return outputEncoding == other.outputEncoding; }
    }
}

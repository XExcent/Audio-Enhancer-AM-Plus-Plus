package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginChain;
import dev.amenhancer.plugin.api.PluginInterceptor;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

/** One instance per converted AudioTrack, shared between both ByteBuffer write overloads. */
final class UsbWriteInterceptor implements PluginInterceptor {
    final UsbPcmConverter.Mode mode;
    private final ThreadLocal<Boolean> writing = new ThreadLocal<>();
    private final AtomicReference<ByteBuffer> scratch = new AtomicReference<>();

    UsbWriteInterceptor(UsbPcmConverter.Mode mode) {
        this.mode = mode;
    }

    @Override public Object intercept(PluginChain chain) throws Throwable {
        // AudioTrack can delegate to another hooked overload on the same thread.
        if (writing.get() != null || mode == UsbPcmConverter.Mode.NONE) return chain.proceed();
        Object[] args = chain.getArgs();
        if (!(args[0] instanceof ByteBuffer) || !(args[1] instanceof Integer)) return chain.proceed();
        ByteBuffer source = (ByteBuffer) args[0];
        int requested = Math.min((Integer) args[1], source.remaining());
        if (requested <= 0) return chain.proceed();
        int start = source.position();

        // A concurrent write must not overwrite a buffer still being consumed downstream.
        ByteBuffer output = UsbPcmConverter.convert(mode, source, requested, scratch.getAndSet(null));
        args[0] = output;
        args[1] = output.remaining();
        writing.set(Boolean.TRUE);
        try {
            int written = (Integer) chain.proceed(args);
            if (written <= 0) return written;
            int consumed = UsbPcmConverter.consumedInputBytes(mode, written, requested);
            source.position(Math.min(source.limit(), start + consumed));
            return consumed;
        } finally {
            writing.remove();
            scratch.compareAndSet(null, output);
        }
    }
}

package com.excent.audioenhancer.host;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;

public final class NetworkSubscription {
    private NetworkSubscription() {}

    public static AutoCloseable watch(Context context, Runnable refresh) {
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            if (manager == null) return null;
            ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { refresh.run(); }
                @Override public void onLost(Network network) { refresh.run(); }
            };
            manager.registerDefaultNetworkCallback(callback, new Handler(Looper.getMainLooper()));
            return () -> manager.unregisterNetworkCallback(callback);
        } catch (RuntimeException | LinkageError ignored) {
            return null; // The host may lack ACCESS_NETWORK_STATE. Selection events still refresh the scene.
        }
    }
}

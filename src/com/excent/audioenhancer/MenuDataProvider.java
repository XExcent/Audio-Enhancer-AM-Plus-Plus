package com.excent.audioenhancer;

/**
 * Supplies the latest ordered candidates, actual rendered format, and auto-takeover runtime state
 * for the current playback item.
 */
public interface MenuDataProvider {
    MenuPlaybackSnapshot currentSnapshot();
}

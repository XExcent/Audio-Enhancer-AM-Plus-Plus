package com.excent.audioenhancer;

import android.content.Context;

/**
 * Delegate implemented by the coordinator to perform single-play track selection,
 * temporary takeover opt-out, optional settings redirection, and material exhaustion reporting.
 */
public interface MenuActionDelegate {
    /**
     * Called when the user selects one of the ordered candidates for the current playback.
     */
    MenuActionResult onSelectCandidate(long sessionId, MenuTrackCandidate candidate);

    /**
     * Called when the user opts out of automatic quality takeover for the current playback only.
     */
    MenuActionResult onExitTakeoverForCurrentPlay(long sessionId);

    /**
     * Called when the user clicks the native "Settings" action inside the short-press menu.
     * Return true if handled by the coordinator; return false to invoke Apple Music 1626 native
     * audio-quality settings navigation (M9.p.a(context, R.id.settings_audio_quality)).
     */
    default boolean onOpenAudioQualitySettings(Context hostContext) {
        return false;
    }

    /**
     * Called when all three material tiers (AM++ bottom bar glass, Miuix menu material,
     * Apple Music / AM++ bottom bar) are unavailable at runtime so the coordinator can report
     * or approve an alternative.
     */
    default void onMaterialFallbackExhausted(String reason) {
    }
}

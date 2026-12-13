package com.excent.audioenhancer.atmos

/**
 * The track after the one playing, received ahead of time the way that one is: a stream
 * that grows while its asset downloads and decrypts. When its turn comes it is handed over
 * as it is, in part or whole, so that no track is ever waited for as a whole or asked for
 * twice.
 *
 * Bookkeeping over track ids and flags only, without Android, so that it runs in desktop
 * checks. The caller opens the streams and closes whatever this class hands back.
 */
internal class AtmosPrefetch {
    /** The stream received ahead of time, while it is wanted. */
    @Volatile
    var stream: AtmosTrackStream? = null
        private set

    /** True while [trackId] is received here and may still arrive: there is nothing to start again. */
    @Synchronized
    fun receiving(trackId: String): Boolean {
        val current = stream
        return current != null && current.trackId == trackId && !current.complete && !current.cancelled.get()
    }

    /** Keeps [opened], received for [trackId]. Returns the stream it replaces, to be closed, or null. */
    @Synchronized
    fun keep(trackId: String, opened: AtmosTrackStream): AtmosTrackStream? {
        require(opened.trackId == trackId) { "预取的曲目不符" }
        val before = stream
        stream = opened
        return before?.takeIf { it !== opened }
    }

    /**
     * Hands over the stream received for [trackId], or returns null when there is none.
     * Without a [trackId] whatever is here is handed over, for when nothing of it is wanted
     * any more. A stream that failed or was closed is handed over like any other: it is
     * gone from here either way, and the caller lets it go.
     */
    @Synchronized
    @JvmOverloads
    fun release(trackId: String? = null): AtmosTrackStream? {
        val current = stream ?: return null
        if (trackId != null && current.trackId != trackId) return null
        stream = null
        return current
    }

    /**
     * The stream to let go of now, or null while it is still wanted. Not wanted any more:
     * one that is over, arrived whole (the cache holds its asset from then on, so its
     * samples are not needed) or failed (its track is asked for again when it plays), one
     * that was closed, or one for a track that is neither [currentId] nor [nextId]. A host
     * that is not known ([currentId] null) puts no track elsewhere.
     */
    @Synchronized
    fun unwanted(currentId: String?, nextId: String?): AtmosTrackStream? {
        val current = stream ?: return null
        val over = current.complete || current.cancelled.get()
        val elsewhere = currentId != null && current.trackId != currentId && current.trackId != nextId
        if (!over && !elsewhere) return null
        stream = null
        return current
    }
}

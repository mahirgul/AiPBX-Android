package com.mhrgl.aipbx.ui

/** Policy for a voice call. The observed output is never a user command. */
internal class VoiceRoute {
    var requestedSpeaker = false
        private set
    var displayedSpeaker = false
        private set
    var activeSince: Long? = null
        private set
    private var lastWrite: Long? = null
    private var restores = 0

    fun request(on: Boolean) {
        requestedSpeaker = on
        displayedSpeaker = on
    }

    fun observe(speaker: Boolean, pending: Boolean) {
        if (!pending) displayedSpeaker = speaker
    }

    fun failed() {
        // A failed speaker-on must not unexpectedly switch on later.
        requestedSpeaker = false
    }

    fun activate(now: Long): Boolean {
        if (activeSince != null) return false
        activeSince = now
        return true
    }

    fun pause() {
        activeSince = null
        lastWrite = null
        restores = 0
    }

    /** Read the actual output again before each correction. Never write in a loop. */
    fun recover(
        now: Long,
        speaker: Boolean,
        privateAvailable: Boolean,
        pending: Boolean,
        video: Boolean
    ): Boolean {
        val start = activeSince ?: return false
        if (video || requestedSpeaker || pending || !speaker || !privateAvailable) return false
        // Keep the first output start free of route writes. Cover the observed
        // switch ~1.4 s after ACTIVE, with one more chance for a delayed change.
        if (now - start !in 300L..5000L || restores >= 2) return false
        if (lastWrite?.let { now - it < 1100 } == true) return false
        restores++
        lastWrite = now
        return true
    }
}

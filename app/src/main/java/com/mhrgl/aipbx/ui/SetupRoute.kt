package com.mhrgl.aipbx.ui

/**
 * Early call-setup audio routing policy for Android 12+ (API 31+).
 *
 * Ensures the built-in earpiece is explicitly requested once at audio focus
 * (even when Android already reports it passively), allows at most one
 * restoration if an unsolicited loudspeaker switch happens before media opens,
 * and defers locally generated ringback while an unrequested speaker or unknown
 * route is active. A manual speaker selection or active media permanently stops it.
 */
internal class SetupRoute(private val enabled: Boolean) {
    private var pinned = false
    private var retried = false
    private var stopped = false

    fun shouldPin(atFocus: Boolean, earpiece: Boolean): Boolean {
        if (!enabled || stopped || pinned || !atFocus || !earpiece) return false
        pinned = true
        return true
    }

    fun restoreIfNeeded(connecting: Boolean, stillSpeaker: Boolean): Boolean {
        if (!pinned || stopped || retried || !connecting || !stillSpeaker) return false
        retried = true
        return true
    }

    fun waitForPrivateRoute(userSpeaker: Boolean, externalOrUnknown: Boolean): Boolean =
        enabled && !stopped && !userSpeaker && externalOrUnknown

    fun stop() {
        stopped = true
    }
}

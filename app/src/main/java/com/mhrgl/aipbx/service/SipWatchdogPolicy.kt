package com.mhrgl.aipbx.service

import com.mhrgl.aipbx.model.CallStatus
import com.mhrgl.aipbx.model.ConnectionStatus

/**
 * Pure decision policy for the SIP watchdog and reconnect loop.
 *
 * Keeps watchdog cooldowns, in-flight REGISTER deduplication, and reconnect
 * guards testable on the JVM without Android framework dependencies.
 */
object SipWatchdogPolicy {

    /**
     * Skip forcing another REGISTER when a successful registration/refresh was
     * confirmed more recently than this (half of the 2-minute watchdog period).
     */
    const val MIN_REGISTER_REFRESH_INTERVAL_MS = 60_000L

    enum class WatchdogAction {
        CONNECT,
        WAIT_CONNECTING,
        FORCE_REGISTER,
        SKIP_RECENT_REGISTER,
        SKIP_REFRESH_IN_FLIGHT
    }

    fun decideAction(
        isEngineReady: Boolean,
        connectionStatus: ConnectionStatus,
        nowElapsedMs: Long,
        notRegisteredSinceMs: Long,
        lastRegisteredMs: Long,
        refreshForcedAtMs: Long,
        connectingTimeoutMs: Long,
        registerAnswerTimeoutMs: Long
    ): WatchdogAction {
        if (!isEngineReady) return WatchdogAction.CONNECT
        return when (connectionStatus) {
            ConnectionStatus.DISCONNECTED -> WatchdogAction.CONNECT
            ConnectionStatus.CONNECTING -> {
                if (notRegisteredSinceMs > 0L && nowElapsedMs - notRegisteredSinceMs > connectingTimeoutMs) {
                    WatchdogAction.CONNECT
                } else {
                    WatchdogAction.WAIT_CONNECTING
                }
            }
            ConnectionStatus.CONNECTED -> {
                val refreshInFlight = refreshForcedAtMs > 0L &&
                    refreshForcedAtMs > lastRegisteredMs &&
                    nowElapsedMs - refreshForcedAtMs < registerAnswerTimeoutMs
                if (refreshInFlight) {
                    WatchdogAction.SKIP_REFRESH_IN_FLIGHT
                } else if (lastRegisteredMs > 0L && nowElapsedMs - lastRegisteredMs < MIN_REGISTER_REFRESH_INTERVAL_MS) {
                    WatchdogAction.SKIP_RECENT_REGISTER
                } else {
                    WatchdogAction.FORCE_REGISTER
                }
            }
        }
    }

    /**
     * A delayed reconnect timer must only fire when the engine is genuinely
     * DISCONNECTED and not already restarting itself; killing an active
     * CONNECTING handshake causes an exponential backoff disconnect storm.
     */
    fun shouldRunScheduledReconnect(
        isLoggedIn: Boolean,
        isNetworkAvailable: Boolean,
        connectionStatus: ConnectionStatus,
        isRestarting: Boolean
    ): Boolean = isLoggedIn &&
        isNetworkAvailable &&
        connectionStatus == ConnectionStatus.DISCONNECTED &&
        !isRestarting

    fun shouldRestartOnUnansweredRegister(
        isLoggedIn: Boolean,
        isNetworkAvailable: Boolean,
        callStatus: CallStatus,
        connectionStatus: ConnectionStatus,
        lastRegisteredMs: Long,
        refreshForcedAtMs: Long
    ): Boolean = refreshForcedAtMs > 0L &&
        isLoggedIn &&
        isNetworkAvailable &&
        !BackgroundModePolicy.isCallBusy(callStatus) &&
        connectionStatus == ConnectionStatus.CONNECTED &&
        lastRegisteredMs < refreshForcedAtMs
}

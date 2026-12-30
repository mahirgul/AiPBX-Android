package com.mhrgl.aipbx.ui

/**
 * Tracks a user's manual speaker toggle separately from the device Android
 * actually reports via AudioManager.getCommunicationDevice().
 *
 * - Settles immediately when an observed callback matches the requested state.
 * - Grants one extra wait cycle (without clearing communication device) when a
 *   Bluetooth headset route is still negotiating.
 * - Allows at most one explicit clear-and-reapply retry if speakerphone stays
 *   stuck on when a private device (earpiece / headset) is available.
 * - Never forces speakerphone on and never loops on speaker-only devices.
 */
internal class ManualOutput {
    enum class Action { IGNORE, MATCH, WAIT_BLUETOOTH, RETRY_PRIVATE, FAILED }

    var revision: Long = 0L
        private set
    var speaker: Boolean? = null
        private set
    private var waitedForBluetooth = false
    private var retried = false

    fun begin(on: Boolean): Long {
        revision++
        speaker = on
        waitedForBluetooth = false
        retried = false
        return revision
    }

    fun cancel() {
        revision++
        speaker = null
        waitedForBluetooth = false
        retried = false
    }

    /**
     * Called when Android reports a communication device change.
     * Returns true and settles the pending transition when the reported state
     * matches the user's requested state.
     */
    fun observe(activeSpeaker: Boolean?): Boolean {
        val requested = speaker ?: return false
        if (activeSpeaker == requested) {
            cancel()
            return true
        }
        return false
    }

    /**
     * Evaluates a scheduled verification check for [ticket].
     *
     * @param activeSpeaker Whether Android currently reports the loudspeaker (`null` if unknown).
     * @param privateDeviceAvailable Whether an earpiece or headset is available in communication devices.
     * @param bluetoothTarget Whether the preferred private target is a Bluetooth headset whose SCO/BLE
     *   handshake may need longer than the initial check window.
     */
    fun check(
        ticket: Long,
        activeSpeaker: Boolean?,
        privateDeviceAvailable: Boolean,
        bluetoothTarget: Boolean = false
    ): Action {
        val requested = speaker ?: return Action.IGNORE
        if (ticket != revision) return Action.IGNORE
        if (activeSpeaker == requested) {
            cancel()
            return Action.MATCH
        }
        if (!requested && activeSpeaker == true) {
            if (bluetoothTarget && !waitedForBluetooth) {
                waitedForBluetooth = true
                return Action.WAIT_BLUETOOTH
            }
            if (privateDeviceAvailable && !retried) {
                retried = true
                return Action.RETRY_PRIVATE
            }
        }
        cancel()
        return Action.FAILED
    }
}

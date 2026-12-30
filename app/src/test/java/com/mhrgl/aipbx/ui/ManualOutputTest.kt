package com.mhrgl.aipbx.ui

import com.mhrgl.aipbx.ui.ManualOutput.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualOutputTest {

    @Test
    fun oneRetryOnlyAfterActualSpeakerPersists() {
        val m = ManualOutput()
        val t = m.begin(false)
        assertEquals(Action.RETRY_PRIVATE, m.check(t, activeSpeaker = true, privateDeviceAvailable = true))
        assertEquals(Action.FAILED, m.check(t, activeSpeaker = true, privateDeviceAvailable = true))
        assertEquals(Action.IGNORE, m.check(t, activeSpeaker = true, privateDeviceAvailable = true))
        assertNull(m.speaker)
    }

    @Test
    fun successDoesNotCauseAnotherWrite() {
        val m = ManualOutput()
        val t = m.begin(false)
        assertEquals(Action.MATCH, m.check(t, activeSpeaker = false, privateDeviceAvailable = true))
        assertEquals(Action.IGNORE, m.check(t, activeSpeaker = true, privateDeviceAvailable = true))
    }

    @Test
    fun retryCanSucceed() {
        val m = ManualOutput()
        val t = m.begin(false)
        assertEquals(Action.RETRY_PRIVATE, m.check(t, activeSpeaker = true, privateDeviceAvailable = true))
        assertEquals(Action.MATCH, m.check(t, activeSpeaker = false, privateDeviceAvailable = true))
    }

    @Test
    fun observeSettlesImmediatelyOnMatchingRoute() {
        val m = ManualOutput()
        val t = m.begin(false)
        assertFalse(m.observe(activeSpeaker = true))
        assertFalse(m.observe(activeSpeaker = null))
        assertEquals(false, m.speaker)
        assertTrue(m.observe(activeSpeaker = false))
        assertNull(m.speaker)
        assertEquals(Action.IGNORE, m.check(t, activeSpeaker = true, privateDeviceAvailable = true))
    }

    @Test
    fun bluetoothTargetWaitsOnceBeforeClearingAndRetrying() {
        val m = ManualOutput()
        val t = m.begin(false)
        assertEquals(
            Action.WAIT_BLUETOOTH,
            m.check(t, activeSpeaker = true, privateDeviceAvailable = true, bluetoothTarget = true)
        )
        assertEquals(
            Action.RETRY_PRIVATE,
            m.check(t, activeSpeaker = true, privateDeviceAvailable = true, bluetoothTarget = true)
        )
        assertEquals(
            Action.MATCH,
            m.check(t, activeSpeaker = false, privateDeviceAvailable = true, bluetoothTarget = true)
        )
    }

    @Test
    fun laterButtonWins() {
        val m = ManualOutput()
        val first = m.begin(false)
        val next = m.begin(true)
        assertEquals(Action.IGNORE, m.check(first, activeSpeaker = true, privateDeviceAvailable = true))
        assertEquals(Action.MATCH, m.check(next, activeSpeaker = true, privateDeviceAvailable = true))
    }

    @Test
    fun endingOrHoldingCancelsPendingRetry() {
        val m = ManualOutput()
        val first = m.begin(false)
        assertEquals(Action.RETRY_PRIVATE, m.check(first, activeSpeaker = true, privateDeviceAvailable = true))
        m.cancel()
        assertEquals(Action.IGNORE, m.check(first, activeSpeaker = true, privateDeviceAvailable = true))
    }

    @Test
    fun noGuessedOutputOrSpeakerRetry() {
        val m = ManualOutput()
        assertEquals(Action.FAILED, m.check(m.begin(false), activeSpeaker = null, privateDeviceAvailable = true))
        assertEquals(Action.FAILED, m.check(m.begin(false), activeSpeaker = true, privateDeviceAvailable = false))
        assertEquals(Action.FAILED, m.check(m.begin(true), activeSpeaker = false, privateDeviceAvailable = true))
        assertEquals(Action.MATCH, m.check(m.begin(false), activeSpeaker = false, privateDeviceAvailable = false))
    }
}

package com.mhrgl.aipbx.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupRouteTest {

    @Test
    fun disabledPolicyNeverWritesOrDefers() {
        val policy = SetupRoute(false)
        assertFalse(policy.shouldPin(atFocus = true, earpiece = true))
        assertFalse(policy.restoreIfNeeded(connecting = true, stillSpeaker = true))
        assertFalse(policy.waitForPrivateRoute(userSpeaker = false, externalOrUnknown = true))
    }

    @Test
    fun onlyOneExplicitEarpiecePinAtFocus() {
        val policy = SetupRoute(true)
        assertFalse(policy.shouldPin(atFocus = false, earpiece = true))
        assertFalse(policy.shouldPin(atFocus = true, earpiece = false))
        assertTrue(policy.shouldPin(atFocus = true, earpiece = true))
        assertFalse(policy.shouldPin(atFocus = true, earpiece = true))
    }

    @Test
    fun noRestorationWithoutPriorEarpiecePin() {
        val policy = SetupRoute(true)
        assertFalse(policy.shouldPin(atFocus = true, earpiece = false))
        assertFalse(policy.restoreIfNeeded(connecting = true, stillSpeaker = true))
    }

    @Test
    fun rejectLateOrStaleEventsAndBoundRestorationToOnce() {
        val policy = SetupRoute(true)
        assertTrue(policy.shouldPin(atFocus = true, earpiece = true))
        assertFalse(policy.restoreIfNeeded(connecting = false, stillSpeaker = true))
        assertFalse(policy.restoreIfNeeded(connecting = true, stillSpeaker = false))
        assertTrue(policy.restoreIfNeeded(connecting = true, stillSpeaker = true))
        assertFalse(policy.restoreIfNeeded(connecting = true, stillSpeaker = true))
    }

    @Test
    fun userOrCallTransitionStopsAutomaticRouting() {
        val policy = SetupRoute(true)
        assertTrue(policy.shouldPin(atFocus = true, earpiece = true))
        policy.stop()
        assertFalse(policy.restoreIfNeeded(connecting = true, stillSpeaker = true))
        assertFalse(policy.waitForPrivateRoute(userSpeaker = false, externalOrUnknown = true))
        assertFalse(policy.shouldPin(atFocus = true, earpiece = true))
    }

    @Test
    fun waitForPrivateRouteOnlyOnUnrequestedSpeakerOrUnknown() {
        val policy = SetupRoute(true)
        assertTrue(policy.waitForPrivateRoute(userSpeaker = false, externalOrUnknown = true))
        assertFalse(policy.waitForPrivateRoute(userSpeaker = true, externalOrUnknown = true))
        assertFalse(policy.waitForPrivateRoute(userSpeaker = false, externalOrUnknown = false))
    }
}

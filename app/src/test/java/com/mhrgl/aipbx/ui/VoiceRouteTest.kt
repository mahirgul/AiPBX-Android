package com.mhrgl.aipbx.ui

import org.junit.Assert.*
import org.junit.Test

class VoiceRouteTest {
    private val route = VoiceRoute()
    private fun checkAt(
        t: Long,
        speaker: Boolean = true,
        target: Boolean = true,
        pending: Boolean = false,
        video: Boolean = false
    ) = route.recover(t, speaker, target, pending, video)

    @Test
    fun earlyAndroidSwitchDoesNotCancelEarpieceRestoration() {
        val early = SetupRoute(true)
        assertTrue(early.shouldPin(true, true))
        route.observe(true, false)
        assertTrue(route.displayedSpeaker)
        assertFalse(route.requestedSpeaker)
        assertTrue(early.waitForPrivateRoute(route.requestedSpeaker, true))
        assertTrue(early.restoreIfNeeded(true, route.displayedSpeaker))
        assertFalse(early.restoreIfNeeded(true, true))
    }

    @Test
    fun delayedPostAnswerChangesAreRecovered() {
        for (delta in listOf(350L, 1450L, 4500L)) {
            val p = VoiceRoute()
            p.activate(4000L)
            p.observe(true, false)
            assertTrue(p.recover(4000L + delta, true, true, false, false))
            p.observe(false, false)
            assertFalse(p.displayedSpeaker)
        }
    }

    @Test
    fun noWriteOnStartOrAfterWindow() {
        assertFalse(checkAt(1000))
        route.activate(1000)
        assertFalse(checkAt(1299))
        assertTrue(checkAt(1300))
        assertFalse(checkAt(6001))
    }

    @Test
    fun privateDeviceAndPendingChangesAreRespected() {
        route.activate(0)
        assertFalse(checkAt(1000, speaker = false))
        assertFalse(checkAt(1100, target = false))
        assertFalse(checkAt(1200, pending = true))
        assertFalse(checkAt(1300, video = true))
        assertTrue(checkAt(1400))
    }

    @Test
    fun boundRetriesAndDoNotRestartOnDuplicateActive() {
        route.activate(0)
        assertTrue(checkAt(400))
        assertFalse(checkAt(1499))
        assertTrue(checkAt(1500))
        assertFalse(route.activate(3300))
        assertFalse(checkAt(3500))
    }

    @Test
    fun explicitSpeakerBeforeAnswerSurvivesActivationAndResume() {
        route.request(true)
        route.observe(false, true)
        assertTrue(route.displayedSpeaker)
        route.activate(0)
        assertFalse(checkAt(1800))
        route.pause()
        route.activate(6000)
        assertFalse(checkAt(7450))
    }

    @Test
    fun manualReturnAndStaleCallback() {
        route.activate(0)
        route.request(true)
        route.request(false)
        route.observe(true, true)
        assertFalse(route.displayedSpeaker)
        assertFalse(checkAt(1300, pending = true))
        route.observe(false, false)
        assertFalse(checkAt(1800, speaker = false))
    }

    @Test
    fun pauseCancelsProtectionAndResumeStartsFreshWindow() {
        route.activate(0)
        assertTrue(checkAt(800))
        route.pause()
        assertFalse(checkAt(2000))
        assertTrue(route.activate(12000))
        assertTrue(checkAt(13450))
    }

    @Test
    fun failedSpeakerOnDoesNotBecomePermanent() {
        route.request(true)
        route.failed()
        route.observe(false, false)
        assertFalse(route.requestedSpeaker)
        assertFalse(route.displayedSpeaker)
    }

    @Test
    fun sessionDoesNotInheritPreviousPreference() {
        route.request(true)
        val next = VoiceRoute()
        assertFalse(next.requestedSpeaker)
        assertFalse(next.displayedSpeaker)
    }
}

package com.mhrgl.aipbx

import com.mhrgl.aipbx.data.AuthSession
import com.mhrgl.aipbx.model.PushConfig
import com.mhrgl.aipbx.service.FcmHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FcmHelperTest {

    @Test
    fun hasValidTokenRejectsEmptyAndPlaceholderTokens() {
        assertFalse(FcmHelper.hasValidToken(null))
        assertFalse(FcmHelper.hasValidToken(""))
        assertFalse(FcmHelper.hasValidToken("   "))
        assertFalse(FcmHelper.hasValidToken("device_12345"))
        assertFalse(FcmHelper.hasValidToken("test_token"))
        assertTrue(FcmHelper.hasValidToken("sample-fcm-registration-token"))
    }

    @Test
    fun isFcmConfiguredRequiresEnabledFcmProviderAndCoreCredentials() {
        assertFalse(FcmHelper.isFcmConfigured(null))
        assertFalse(
            FcmHelper.isFcmConfigured(
                PushConfig(
                    enabled = false,
                    provider = "fcm",
                    fcmProjectId = "proj",
                    fcmAppId = "1:1:android:abc",
                    fcmApiKey = "sample-api-key"
                )
            )
        )
        assertFalse(
            FcmHelper.isFcmConfigured(
                PushConfig(
                    enabled = true,
                    provider = "none",
                    fcmProjectId = "proj",
                    fcmAppId = "1:1:android:abc",
                    fcmApiKey = "sample-api-key"
                )
            )
        )
        assertFalse(
            FcmHelper.isFcmConfigured(
                PushConfig(
                    enabled = true,
                    provider = "fcm",
                    fcmProjectId = "proj",
                    fcmAppId = "",
                    fcmApiKey = "sample-api-key"
                )
            )
        )
        assertTrue(
            FcmHelper.isFcmConfigured(
                PushConfig(
                    enabled = true,
                    provider = "fcm",
                    fcmProjectId = "proj",
                    fcmAppId = "1:1:android:abc",
                    fcmApiKey = "sample-api-key"
                )
            )
        )
    }

    @Test
    fun statusListenersAreNotifiedAndCleanlyRemoved() {
        var calls = 0
        val listener: () -> Unit = { calls++ }
        FcmHelper.addStatusListener(listener)
        try {
            FcmHelper.notifyStatusChanged()
            assertEquals(1, calls)
            FcmHelper.removeStatusListener(listener)
            FcmHelper.notifyStatusChanged()
            assertEquals(1, calls)
        } finally {
            FcmHelper.removeStatusListener(listener)
        }
    }

    @Test
    fun registrationKeyDistinguishesSessionsAndTokens() {
        val s1 = AuthSession("https://pbx.example", "tok1", 1)
        val s2 = AuthSession("https://pbx.example", "tok1", 2)
        val k1 = FcmHelper.registrationKey(s1, "fcm-aaa")
        val k1Trim = FcmHelper.registrationKey(s1, "  fcm-aaa ")
        val k2 = FcmHelper.registrationKey(s2, "fcm-aaa")
        val k3 = FcmHelper.registrationKey(s1, "fcm-bbb")
        assertEquals(k1, k1Trim)
        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
    }
}

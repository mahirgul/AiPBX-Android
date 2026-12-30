package com.mhrgl.aipbx.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiagnosticLogStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizeMasksTokensPasswordsAndAuthHeaders() {
        val raw = """
            Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secretpayload
            sip_password=SuperSecret123 token="abc999xyz" {"credential":"turnPass99"}
        """.trimIndent()
        val sanitized = DiagnosticLogBuffer.sanitize(raw)
        assertFalse("Bearer token must be redacted: $sanitized", sanitized.contains("secretpayload"))
        assertFalse("SIP password must be redacted: $sanitized", sanitized.contains("SuperSecret123"))
        assertFalse("Quoted token must be redacted: $sanitized", sanitized.contains("abc999xyz"))
        assertFalse("JSON credential must be redacted: $sanitized", sanitized.contains("turnPass99"))
        assertFalse("Newlines must be flattened", sanitized.contains('\n'))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun rollingFilePersistsAcrossRestartsAndRotatesAtSizeCap() {
        val logFile = File(tempFolder.root, "logs/aipbx_runtime.log")
        val writer1 = DiagnosticLogBuffer(logFile = logFile, maxMemoryLines = 50, maxFileBytes = 512L)
        for (i in 1..40) {
            writer1.append('I', "PbxService", "Event number $i with diagnostic payload")
        }
        writer1.flushPendingWrites()

        assertTrue("Primary log file should exist", logFile.isFile)
        assertTrue("Rotated backup file should exist after crossing maxFileBytes", DiagnosticLogBuffer.rotatedFile(logFile).isFile)

        // Simulate a fresh process restart reading from disk
        val readerAfterRestart = DiagnosticLogBuffer(logFile = logFile, maxMemoryLines = 50, maxFileBytes = 512L)
        val lines = readerAfterRestart.readRecentLines(maxLines = 15)
        assertEquals(15, lines.size)
        assertTrue("Latest event should be present", lines.last().contains("Event number 40"))
    }

    @Test
    fun detectVendorLogcatSuppressionRecognizesHonorHksAndEmptyOutput() {
        val honorLogcat = "--------- beginning of (HKS)1CE38F3C3F0D9C2F73B85C2A093EF93D500B5723A0CFA47FE2502ADA7BE1D567(HKE)\n"
        val notice = DiagnosticLogBuffer.detectVendorLogcatSuppression(honorLogcat)
        assertNotNull(notice)
        assertTrue(notice!!.contains("Honor/Huawei"))

        val headerOnly = "--------- beginning of main\n--------- beginning of system\n"
        assertNotNull(DiagnosticLogBuffer.detectVendorLogcatSuppression(headerOnly))

        val normalLogcat = "--------- beginning of main\n12-20 23:20:01.100 I/PbxService: SIP connected\n"
        assertNull(DiagnosticLogBuffer.detectVendorLogcatSuppression(normalLogcat))
    }

    @Test
    fun formatExitReasonMapsKnownAndroidCodes() {
        assertEquals("CRASH", DiagnosticLogBuffer.formatExitReason(4))
        assertEquals("ANR", DiagnosticLogBuffer.formatExitReason(6))
        assertEquals("LOW_MEMORY", DiagnosticLogBuffer.formatExitReason(3))
        assertEquals("FREEZER", DiagnosticLogBuffer.formatExitReason(14))
        assertTrue(DiagnosticLogBuffer.formatExitReason(13).startsWith("OTHER"))
    }
}

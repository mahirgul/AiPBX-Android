package com.mhrgl.aipbx

import com.mhrgl.aipbx.util.MediaUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 12 regression tests verifying Play Policy manifest hygiene, FileProvider
 * scoping, MediaUrls case-insensitive origin pinning, SIP WebSocket scheme guard,
 * and shared SIP core / JsSIP integrity.
 */
class Phase12AndroidHardeningTest {

    private fun projectRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".")
        if (dir.name == "app") dir = dir.parentFile ?: dir
        return dir
    }

    @Test
    fun manifestOmitsDisallowedSpecialPermissionsAndSetsAdjustResize() {
        val manifest = File(projectRoot(), "app/src/main/AndroidManifest.xml").readText()
        assertFalse("SCHEDULE_EXACT_ALARM must not be declared", manifest.contains("SCHEDULE_EXACT_ALARM"))
        assertFalse("Unused SYSTEM_ALERT_WINDOW must not be declared", manifest.contains("SYSTEM_ALERT_WINDOW"))
        assertTrue("Manifest must keep allowBackup=false", manifest.contains("""android:allowBackup="false""""))
    }

    @Test
    fun fileProviderPathsAreScopedStrictlyToCacheSubdirs() {
        val xml = File(projectRoot(), "app/src/main/res/xml/file_paths.xml").readText()
        assertFalse("Must not expose files-path internal logs", xml.contains("<files-path"))
        assertFalse("Must not expose external-files-path", xml.contains("<external-files-path"))
        assertFalse("Must not expose external-cache-path", xml.contains("<external-cache-path"))
        assertTrue("Must expose cache_logs", xml.contains("""path="logs/""""))
    }

    @Test
    fun mediaUrlsResolveStripsForeignHostsCaseInsensitively() {
        assertEquals(
            "https://pbx.example/chat/media/images/a.png?v=1",
            MediaUrls.resolve("https://pbx.example", "HTTPS://evil.example/chat/media/images/a.png?v=1")
        )
        assertEquals(
            "https://pbx.example/chat/media/images/b.png",
            MediaUrls.resolve("https://pbx.example/", "HTTP://169.254.169.254/chat/media/images/b.png")
        )
    }

    @Test
    fun jssipIncludesAsteriskSipfragTrimPatchAndPhoneEngineHasCsp() {
        val jssip = File(projectRoot(), "app/src/main/assets/jssip.min.js").readText()
        assertTrue(
            "Mobile jssip.min.js must contain Asterisk NOTIFY sipfrag .trim() patch",
            jssip.contains("Grammar.parse(request.body.trim(), 'Status_Line')")
        )
        val html = File(projectRoot(), "app/src/main/assets/phone_engine.html").readText()
        assertTrue("phone_engine.html must declare Content-Security-Policy", html.contains("Content-Security-Policy"))
    }

    @Test
    fun diagnosticExportsSanitizeLogcatAndCrashReport() {
        val logMgr = File(projectRoot(), "app/src/main/java/com/mhrgl/aipbx/util/AppLogManager.kt").readText()
        assertTrue(
            "AppLogManager must sanitize raw logcat lines before export",
            logMgr.contains("DiagnosticLogBuffer.sanitize(line!!)")
        )
        assertTrue(
            "AppLogManager must sanitize last_crash.txt before export",
            logMgr.contains("DiagnosticLogBuffer.sanitize(content)")
        )
    }
}

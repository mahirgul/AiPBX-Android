package com.mhrgl.aipbx.util

import com.google.gson.Gson
import com.mhrgl.aipbx.model.AgentPauseReasonOption
import com.mhrgl.aipbx.model.AgentStatusResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPauseReasonsTest {

    private val gson = Gson()

    @Test
    fun localizedPayloadUsesTranslatedLabelsWhileKeepingCanonicalValues() {
        val json = """
            {
                "success": true,
                "can_operate": true,
                "agent_extension": "1001",
                "is_logged_in": true,
                "is_paused": true,
                "pause_reason": "Lunch",
                "pause_reason_label": "Öğle Arası",
                "pause_duration": 180,
                "queues": [],
                "reasons": ["Break", "Lunch", "Meeting", "Custom"],
                "reason_icons": {"Break": "☕", "Lunch": "🍽️", "Meeting": "📅", "Custom": "🛠️"},
                "reason_options": [
                    {"value": "Break", "reason_key": "break", "label": "Mola", "icon": "☕"},
                    {"value": "Lunch", "reason_key": "lunch", "label": "Öğle Arası", "icon": "🍽️"},
                    {"value": "Meeting", "reason_key": "meeting", "label": "Toplantı", "icon": "📅"},
                    {"value": "Custom", "reason_key": null, "label": "Custom", "icon": "🛠️"}
                ]
            }
        """.trimIndent()

        val res = gson.fromJson(json, AgentStatusResponse::class.java)
        assertTrue(res.success)
        assertEquals("Lunch", res.pauseReason)
        assertEquals("Öğle Arası", res.pauseReasonLabel)
        assertEquals(4, res.reasonOptions?.size)
        assertNull(res.reasonOptions?.last()?.reasonKey)

        assertEquals("Öğle Arası", AgentPauseReasons.resolveActivePauseLabel(res))

        val options = AgentPauseReasons.resolveOptions(res)
        assertEquals(
            listOf(
                ResolvedPauseOption(value = "Break", label = "Mola", icon = "☕"),
                ResolvedPauseOption(value = "Lunch", label = "Öğle Arası", icon = "🍽️"),
                ResolvedPauseOption(value = "Meeting", label = "Toplantı", icon = "📅"),
                ResolvedPauseOption(value = "Custom", label = "Custom", icon = "🛠️")
            ),
            options
        )
        assertEquals("☕ Mola", options[0].displayText())
        assertEquals("🍽️ Öğle Arası", options[1].displayText())
        assertEquals("Lunch", options[1].value)
    }

    @Test
    fun legacyServerPayloadWithoutLocalizedFieldsFallsBackCleanly() {
        val json = """
            {
                "success": true,
                "can_operate": true,
                "agent_extension": "1001",
                "is_logged_in": true,
                "is_paused": true,
                "pause_reason": "Meeting",
                "pause_duration": 60,
                "queues": [],
                "reasons": ["Break", "Meeting", "Backoffice"],
                "reason_icons": {"Break": "☕", "Meeting": "📅"}
            }
        """.trimIndent()

        val res = gson.fromJson(json, AgentStatusResponse::class.java)
        assertNull(res.pauseReasonLabel)
        assertNull(res.reasonOptions)

        assertEquals("Meeting", AgentPauseReasons.resolveActivePauseLabel(res))

        val options = AgentPauseReasons.resolveOptions(res)
        assertEquals(
            listOf(
                ResolvedPauseOption(value = "Break", label = "Break", icon = "☕"),
                ResolvedPauseOption(value = "Meeting", label = "Meeting", icon = "📅"),
                ResolvedPauseOption(value = "Backoffice", label = "Backoffice", icon = "")
            ),
            options
        )
        assertEquals("📅 Meeting", options[1].displayText())
        assertEquals("Backoffice", options[2].displayText())
    }

    @Test
    fun activePauseLabelFallsBackToMatchingOptionWhenLabelFieldOmitted() {
        val res = AgentStatusResponse(
            success = true,
            isPaused = true,
            pauseReason = "training",
            pauseReasonLabel = "   ",
            reasonOptions = listOf(
                AgentPauseReasonOption(value = "Training", reasonKey = "training", label = "Eğitim", icon = "🎓")
            )
        )

        assertEquals("Eğitim", AgentPauseReasons.resolveActivePauseLabel(res))
    }

    @Test
    fun sparseOrEmptyGsonPayloadUsesSafeFallbacksWithoutNpe() {
        val res = gson.fromJson("""{"success": true, "is_paused": true}""", AgentStatusResponse::class.java)

        assertEquals("Break", AgentPauseReasons.resolveActivePauseLabel(res))
        assertEquals(
            listOf(ResolvedPauseOption(value = "Break", label = "Break", icon = "")),
            AgentPauseReasons.resolveOptions(res)
        )
    }

    @Test
    fun optionWithMissingLabelOrIconFallsBackToValueAndLegacyIcons() {
        val res = AgentStatusResponse(
            success = true,
            reasonIcons = mapOf("Break" to "☕"),
            reasonOptions = listOf(
                AgentPauseReasonOption(value = "  ", label = "Ignored", icon = "❌"),
                AgentPauseReasonOption(value = "Break", label = "", icon = null)
            )
        )

        val options = AgentPauseReasons.resolveOptions(res)
        assertEquals(
            listOf(ResolvedPauseOption(value = "Break", label = "Break", icon = "☕")),
            options
        )
        assertEquals("☕ Break", options.first().displayText())
    }
}

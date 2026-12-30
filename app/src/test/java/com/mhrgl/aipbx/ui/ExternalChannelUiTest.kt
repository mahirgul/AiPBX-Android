package com.mhrgl.aipbx.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalChannelUiTest {

    @Test
    fun detectsImageMediaByTypeOrExtension() {
        assertTrue(ExternalChannelUi.isImageMedia("image", ""))
        assertTrue(ExternalChannelUi.isImageMedia("sticker", null))
        assertTrue(ExternalChannelUi.isImageMedia("media", "photo_123.JPG"))
        assertTrue(ExternalChannelUi.isImageMedia("document", "diagram.png"))
        assertTrue(ExternalChannelUi.isImageMedia("media", "sticker.webp"))
        assertFalse(ExternalChannelUi.isImageMedia("document", "invoice.pdf"))
        assertFalse(ExternalChannelUi.isImageMedia("audio", "voice.m4a"))
    }

    @Test
    fun detectsAudioMediaByTypeOrExtension() {
        assertTrue(ExternalChannelUi.isAudioMedia("audio", ""))
        assertTrue(ExternalChannelUi.isAudioMedia("voice", null))
        assertTrue(ExternalChannelUi.isAudioMedia("media", "voice_note.ogg"))
        assertTrue(ExternalChannelUi.isAudioMedia("media", "recording.M4A"))
        assertTrue(ExternalChannelUi.isAudioMedia("media", "clip.mp3"))
        assertFalse(ExternalChannelUi.isAudioMedia("image", "photo.jpg"))
        assertFalse(ExternalChannelUi.isAudioMedia("document", "report.pdf"))
    }

    @Test
    fun formatsRecordingDurationSafely() {
        assertEquals("00:00", ExternalChannelUi.formatRecordingDuration(-5))
        assertEquals("00:00", ExternalChannelUi.formatRecordingDuration(0))
        assertEquals("00:09", ExternalChannelUi.formatRecordingDuration(9))
        assertEquals("01:05", ExternalChannelUi.formatRecordingDuration(65))
        assertEquals("12:34", ExternalChannelUi.formatRecordingDuration(754))
    }

    @Test
    fun splitsBatchedWebSocketFramesByNewline() {
        val batched = "{\"event\":\"new_message\",\"data\":{\"id\":1}}\n{\"event\":\"receipts\",\"conversation_id\":7}\n"
        val lines = com.mhrgl.aipbx.data.ChatWebSocketManager.splitFrameLines(batched)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("new_message"))
        assertTrue(lines[1].contains("receipts"))
    }

    @Test
    fun normalizesCanonicalExternalThreadKeys() {
        assertEquals(
            ChatKeys.canonicalExternalKey("SMS", "1:+15552223333"),
            ChatKeys.canonicalExternalKey("sms", "1:15552223333")
        )
        assertEquals("whatsapp:42", ChatKeys.canonicalExternalKey(" WhatsApp ", " 42 "))
    }
}

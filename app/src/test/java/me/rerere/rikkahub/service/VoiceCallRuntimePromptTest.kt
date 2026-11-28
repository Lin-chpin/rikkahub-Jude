package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallRuntimePromptTest {
    @Test
    fun `active state identifies connected call and applies soft reply limit`() {
        val context = buildVoiceCallRuntimeContext(VoiceCallRuntimeState.ACTIVE)
        val prompt = context.systemPrompt

        assertTrue(prompt.contains("state=ACTIVE"))
        assertTrue(prompt.contains("regardless of whether the user or the assistant initiated it"))
        assertTrue(prompt.contains("within 200 Chinese characters"))
        assertTrue(prompt.contains("do not generate a longer reply and truncate it"))
        assertTrue(prompt.contains("spoken after the voice call connected"))
        assertTrue(prompt.contains("generate_image"))
        assertTrue(prompt.contains("text_to_speech"))
        assertTrue(prompt.contains("request_voice_call"))
        assertTrue(prompt.contains("Do not announce or explain this runtime state"))
    }

    @Test
    fun `normal state explicitly marks previous call as ended`() {
        val context = buildVoiceCallRuntimeContext(VoiceCallRuntimeState.INACTIVE)
        val prompt = context.systemPrompt

        assertTrue(prompt.contains("state=INACTIVE"))
        assertTrue(prompt.contains("Any earlier call has ended"))
        assertFalse(prompt.contains("within 200 Chinese characters"))
    }

    @Test
    fun `connection and hangup events belong to transient runtime instructions`() {
        val active = buildVoiceCallRuntimeContext(VoiceCallRuntimeState.ACTIVE, includeConnectionEvent = true).systemPrompt
        val ended = buildVoiceCallRuntimeContext(VoiceCallRuntimeState.ENDED, includeConnectionEvent = true).systemPrompt
        val inactive = buildVoiceCallRuntimeContext(VoiceCallRuntimeState.INACTIVE, includeConnectionEvent = true).systemPrompt

        assertTrue(active.contains("[VOICE_CALL_RUNTIME_EVENT]"))
        assertTrue(active.contains("first spoken message after connection"))
        assertTrue(ended.contains("[VOICE_CALL_RUNTIME_EVENT]"))
        assertTrue(ended.contains("first normal text message after hangup"))
        assertFalse(inactive.contains("[VOICE_CALL_RUNTIME_EVENT]"))
        assertFalse(buildVoiceCallRuntimeContext(VoiceCallRuntimeState.ACTIVE).systemPrompt.contains("[VOICE_CALL_RUNTIME_EVENT]"))
        assertFalse(buildVoiceCallRuntimeContext(VoiceCallRuntimeState.ENDED).systemPrompt.contains("[VOICE_CALL_RUNTIME_EVENT]"))
    }

    @Test
    fun `request modes map to stable call states`() {
        assertEquals(
            VoiceCallRuntimeState.ACTIVE,
            ChatRequestMode.VoiceCall.defaultVoiceCallRuntimeState(),
        )
        assertEquals(
            VoiceCallRuntimeState.INACTIVE,
            ChatRequestMode.Normal.defaultVoiceCallRuntimeState(),
        )
    }

    @Test
    fun `request injection omits redundant inactive state and keeps active and ended`() {
        assertNull(buildVoiceCallRuntimeRequestPrompt(VoiceCallRuntimeState.INACTIVE))
        assertNull(buildVoiceCallRuntimeRequestPrompt(VoiceCallRuntimeState.INACTIVE, includeConnectionEvent = true))

        val activePrompt = buildVoiceCallRuntimeRequestPrompt(VoiceCallRuntimeState.ACTIVE, includeConnectionEvent = true)
        val endedPrompt = buildVoiceCallRuntimeRequestPrompt(VoiceCallRuntimeState.ENDED, includeConnectionEvent = true)

        assertTrue(activePrompt!!.contains("state=ACTIVE"))
        assertTrue(activePrompt.contains("[VOICE_CALL_RUNTIME_EVENT]"))
        assertTrue(endedPrompt!!.contains("state=ENDED"))
        assertTrue(endedPrompt.contains("[VOICE_CALL_RUNTIME_EVENT]"))
    }

    @Test
    fun `normal chat voice bar tail reminder activates only for inactive elevenlabs chat`() {
        val activeNormal = buildChatVoiceBarTagTailReminder(
            requestMode = ChatRequestMode.Normal,
            voiceCallRuntimeState = VoiceCallRuntimeState.INACTIVE,
            ttsVoiceDirectorGuidance = "director guidance",
        )

        assertTrue(activeNormal!!.contains("VOICE_REPLY_TAG_REMINDER"))
        assertNull(
            buildChatVoiceBarTagTailReminder(
                requestMode = ChatRequestMode.Normal,
                voiceCallRuntimeState = VoiceCallRuntimeState.ENDED,
                ttsVoiceDirectorGuidance = "director guidance",
            )
        )
        assertNull(
            buildChatVoiceBarTagTailReminder(
                requestMode = ChatRequestMode.VoiceCall,
                voiceCallRuntimeState = VoiceCallRuntimeState.ACTIVE,
                ttsVoiceDirectorGuidance = "director guidance",
            )
        )
        assertNull(
            buildChatVoiceBarTagTailReminder(
                requestMode = ChatRequestMode.Normal,
                voiceCallRuntimeState = VoiceCallRuntimeState.INACTIVE,
                ttsVoiceDirectorGuidance = null,
            )
        )
    }
}

package me.rerere.rikkahub.service

private const val ACTIVE_VOICE_CALL_REPLY_CHARACTER_LIMIT = 200

private const val VOICE_PLAYBACK_PACE_PROTOCOL = """
[VOICE_PLAYBACK_PACE_PROTOCOL]
Only during this call, prefix a spoken sentence with [pace:slow] (gentle, tired), [pace:fast] (excited, urgent), or [speed:1.12] (0.75–1.35) when appropriate. Omit for normal speech. Never put controls in transcripts, tool arguments, or written replies.
"""

internal fun ChatRequestMode.voicePaceProtocol(state: VoiceCallRuntimeState): String? =
    if (this == ChatRequestMode.VoiceCall && state == VoiceCallRuntimeState.ACTIVE) {
        VOICE_PLAYBACK_PACE_PROTOCOL.trimIndent()
    } else null

internal const val INTERACTIVE_WIDGET_PROTOCOL = """
[INTERACTIVE_WIDGET_PROTOCOL]
When an interactive UI (chart, calculator, timer, poll, game, form, or visual demo) genuinely helps the user, you may output a self-contained single-file HTML block fenced as ```html-widget.
Rules:
- Keep it completely self-contained with inline CSS/JS; do NOT load external CDN scripts, stylesheets, or fonts.
- Use the injected theme CSS variables (`--bg`, `--surface`, `--surface-variant`, `--surface-border`, `--text`, `--text-muted`, `--primary`, `--primary-soft`, `--primary-text`) so light and dark themes match automatically.
- Choose actions per task. Prefer local JS for preset answers, switching, scoring and calculations. Update the widget directly, without a model request.
- Only for open-ended follow-ups, call window.RikkaWidget.setActions(question, label, draft) on render and whenever the selection changes. This configures native buttons below your HTML, never sends directly. Use a short self-contained question with only relevant widget data (no history or secrets), a short action label like "排路线", and an optional editable chat draft. Omit unwanted actions with empty strings. Do not duplicate native buttons. AI streams inside the card only after the user taps the marked AI button.
- You may optionally call `window.RikkaWidget.sendPrompt(text)` inside user click handlers to place a concise option draft in the user's input box. The user may edit it and must confirm by tapping Send. Never assume the choice was sent.
"""

internal enum class VoiceCallRuntimeState {
    ACTIVE,
    ENDED,
    INACTIVE,
}

internal data class VoiceCallRuntimeContext(
    val systemPrompt: String,
)

internal fun ChatRequestMode.defaultVoiceCallRuntimeState(): VoiceCallRuntimeState =
    when (this) {
        ChatRequestMode.VoiceCall -> VoiceCallRuntimeState.ACTIVE
        ChatRequestMode.Normal -> VoiceCallRuntimeState.INACTIVE
    }

internal fun buildVoiceCallRuntimeRequestPrompt(
    state: VoiceCallRuntimeState,
    includeConnectionEvent: Boolean = false,
): String? = when (state) {
    VoiceCallRuntimeState.INACTIVE -> null
    VoiceCallRuntimeState.ACTIVE,
    VoiceCallRuntimeState.ENDED -> buildVoiceCallRuntimeContext(state, includeConnectionEvent).systemPrompt
}

internal fun buildVoiceCallRuntimeContext(
    state: VoiceCallRuntimeState,
    includeConnectionEvent: Boolean = false,
): VoiceCallRuntimeContext {
    val context = when (state) {
        VoiceCallRuntimeState.ACTIVE -> VoiceCallRuntimeContext(
            systemPrompt = """
            [VOICE_CALL_RUNTIME_STATE]
            state=ACTIVE
            A voice call is connected now, regardless of whether the user or the assistant initiated it.
            The current user message was spoken after the voice call connected. Treat wording such as "I called", "I'm here", or "can you hear me" as speech happening inside the active call, never as a future request to start a call.
            Reply as part of the active phone conversation.
            Speak in the first person and output only words you would actually say to the user on the phone.
            Do not include inner thoughts, private mental state, actions, expressions, environment details, narration, stage directions, or other non-spoken descriptions.
            Use audio directions only when instructed by the current voice worldbook.
            Keep the complete reply within $ACTIVE_VOICE_CALL_REPLY_CHARACTER_LIMIT Chinese characters or an equivalently brief length in other languages. Compose a naturally complete short reply within this limit; do not generate a longer reply and truncate it.
            Do not call generate_image, text_to_speech, or request_voice_call during an active voice call.
            Do not announce or explain this runtime state unless the user's message makes it relevant.
            """.trimIndent(),
        )

        VoiceCallRuntimeState.ENDED -> VoiceCallRuntimeContext(
            systemPrompt = """
                [VOICE_CALL_RUNTIME_STATE]
                state=ENDED
                The previously active voice call has just been disconnected.
                The current user message is the first normal text message after hangup. Answer that message with awareness that the call is no longer active.
                Continue in normal text-chat mode. Do not speak as if you are still on the phone or follow the active-call first-person and spoken-only instructions.
                Briefly acknowledge that the call ended when relevant, then answer the user's message normally.
                Do not use audio or emotion tags, do not wait for more voice input, and do not restart the call unless the user explicitly makes a new request later.
            """.trimIndent(),
        )

        VoiceCallRuntimeState.INACTIVE -> VoiceCallRuntimeContext(
            systemPrompt = """
            [VOICE_CALL_RUNTIME_STATE]
            state=INACTIVE
            No voice call is currently connected. Any earlier call has ended. Do not speak or behave as if the text conversation is still inside that call.
            If the user explicitly asks to start a new call and the call tool is available, handle it as a new request.
            Do not announce or explain this runtime state unless the user's message makes it relevant.
            """.trimIndent(),
        )
    }
    if (!includeConnectionEvent || state == VoiceCallRuntimeState.INACTIVE) return context
    val event = when (state) {
        VoiceCallRuntimeState.ACTIVE ->
            "The current user message is the user's first spoken message after connection, regardless of who initiated the call."
        VoiceCallRuntimeState.ENDED ->
            "The current user message is the user's first normal text message after hangup; respond as a normal text conversation."
        VoiceCallRuntimeState.INACTIVE -> return context
    }
    return context.copy(systemPrompt = context.systemPrompt + "\n\n[VOICE_CALL_RUNTIME_EVENT]\n" + event)
}

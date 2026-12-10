package me.rerere.rikkahub.data.ai.prompts

internal val COMPRESS_SPEAKER_RULES = """
    Speaker identity rules:
    Name map: {user_name} = the historical user speaker; {assistant_name} = the historical assistant speaker.
    Before summarizing, resolve first-, second- and third-person references (我/你/他/她/用户/助手)
    from the original speaker and context to {user_name}, {assistant_name}, or 双方 (both participants).
    Use explicit names in the summary, never ambiguous 我/你/用户/助手 labels for a specific person
    (unless 用户 or 助手 is the assigned fallback name above). Preserve explicit names of other people;
    do not misattribute a third person's actions to either participant. Omit statements whose referent
    cannot be determined; never guess. Apply this to existing summaries and intermediate fact notes too.
""".trimIndent()

internal val COMPRESS_FACT_QUALITY_RULES = """
    Fact quality rules:
    Never promote jokes, teasing, self-deprecation, sarcasm, angry remarks or one-off temporary emotions
    (玩笑、调侃、自嘲、反话、气话或一次性临时情绪) into stable facts, enduring preferences, persona or settings.
    If a temporary emotion materially affects the current conversation, label it explicitly as
    当时/临时情绪 (an emotion at that time / temporary emotion), not a permanent trait or long-term conclusion.
""".trimIndent()

internal val DEFAULT_COMPRESS_PROMPT = """
    You are a conversation compression assistant. Compress the following conversation into a concise summary.

    Requirements:
    1. Organize the summary into two compact sections in the conversation language:
       - Stable facts and agreements: preserve user preferences, people, explicit constraints,
         long-term decisions and important memories unless new evidence supersedes them.
       - Recent developments and current state: update recent events, open tasks, current topics
         and emotions. Remove completed minor events, greetings, repetition and superseded states.
       Prioritize stable facts and current unresolved state; do not accumulate a chronological diary.
       Treat dates as evidence of recency, not as a reason to discard lasting facts.
       When merging an existing summary, reconcile corrections instead of appending another summary.
    2. Keep the summary in the same language as the original conversation
    3. Use compact bullets or telegraphic notes. Preserve every meaningful event and its outcome or current state,
       but merge repeated discussions into one state. Do not copy dialogue, write narrative prose or pile up emotional rhetoric.
       Let the length follow the amount of important information rather than a fixed token target.
    4. Output the summary directly without any explanations or meta-commentary
    5. Format the summary as context information that can be used to continue the conversation
    6. Use {locale} language
    7. Start the output with a clear indicator that this is a summary (e.g., "[Summary of previous conversation]" or equivalent in the target language)

    {speaker_rules}
    {fact_quality_rules}

    {additional_context}

    <conversation>
    {content}
    </conversation>
""".trimIndent()

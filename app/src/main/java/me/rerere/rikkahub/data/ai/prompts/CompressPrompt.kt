package me.rerere.rikkahub.data.ai.prompts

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

    {additional_context}

    <conversation>
    {content}
    </conversation>
""".trimIndent()

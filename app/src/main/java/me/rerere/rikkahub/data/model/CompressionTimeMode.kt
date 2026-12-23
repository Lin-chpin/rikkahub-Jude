package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class CompressionTimeMode {
    REAL_TIME,
    STORY_TIME,
}

internal fun CompressionTimeMode.instructions(): String = when (this) {
    CompressionTimeMode.REAL_TIME -> ""
    CompressionTimeMode.STORY_TIME -> """
        Story-time mode. Chat timestamps and the device calendar are not story dates.
        Preserve only dates, relative times and temporal anchors explicitly supported by the dialogue.
        If story time is unknown, omit eventDate and retain event relationships without inventing a date.
        Keep flashbacks and parallel scenes distinct. Message order does not prove story-event order.
        Never convert story-relative expressions such as yesterday or next morning using real-world today.
        Keep the existing three sections. Preserve each distinct event and its outcome in concise form.
        Preserve supported before/after relationships, flashbacks and parallel scenes. IDs identify entries,
        not chronology. Do not infer story order from entry IDs or refresh an event just because its text changed.
        Events never expire by calendar age or by compression rounds. Shorten wording and merge only genuine
        duplicates of the same event. Preserve distinct events even when their topics are similar.
        Move completed todos into events with their outcome via merges. Do not simply erase them.
        Never drop events to meet a length target. Keep existing summary dates as evidence without guessing replacements.
    """.trimIndent()
}

package me.rerere.rikkahub.service

import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue

// A pair of shared keywords can describe a new event. Keep the rewrite even when the hint persists.
internal fun recordSummaryRewrite(stage: String, rewritten: String, targets: List<MemoryDedupeTarget>): String {
    val overlap = detectSummaryMemoryOverlaps(rewritten, targets).isNotEmpty()
    DiagnosticLogStore.record(DiagnosticEventKind.SUMMARY_OVERLAP, mapOf(
        DiagnosticField.STAGE to DiagnosticValue.EnumValue(stage),
        DiagnosticField.RESULT to DiagnosticValue.EnumValue(if (overlap) "kept_overlap" else "rewritten"),
    ))
    return rewritten
}

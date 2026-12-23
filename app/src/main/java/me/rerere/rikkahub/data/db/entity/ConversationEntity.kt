package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("assistant_id", defaultValue = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
    val assistantId: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("nodes")
    val nodes: String,
    @ColumnInfo("create_at")
    val createAt: Long,
    @ColumnInfo("update_at")
    val updateAt: Long,
    @ColumnInfo("suggestions", defaultValue = "[]")
    val chatSuggestions: String,
    @ColumnInfo("is_pinned", defaultValue = "0")
    val isPinned: Boolean,
    @ColumnInfo("custom_system_prompt", defaultValue = "")
    val customSystemPrompt: String = "",
    @ColumnInfo("mode_injection_ids", defaultValue = "[]")
    val modeInjectionIds: String = "[]",
    @ColumnInfo("lorebook_ids", defaultValue = "[]")
    val lorebookIds: String = "[]",
    @ColumnInfo("workspace_cwd", defaultValue = "")
    val workspaceCwd: String = "",
    @ColumnInfo("compressed_summary", defaultValue = "")
    val compressedSummary: String = "",
    @ColumnInfo("compressed_node_ids", defaultValue = "[]")
    val compressedMessageNodeIds: String = "[]",
    @ColumnInfo("auto_compress_config", defaultValue = "")
    val autoCompressConfig: String = "",
    @ColumnInfo("compressed_summary_state")
    val compressedSummaryStateJson: String? = null,
    @ColumnInfo("compression_time_mode", defaultValue = "'REAL_TIME'")
    val compressionTimeMode: String = "REAL_TIME",
    @ColumnInfo("compression_time_mode_confirmed", defaultValue = "1")
    val compressionTimeModeConfirmed: Boolean = true,
    @ColumnInfo("compression_undo_snapshot")
    val compressionUndoSnapshot: String? = null,
)

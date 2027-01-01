package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.repository.selectedMessage
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource

// Avoid copying the entire message table, including archived bodies, during upgrade.
val Migration_31_32 = object : Migration(31, 32) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE message_node ADD COLUMN mcp_task_id TEXT")
        db.execSQL("ALTER TABLE message_node ADD COLUMN mcp_reply_task_id TEXT")
        // Only old rows containing a task annotation need decoding. A previous alternative
        // can belong to a different task, so a text match alone must never grant permission.
        val candidates = """
            SELECT id, messages, select_index FROM message_node
            WHERE instr(messages, 'mcp_task_record') > 0 OR instr(messages, 'mcp_task_reply') > 0
        """.trimIndent()
        val changes = mutableListOf<Array<Any?>>()
        db.query(candidates).use { rows ->
            while (rows.moveToNext()) {
                // A malformed legacy alternative must not block unrelated conversations on upgrade.
                val selected = try {
                    selectedMessage(rows.getString(1), rows.getInt(2))
                } catch (_: IllegalArgumentException) {
                    null
                } catch (_: IndexOutOfBoundsException) {
                    null
                } ?: continue
                val task = selected.mcpTaskRecord()?.taskId
                val reply = selected.mcpTaskReplySource()?.taskId
                if (task != null || reply != null) changes += arrayOf<Any?>(task, reply, rows.getString(0))
            }
        }
        for (args in changes) {
            db.execSQL("UPDATE message_node SET mcp_task_id = ?, mcp_reply_task_id = ? WHERE id = ?", args)
        }
        db.execSQL("CREATE INDEX index_message_node_conversation_id_node_index ON message_node(conversation_id, node_index)")
        db.execSQL("CREATE INDEX index_message_node_conversation_id_mcp_task_id ON message_node(conversation_id, mcp_task_id)")
    }
}

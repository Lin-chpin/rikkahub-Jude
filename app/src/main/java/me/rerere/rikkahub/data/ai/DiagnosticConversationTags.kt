package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.AtomicFile
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.uuid.Uuid

// Polling and generation may initialize separate taggers concurrently on a fresh install.
private val saltFileLock = Any()

internal class DiagnosticConversationTags(context: Context) {
    private val key by lazy { loadKey(context) }

    private fun loadKey(context: Context) = synchronized(saltFileLock) {
        val file = AtomicFile(File(context.noBackupFilesDir, "diagnostic-conversation-salt"))
        val salt = if (file.baseFile.exists()) file.readFully() else {
            val bytes = Uuid.random().toString().encodeToByteArray()
            val output = file.startWrite()
            try {
                output.write(bytes)
                file.finishWrite(output)
            } catch (failure: Exception) {
                file.failWrite(output)
                throw failure
            }
            bytes
        }
        SecretKeySpec(salt, "HmacSHA256")
    }

    // Stable within this installation, without exposing the conversation UUID or matching other installations.
    fun tag(conversationId: Uuid): String = Mac.getInstance("HmacSHA256").run {
        init(key)
        doFinal(conversationId.toString().encodeToByteArray()).toHexString(endIndex = 12)
    }
}

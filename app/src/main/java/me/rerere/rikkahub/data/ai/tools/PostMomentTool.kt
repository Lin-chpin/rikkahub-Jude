package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.MomentsPostTarget
import kotlin.uuid.Uuid

internal fun postMomentTool(
    target: MomentsPostTarget,
    post: suspend (scopeId: Uuid, content: String, contextNote: String) -> Uuid,
    publish: (MomentsPostTarget) -> Unit,
): Tool {
    return Tool(
        name = "post_moment",
        description = """
            Post a short Moments update from the assistant during chat.
            Use this only when there is a sentence the assistant wants the user to see later in Moments,
            not for every pleasant exchange. The visible content should feel like a natural social feed post.
            当对话中出现值得纪念、想表达情绪、分享生活感、或适合留作动态的一句话时，可以使用 post_moment 发布朋友圈，但不要频繁。
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "Visible Moments post content, 1 to 3 natural sentences.")
                    })
                    put("context_note", buildJsonObject {
                        put("type", "string")
                        put("description", "Hidden note explaining why this was posted and the emotional context.")
                    })
                },
                required = listOf("content", "context_note")
            )
        },
        needsApproval = false,
        execute = { params ->
            val obj = params.jsonObject
            val content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val contextNote = obj["context_note"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (content.isBlank()) {
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("success", false)
                            put("error", "content is required")
                        }.toString()
                    )
                )
            } else {
                val momentId = post(target.scopeId, content, contextNote)
                publish(target)
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("success", true)
                            put("moment_id", momentId.toString())
                        }.toString()
                    )
                )
            }
        }
    )
}

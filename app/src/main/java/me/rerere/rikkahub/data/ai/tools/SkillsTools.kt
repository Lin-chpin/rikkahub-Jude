package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillPaths

// 与 Agent Skills 规范的 description 上限一致
private const val MAX_SKILL_DESCRIPTION_LENGTH = 1024

fun createSkillTools(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
): List<Tool> {
    val available = allSkills
        .filter { it.name in enabledSkills }
        .sortedBy { it.name }
    if (available.isEmpty()) return emptyList()

    val availableSkillsXml = buildString {
        appendLine("<available_skills>")
        available.forEach { skill ->
            appendLine("  <skill>")
            // 转义并限长，防止第三方技能的 name/description 闭合标签注入任意提示词
            appendLine("    <name>${skill.name.escapeXml()}</name>")
            appendLine("    <description>${skill.description.take(MAX_SKILL_DESCRIPTION_LENGTH).escapeXml()}</description>")
            appendLine("  </skill>")
        }
        append("</available_skills>")
    }
    val skillNameList = available.joinToString(", ") { "`${it.name.escapeXml()}`" }

    return listOf(
        Tool(
            name = "use_skill",
            description = buildString {
                appendLine("Load and apply a skill to get specialized instructions or capabilities.")
                appendLine("BEFORE responding to the user, check <available_skills> below: if any skill is relevant to the user's request, you MUST call `use_skill` first and follow its instructions.")
                append(availableSkillsXml)
            },
            systemPrompt = { _, _ ->
                buildString {
                    appendLine("**Skills**")
                    appendLine("Before answering, if the user's request matches any skill in the `use_skill` tool ($skillNameList), you MUST call `use_skill` first to read its `SKILL.md` instructions before proceeding.")
                }
            },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("name", buildJsonObject {
                            put("type", "string")
                            put("description", "The exact name of the skill to load from <available_skills>")
                            put("enum", buildJsonArray {
                                available.forEach { add(JsonPrimitive(it.name)) }
                            })
                        })
                        put("path", buildJsonObject {
                            put("type", "string")
                            put(
                                "description",
                                "Optional relative path to a file inside the skill directory. Omit to read the default SKILL.md instructions. Only use paths extracted from Markdown links in the SKILL.md content. Do NOT guess or infer paths."
                            )
                        })
                    },
                    required = listOf("name")
                )
            },
            execute = {
                val name = it.jsonObject["name"]?.jsonPrimitive?.content
                    ?: error("name is required")
                // 模型可能照抄 XML 转义后的名称，两种形式都接受；按 metadata 目录读取，避免目录名与 frontmatter name 不一致时找不到文件
                val skill = available.firstOrNull { skill -> skill.name == name || skill.name.escapeXml() == name }
                    ?: error("Skill '$name' is not available. Available skills: ${available.joinToString { it.name }}")
                val path = it.jsonObject["path"]?.jsonPrimitive?.content
                val content = if (path.isNullOrBlank()) {
                    require(skill.skillFile.exists()) { "Skill '$name' not found" }
                    SkillFrontmatterParser.extractBody(skill.skillFile.readText())
                } else {
                    val target = SkillPaths.resolveSkillFile(skill.skillDir, path)
                        ?: error("Path '$path' is outside the skill directory")
                    require(target.exists()) { "File '$path' not found in skill '$name'" }
                    target.readText()
                }
                listOf(UIMessagePart.Text(content))
            }
        )
    )
}

private fun String.escapeXml(): String = buildString(length) {
    for (c in this@escapeXml) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }
}

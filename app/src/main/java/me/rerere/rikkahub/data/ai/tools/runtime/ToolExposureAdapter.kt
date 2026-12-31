package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool

internal sealed interface ExposureResolution {
    data class Target(val descriptor: ToolDescriptor, val arguments: JsonObject) : ExposureResolution
    data class Local(val text: String, val stage: String? = null) : ExposureResolution
}

internal interface ToolExposureAdapter {
    fun exposedTools(): List<Tool>
    fun systemPrompt(): String
    fun resolve(callName: String, rawArgs: JsonElement): ExposureResolution
}

internal class NativeExposure(private val registry: ToolRegistry) : ToolExposureAdapter {
    override fun exposedTools() = registry.tools.map { it.tool }
    override fun systemPrompt(): String {
        val guides = registry.tools.mapNotNull { it.mcpMeta }.distinctBy { it.serverId }
            .filter { it.usageGuide.isNotBlank() }
        return if (guides.isEmpty()) "" else guides.joinToString("\n", "MCP server usage guides:\n") {
            "- ${it.serverName}: ${it.usageGuide}"
        }
    }

    override fun resolve(callName: String, rawArgs: JsonElement): ExposureResolution {
        val target = registry[callName] ?: return ExposureResolution.Local("工具不可用。", "resolution")
        val args = rawArgs as? JsonObject ?: return ExposureResolution.Local("参数必须是 JSON 对象。", "argument_parsing")
        return ExposureResolution.Target(target, args)
    }
}

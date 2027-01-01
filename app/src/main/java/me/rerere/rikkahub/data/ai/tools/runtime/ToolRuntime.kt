package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.NextTurnPreparation
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.ai.toolExecutionFailure
import me.rerere.rikkahub.data.ai.tools.*
import me.rerere.rikkahub.data.ai.tools.runtime.ExposureResolution.Local
import me.rerere.rikkahub.data.ai.tools.runtime.ExposureResolution.Target
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException

private const val APPROVAL_TARGET = "rikka_mcp_approval_target"

internal data class ToolMenuKey(val compact: Boolean, val entries: List<Entry>) {
    data class Entry(val meta: McpMeta, val description: String, val schema: String)
}

internal class ToolRuntimeSession(
    plan: ToolCatalogPlan,
    private val options: ToolRuntimeOptions,
) {
    private val registry = ToolRegistry.from(plan, options)
    private val adapter: ToolExposureAdapter = when (plan.tier) {
        ToolCatalogTier.FULL_SCHEMA -> NativeExposure(registry)
        ToolCatalogTier.COMPACT_PROXY -> CompactJsonProxyExposure(registry)
    }
    val mode = when (adapter) {
        is CompactJsonProxyExposure -> "compact_proxy"
        else -> "native"
    }
    private val runtime = ToolRuntime(registry, adapter, options)
    private var enabled = true

    fun retainVisibleResults(messages: List<UIMessage>) {
        runtime.reuse.retainVisible(messages)
    }

    fun prepare(allowTools: Boolean) {
        enabled = allowTools
    }

    fun exposedTools() = if (enabled) adapter.exposedTools() else emptyList()
    // Only the rendered menu is reusable. Execution, approval and tool visibility stay live.
    private val menuKey by lazy {
        val compact = adapter is CompactJsonProxyExposure
        ToolMenuKey(compact, registry.tools.mapNotNull { descriptor ->
            val meta = descriptor.mcpMeta ?: return@mapNotNull null
            ToolMenuKey.Entry(
                meta,
                if (compact) descriptor.tool.description else "",
                if (compact) (descriptor.validationSchema ?: descriptor.inputSchema).toString() else "",
            )
        })
    }

    fun systemPrompt(cache: NextTurnPreparation? = null): String {
        if (!enabled) return ""
        return cache?.toolPrompt(menuKey, adapter::systemPrompt) ?: adapter.systemPrompt()
    }
    fun stableMenu(cache: NextTurnPreparation? = null) =
        if (adapter is CompactJsonProxyExposure) systemPrompt(cache) else ""
    fun dynamicPrompt(cache: NextTurnPreparation? = null) =
        if (adapter is CompactJsonProxyExposure) "" else systemPrompt(cache)
    fun requiresApproval(name: String, input: String) = enabled && runtime.resolveApproval(name, input)
    fun pendingApproval(call: UIMessagePart.Tool) = runtime.pendingApproval(call)
    fun describeForUi(name: String, input: String) = runtime.describeForUi(name, input)
    suspend fun execute(call: UIMessagePart.Tool, resuming: Boolean = false, observe: (ToolEvent) -> Unit = {}) =
        runtime.execute(call, enabled, resuming, observe)
}

internal data class ToolEvent(val source: ToolSource?, val elapsedMs: Long, val stage: String?, val cancelled: Boolean)
internal data class ToolDisplay(val name: String, val arguments: JsonObject)

internal class ToolRuntime(
    private val registry: ToolRegistry,
    private val adapter: ToolExposureAdapter,
    private val options: ToolRuntimeOptions,
) {
    val reuse = ToolReuse()

    private fun resolve(name: String, input: String, resume: Boolean = false): ExposureResolution {
        val raw = try {
            Json.parseToJsonElement(input.ifBlank { "{}" })
        } catch (_: IllegalArgumentException) {
            return Local("参数必须是有效 JSON。", "argument_parsing")
        }
        // Only the persisted last message may resume a native call hidden by a policy change.
        val result = if (resume && name.startsWith("mcp__") && raw is JsonObject) {
            val entry = registry[name] ?: registry.tools.singleOrNull {
                it.mcpMeta != null && "mcp__${it.mcpMeta.toolName}" == name
            } ?: return Local("原工具已不可用或名称不唯一。", "resolution")
            Target(entry, raw)
        } else adapter.resolve(name, raw)
        if (result !is Target) return result
        val target = result.descriptor
        if (options.scope !in target.allowedScopes) return Local("当前模式不允许该工具。", "permission")
        val schema = target.validationSchema ?: target.inputSchema
        val args = result.arguments
        val proxy = name == "mcp_call"
        val missing = (target.inputSchema["required"] as? JsonArray)?.firstOrNull {
            (it as? JsonPrimitive)?.content !in args.keys
        }
        val problem = when {
            missing != null -> "缺少必填参数 $missing"
            proxy && schema.hasUnknownField(args) -> "含有未声明的参数。"
            proxy -> schema.validateProxyInput(args)
            target.mcpMeta != null && schema.containsOneOf() -> schema.validateMcpToolInput(args)
            else -> null
        }
        if (problem != null) return Local(if (proxy) "$problem\n$schema" else problem, "argument_parsing")
        return result
    }

    // Branches can introduce their own fields. A free-form map must still accept arbitrary keys.
    private fun JsonObject.hasUnknownField(args: JsonObject): Boolean {
        val names = mutableSetOf<String>()
        fun collect(schema: JsonObject): Boolean {
            if ("patternProperties" in schema || schema["additionalProperties"]?.let { it != JsonPrimitive(false) } == true) {
                return false
            }
            names += (schema["properties"] as? JsonObject)?.keys.orEmpty()
            for (key in listOf("oneOf", "anyOf", "allOf")) {
                for (branch in (schema[key] as? JsonArray).orEmpty()) {
                    if (branch !is JsonObject || !collect(branch)) return false
                }
            }
            return true
        }
        return collect(this) && names.isNotEmpty() && args.keys.any { it !in names }
    }

    fun resolveApproval(name: String, input: String) = (resolve(name, input) as? Target)?.descriptor?.needsApproval == true

    fun describeForUi(name: String, input: String): ToolDisplay? {
        val result = resolve(name, input) as? Target ?: return null
        val meta = result.descriptor.mcpMeta
        return ToolDisplay(meta?.let { "${it.serverName} · ${it.toolName}" } ?: name, result.arguments)
    }

    private fun binding(target: Target) = buildJsonObject {
        put("id", target.descriptor.id)
        put("arguments", target.arguments)
    }

    fun pendingApproval(call: UIMessagePart.Tool): UIMessagePart.Tool {
        val pending = call.copy(approvalState = ToolApprovalState.Pending)
        if (call.toolName != "mcp_call") return pending
        val target = resolve(call.toolName, call.input) as? Target ?: return pending
        return pending.copy(metadata = JsonObject(call.metadata.orEmpty() + (APPROVAL_TARGET to binding(target))))
    }

    suspend fun execute(
        call: UIMessagePart.Tool, enabled: Boolean, resuming: Boolean, observe: (ToolEvent) -> Unit,
    ): List<UIMessagePart> {
        val start = System.nanoTime()
        var source = if (call.toolName == "mcp_call" || call.toolName == "mcp_inspect") ToolSource.MCP else registry[call.toolName]?.source
        var stage: String? = null
        var cancelled = false
        fun fail(reason: String, detail: String? = null, error: Throwable? = null): List<UIMessagePart> {
            stage = reason
            val failure = toolExecutionFailure(reason, error)
            val text = if (detail == null) failure else JsonObject(
                Json.parseToJsonElement(failure).jsonObject + ("hint" to JsonPrimitive(detail)),
            ).toString()
            return listOf(UIMessagePart.Text(text))
        }
        try {
            currentCoroutineContext().ensureActive()
            if (!enabled || call.isExecuted || call.approvalState !is ToolApprovalState.Auto &&
                call.approvalState !is ToolApprovalState.Approved) return fail("permission")
            val resolved = resolve(call.toolName, call.input, resuming)
            if (resolved is Local) {
                val failure = resolved.stage
                if (failure != null) return fail(failure, resolved.text)
                options.beforeExecuteGuard()
                currentCoroutineContext().ensureActive()
                if (call.toolName == "mcp_inspect") return reuse.inspect(call, resolved.text)
                return listOf(UIMessagePart.Text(resolved.text))
            }
            val target = resolved as Target
            val descriptor = target.descriptor
            source = descriptor.source
            val approved = call.approvalState is ToolApprovalState.Approved
            if (descriptor.needsApproval && !approved) return fail("permission")
            if (approved && call.toolName == "mcp_call" && call.metadata?.get(APPROVAL_TARGET) != binding(target)) {
                return fail("permission", "审批目标或参数已变化，请重新发起调用。")
            }
            options.beforeExecuteGuard()
            currentCoroutineContext().ensureActive()
            val meta = descriptor.mcpMeta
            val reusable = call.toolName == "mcp_call" && options.scope == ExecutionScope.NORMAL &&
                !resuming && !approved && !descriptor.needsApproval && meta?.reusableRead == true && !meta.pollTool
            if (!reusable) {
                // Even a failed write can have committed remotely. Invalidate before dispatch.
                reuse.invalidateReads()
                return descriptor.execute(ToolCallContext(options.scope, call.toolCallId), target.arguments)
            }
            return reuse.read(call, descriptor.id, target.arguments) {
                descriptor.execute(ToolCallContext(options.scope, call.toolCallId), target.arguments)
            }
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (e: Exception) {
            val reason = when {
                e is SocketTimeoutException || e is TimeoutException -> "timeout"
                e is SecurityException -> "permission"
                e is ToolExecutionException && e.stage in setOf("connection", "argument_parsing", "permission", "resolution") -> e.stage
                e is java.io.IOException -> "connection"
                e is IllegalArgumentException -> "argument_parsing"
                else -> "remote_tool"
            }
            return fail(reason, error = if (reason == "timeout") null else e)
        } finally {
            observe(ToolEvent(source, (System.nanoTime() - start) / 1_000_000, stage, cancelled))
        }
    }
}

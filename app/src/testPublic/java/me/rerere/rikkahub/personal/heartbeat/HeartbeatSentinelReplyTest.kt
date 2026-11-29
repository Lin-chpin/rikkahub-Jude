package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import org.junit.Assert.*
import org.junit.Test

class HeartbeatSentinelReplyTest {
    private val screenshot = UIMessagePart.Image("file:///images/sentinel-test.jpg")
    private val observed = UIMessagePart.Tool(
        toolCallId = "actual-call-id",
        toolName = "sentinel_observe",
        input = """{"purpose":"supervision"}""",
        output = listOf(UIMessagePart.Text(
            """{"status":"observed","screenshot_captured":true,"vision_completed":true,"observation":"screen result"}""",
        )),
    )
    private fun messages(tool: UIMessagePart.Tool = observed) = listOf(
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)),
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("unfinished reply"))),
    )

    @Test fun noBodyReceiptDistinguishesModelSkipAndExhaustedToolRequest() {
        assertTrue(sentinelNoBodyReceipt(explicitPass = true, finalResponseRequestedTool = false)
            .contains("模型主动跳过"))
        assertTrue(sentinelNoBodyReceipt(explicitPass = false, finalResponseRequestedTool = false)
            .contains("模型未生成正文"))
        assertTrue(sentinelNoBodyReceipt(explicitPass = false, finalResponseRequestedTool = true)
            .contains("已达到工具步数上限"))
    }

    @Test fun rateLimitAfterObservationPreservesActualToolAndScreenshot() = runBlocking {
        val failure = HttpException("secret-response-body", statusCode = 429)
        var delivered: UIMessage? = null
        val thrown = runCatching {
            preserveSentinelReplyOnFailure(messages(), screenshot, failure) { delivered = it }
        }.exceptionOrNull()
        assertSame(failure, thrown)
        val receipt = requireNotNull(delivered)
        assertNotNull(receipt.finishedAt)
        assertEquals(listOf(observed), receipt.parts.filterIsInstance<UIMessagePart.Tool>())
        assertEquals(listOf(screenshot), receipt.parts.filterIsInstance<UIMessagePart.Image>())
        assertTrue(receipt.toText().contains("系统回执"))
        assertTrue(receipt.toText().contains("截图：成功"))
        assertTrue(receipt.toText().contains("识图：成功"))
        assertTrue(receipt.toText().contains("后续回复：续轮失败"))
        assertTrue(receipt.toText().contains("回复模型服务限流"))
        assertFalse(receipt.toText().contains("unfinished reply"))
        assertFalse(receipt.toText().contains("secret-response-body"))
    }

    @Test fun providerErrorCodeDoesNotInventAnHttpStatusInTheReceipt() {
        val requestFailure = HttpException("opaque", providerCode = "invalid_request_error")
        val requestReceipt = requireNotNull(sentinelFailureReply(messages(), screenshot, requestFailure))
        assertTrue(requestReceipt.toText().contains("服务拒绝了本次请求"))
        assertFalse(requestReceipt.toText().contains("HTTP 400"))

        val serverFailure = HttpException("opaque", providerCode = "server_error")
        val serverReceipt = requireNotNull(sentinelFailureReply(messages(), screenshot, serverFailure))
        assertTrue(serverReceipt.toText().contains("服务返回错误"))
        assertFalse(serverReceipt.toText().contains("HTTP 5xx"))
    }

    @Test fun missingOrUnexecutedSentinelDoesNotProduceAReceipt() {
        assertNull(sentinelFailureReply(emptyList(), null, Exception("429")))
        assertNull(sentinelFailureReply(messages(observed.copy(output = emptyList())), screenshot, Exception("429")))
        assertNull(sentinelFailureReply(messages(observed.copy(toolName = "other_tool")), screenshot, Exception("429")))
    }

    @Test fun failedVisionKeepsScreenshotWithoutClaimingRecognitionSucceeded() {
        val failedVision = observed.copy(output = listOf(UIMessagePart.Text(
            """{"status":"vision_request_failed","screenshot_captured":true,"vision_completed":false}""",
        )))
        val receipt = requireNotNull(sentinelFailureReply(messages(failedVision), screenshot, Exception("429")))
        assertTrue(receipt.toText().contains("截图：成功"))
        assertTrue(receipt.toText().contains("识图：未完成（vision_request_failed）"))
        assertEquals(listOf(screenshot), receipt.parts.filterIsInstance<UIMessagePart.Image>())
    }

    @Test fun userCancellationDoesNotDeliverAndStorageFailureDoesNotMaskProviderFailure() = runBlocking {
        val cancelled = CancellationException("obsolete observation")
        var deliveries = 0
        assertSame(cancelled, runCatching {
            preserveSentinelReplyOnFailure(messages(), screenshot, cancelled) { deliveries++ }
        }.exceptionOrNull())
        assertEquals(0, deliveries)

        val providerFailure = Exception("429")
        val storageFailure = Exception("disk full")
        assertSame(providerFailure, runCatching {
            preserveSentinelReplyOnFailure(messages(), screenshot, providerFailure) { throw storageFailure }
        }.exceptionOrNull())
        val suppressed = providerFailure.suppressed.single()
        assertEquals(storageFailure.javaClass, suppressed.javaClass)
        assertEquals(storageFailure.message, suppressed.message)
    }

    @Test fun expiredGenerationTimeoutStillDeliversCompletedEvidence() = runBlocking {
        var delivered: UIMessage? = null
        val thrown = runCatching {
            withTimeout(100L) {
                try {
                    awaitCancellation()
                } catch (error: TimeoutCancellationException) {
                    preserveSentinelReplyOnFailure(messages(), screenshot, error) {
                        currentCoroutineContext().ensureActive()
                        delivered = it
                    }
                }
            }
        }.exceptionOrNull()
        assertTrue(thrown is TimeoutCancellationException)
        assertEquals(listOf(observed, screenshot), requireNotNull(delivered).parts.drop(1))
    }

    @Test fun sentinelReplyEvidenceInheritsParallelTurnThoughtSignature() {
        val leadingTimeTool = UIMessagePart.Tool(
            toolCallId = "call_time",
            toolName = "get_time_info",
            input = "{}",
            output = listOf(UIMessagePart.Text("15:26")),
            metadata = kotlinx.serialization.json.buildJsonObject {
                put("google_function_call_id", kotlinx.serialization.json.JsonPrimitive("call_time"))
                put("thoughtSignature", kotlinx.serialization.json.JsonPrimitive("sig_parallel_0"))
            },
        )
        val unsignedSentinel = observed.copy(
            toolCallId = "call_sentinel",
            metadata = kotlinx.serialization.json.buildJsonObject {
                put("google_function_call_id", kotlinx.serialization.json.JsonPrimitive("call_sentinel"))
            },
        )
        val stepMessages = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(leadingTimeTool, unsignedSentinel)),
        )
        val evidence = sentinelReplyEvidence(stepMessages, screenshot = null)
        val preserved = evidence.single() as UIMessagePart.Tool
        assertEquals("sentinel_observe", preserved.toolName)
        assertEquals(
            kotlinx.serialization.json.JsonPrimitive("sig_parallel_0"),
            preserved.metadata?.get("thoughtSignature"),
        )
        assertEquals(
            kotlinx.serialization.json.JsonPrimitive("call_sentinel"),
            preserved.metadata?.get("google_function_call_id"),
        )
    }
}

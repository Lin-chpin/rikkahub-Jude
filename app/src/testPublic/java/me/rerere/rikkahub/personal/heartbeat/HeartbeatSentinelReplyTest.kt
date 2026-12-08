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
        assertTrue(receipt.parts.filterIsInstance<UIMessagePart.Tool>().isEmpty())
        assertEquals(listOf(screenshot), receipt.parts.filterIsInstance<UIMessagePart.Image>())
        assertEquals(
            listOf(observed.copy(metadata = null)),
            receipt.annotations.filterIsInstance<me.rerere.ai.ui.UIMessageAnnotation.HeartbeatToolCalls>()
                .single().calls,
        )
        assertTrue(receipt.getTools().isEmpty())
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
        val receipt = requireNotNull(delivered)
        assertEquals(listOf(screenshot), receipt.parts.drop(1))
        assertEquals(
            listOf(observed.copy(metadata = null)),
            receipt.annotations.filterIsInstance<me.rerere.ai.ui.UIMessageAnnotation.HeartbeatToolCalls>()
                .single().calls,
        )
    }

}

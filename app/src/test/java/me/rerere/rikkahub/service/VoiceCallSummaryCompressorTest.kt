package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class VoiceCallSummaryCompressorTest {
    private val speakers = CompressionSpeakers.from(" 小林 ", " 莉卡 ")
    private val known = CompressionKnownContextData("排除资料标记", emptyList())
    private val call = listOf(UIMessage.user("周五出发"))

    @Test
    fun directCallUsesOneDatedPromptWithNamesAndNoMemoryReceipts() = runBlocking {
        val prompts = mutableListOf<String>()
        val parts = listOf("emergent_memory", "memory_tool").map {
            UIMessagePart.Tool(it, it, "{}", output = listOf(UIMessagePart.Text("工具回执")))
        } + UIMessagePart.Text("截图显示九点")
        val messages = listOf(UIMessage.user("开始" + "中".repeat(4000)), UIMessage.assistant("").copy(parts = parts))
        val result = compressVoiceCall(messages, speakers, known) {
            prompts += it
            " 九点出发。\n\n 待确认。 "
        }
        assertEquals("九点出发。\n待确认。", result)
        val prompt = prompts.single()
        listOf("[小林]: 开始", "[莉卡]: 截图显示九点", messages.first().createdAt.date.toString(),
            "小林 = the historical user speaker", "莉卡 = the historical assistant speaker",
            "Fact quality rules:", "排除资料标记", "- 事件名：内容",
            "通话原语言", "先讲的在前", "合并到首次出现", "短通话写 1–3 条", "不按事实",
        ).forEach { assertTrue(it, it in prompt) }
        listOf("工具回执", "emergent_memory", "memory_tool", "two compact sections", "compact bullets",
            "rolling summary", "Summary budget", "{speaker_rules}", "{fact_quality_rules}",
        ).forEach { assertFalse(it, it in prompt) }
    }

    @Test
    fun normalizesListMarkersWithoutLosingEventOrderOrDecimalValues() = runBlocking {
        val result = compressVoiceCall(call, speakers, known) {
            " 1. 时间：九点\r\n\n2、集合：车站\n3) 车票：已买\n • 路线：东门\n* 费用：3.5 元\n-   温度：-2 度\n3.5 万元待确认 "
        }
        assertEquals("- 时间：九点\n- 集合：车站\n- 车票：已买\n- 路线：东门\n- 费用：3.5 元\n- 温度：-2 度\n3.5 万元待确认", result)
    }

    @Test
    fun onlyWindowOverflowTriggersLargeBlocksAndOneOrderedMerge() = runBlocking {
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        val messages = List(9) { UIMessage.user("事件$it" + "中".repeat(16000)) }
        val result = compressVoiceCall(messages, speakers, known) { prompt ->
            prompts += prompt
            when {
                "总结整通通话" in prompt -> throw HttpException("context_length_exceeded", statusCode = 400)
                "Extract compact" in prompt -> {
                    assertFalse("- 事件名：内容" in prompt)
                    Regex("事件[0-9]").findAll(prompt).joinToString(" ") { it.value }
                }
                else -> "合并完成"
            }
        }
        assertEquals("合并完成", result)
        assertTrue("事件0" in prompts.first() && "事件8" in prompts.first())
        assertTrue(prompts.count { "Extract compact" in it } in 2..4)
        assertTrue(prompts.all { "排除资料标记" in it && "two compact sections" !in it })
        val merge = prompts.single { "合并同一通话" in it }
        assertTrue("- 事件名：内容" in merge)
        assertEquals(messages.indices.map { "事件$it" }, Regex("事件[0-9]").findAll(merge).map { it.value }.toList())
    }

    @Test
    fun oversizedMonologueKeepsTheMiddleWhenExtractingFacts() = runBlocking {
        val message = UIMessage.user("开头" + "中".repeat(40000) + "关键决定" + "中".repeat(40000) + "结尾")
        val result = compressVoiceCall(listOf(message), speakers, known) { prompt ->
            when {
                "总结整通通话" in prompt -> throw HttpException("context_length_exceeded", statusCode = 400)
                "Extract compact" in prompt -> {
                    assertTrue(message.createdAt.date.toString() in prompt)
                    assertTrue("[小林]:" in prompt)
                    if (prompt.length > 35000) throw HttpException("context_length_exceeded", statusCode = 400)
                    Regex("开头|关键决定|结尾").findAll(prompt).joinToString { it.value }.ifBlank { "其他事实" }
                }
                else -> {
                    assertTrue(prompt.indexOf("关键决定") > prompt.indexOf("开头"))
                    assertTrue(prompt.indexOf("结尾") > prompt.indexOf("关键决定"))
                    "保留决定"
                }
            }
        }
        assertEquals("保留决定", result)
    }

    @Test
    fun eachMemorySourceAndPointersTriggerOneTargetedCleanup() = runBlocking {
        val longTerm = MemoryDedupeTarget(false, "常用路线", emptyList(), "周末固定乘地铁去图书馆")
        val emergent = MemoryDedupeTarget(true, "项目", listOf("会议", "清单"), "讨论了安排")
        for ((draft, target) in listOf(longTerm.body to longTerm, "会议清单" to emergent, "已存记忆" to null)) {
            val prompts = mutableListOf<String>()
            val result = compressVoiceCall(call, speakers, known.copy(dedupeTargets = listOfNotNull(target))) {
                prompts += it
                if (prompts.size == 1) "$draft，周五出发。" else "周五出发。"
            }
            assertEquals("周五出发。", result)
            assertEquals(2, prompts.size)
            val cleanup = prompts.last()
            assertTrue("<audit_hits>" in cleanup && "排除资料标记" in cleanup)
            assertTrue((target?.title ?: "pointer:") in cleanup)
            assertTrue("$draft，周五出发。" in cleanup && "- 事件名：内容" in cleanup)
        }
    }

    @Test
    fun residentPromptOverlapDoesNotTriggerVoiceMemoryCleanup() = runBlocking {
        val setting = "周末固定乘地铁去图书馆"
        val context = known.copy(
            promptSection = "Resident mode: 出行\n$setting",
            residentPromptTargets = listOf(ResidentPromptTarget("resident_mode", "出行", setting)),
        )
        var calls = 0
        val result = compressVoiceCall(call, speakers, context) { prompt ->
            calls++
            assertTrue(setting in prompt)
            "$setting，周五出发。"
        }
        assertEquals(1, calls)
        assertEquals("$setting，周五出发。", result)
    }

    @Test
    fun persistentOverlapKeepsTheRewriteAfterOneCleanup() = runBlocking {
        val memory = MemoryDedupeTarget(true, "出行", listOf("地铁", "周五"), "旧行程")
        var calls = 0
        val result = compressVoiceCall(call, speakers, known.copy(dedupeTargets = listOf(memory))) {
            if (++calls == 1) "周五坐地铁" else "周五改乘地铁二号线"
        }
        assertEquals("周五改乘地铁二号线", result)
        assertEquals(2, calls)
    }

    @Test
    fun transcriptResolverReceivesTheOriginalAudioUrl() = runBlocking {
        val message = UIMessage.user("").copy(parts = listOf(UIMessagePart.Audio(url = "audio-url")))
        val result = compressVoiceCall(listOf(message), speakers, known, audioTranscriptResolver = {
            assertEquals("audio-url", it)
            "转写内容"
        }) {
            assertTrue("[语音消息] 转写内容" in it)
            "总结"
        }
        assertEquals("总结", result)
    }

    @Test
    fun cancellationAndOtherFailuresNeverStartExtraction() = runBlocking {
        for (failure in listOf(CancellationException("context window"), HttpException("quota", statusCode = 429))) {
            var calls = 0
            val error = runCatching {
                compressVoiceCall(call, speakers, known) { calls++; throw failure }
            }.exceptionOrNull()
            assertSame(failure, error)
            assertEquals(1, calls)
        }
    }
}

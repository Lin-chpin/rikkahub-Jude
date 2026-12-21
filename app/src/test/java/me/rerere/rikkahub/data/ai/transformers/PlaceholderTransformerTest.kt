package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

class PlaceholderTransformerTest {
    @Test
    fun longHistoryPreservesEveryPartWithoutResolvingUnusedValues() {
        val history = List(1500) { i ->
            UIMessage.user("历史 $i").copy(parts = listOf(
                UIMessagePart.Text("历史 $i"),
                UIMessagePart.Text("""{"id":$i}"""),
                UIMessagePart.Text("{unknown}"),
            ))
        }
        val result = PlaceholderTransformer.expandMessages(history, "") { key, _ ->
            error("Unexpected lookup of $key")
        }
        assertEquals(history, result)
        assertNotSame(history.first().parts.first(), result.first().parts.first())
    }

    @Test
    fun preservesExpansionOrderAndReadsDynamicValuesOncePerMatchingPart() {
        val calls = mutableListOf<String>()
        val input = UIMessage.system("").copy(parts = listOf(
            UIMessagePart.Text("{{assistant_system_prompt}} {{// ignored {user} }}{{random::ok}}"),
            UIMessagePart.Text("a {{trim}} b {BATTERY_LEVEL} {{battery_level}}"),
            UIMessagePart.Text("{battery_level} {{lastUserMessage}}"),
            UIMessagePart.Text("unchanged"),
        ))
        val last = UIMessage.user("latest {char}")
        var battery = 80
        val result = PlaceholderTransformer.expandMessages(listOf(input, last), "{{CHAR}}") { key, _ ->
            calls.add(key)
            when (key) {
                "char" -> "{user}"
                "user" -> "Alex"
                "battery_level" -> (++battery).toString()
                else -> error(key)
            }
        }
        assertEquals(listOf("char", "user", "battery_level", "battery_level", "char", "user"), calls)
        assertEquals(listOf(
            input.copy(parts = listOf(
                UIMessagePart.Text("Alex ok"),
                UIMessagePart.Text("ab 81 81"),
                UIMessagePart.Text("82 latest {char}"),
                input.parts.last(),
            )),
            last.copy(parts = listOf(UIMessagePart.Text("latest Alex"))),
        ), result)
    }
}

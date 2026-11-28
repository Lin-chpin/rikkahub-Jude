package me.rerere.rikkahub.data.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class AsrVocabularyReplacerTest {
    @Test
    fun replacesSingleAndMultipleAliases() {
        val replacer = AsrVocabularyReplacer(
            """
                Open AI,OpenAI=OpenAI
                Rika=Rikka
            """.trimIndent()
        )

        assertEquals("OpenAI and Rikka", replacer.replace("Open AI and Rika"))
    }

    @Test
    fun prefersTheLongestMatchAtTheSamePosition() {
        val replacer = AsrVocabularyReplacer(
            """
                AI=Artificial Intelligence
                OpenAI=Open AI
            """.trimIndent()
        )

        assertEquals("Open AI and Artificial Intelligence", replacer.replace("OpenAI and AI"))
    }

    @Test
    fun ignoresCommentsBlankLinesAndMalformedRules() {
        val replacer = AsrVocabularyReplacer(
            """
                # ASR vocabulary
                  
                wrong=right
                no separator
                =blank key
                wrong=
            """.trimIndent()
        )

        assertEquals("right", replacer.replace("wrong"))
        assertEquals("no separator", replacer.replace("no separator"))
    }

    @Test
    fun ignoresBlankAliasesWithoutDiscardingValidAliasesOnTheLine() {
        val replacer = AsrVocabularyReplacer(", wrong, , another = correct")

        assertEquals("correct and correct", replacer.replace("wrong and another"))
    }

    @Test
    fun emptyOrMalformedRulesLeaveTranscriptUnchanged() {
        assertEquals("unchanged", AsrVocabularyReplacer("").replace("unchanged"))
        assertEquals(
            "unchanged",
            AsrVocabularyReplacer("# comment\nnot a rule\n=missing key\nwrong=")
                .replace("unchanged")
        )
    }
}

package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillFileImportParserTest {
    @Test
    fun acceptsStandardFilenameIgnoringCase() {
        val result = SkillFileImportParser.validate("skill.md", validSkill)

        assertEquals(
            SkillFileValidation.Valid("sample-skill", validSkill),
            result,
        )
    }

    @Test
    fun acceptsMissingDisplayNameWhenFrontmatterIsValid() {
        val result = SkillFileImportParser.validate(null, validSkill)

        assertTrue(result is SkillFileValidation.Valid)
    }

    @Test
    fun acceptsOtherMarkdownFilesWithSkillMetadata() {
        val result = SkillFileImportParser.validate("README.md", validSkill)

        assertEquals(
            SkillFileValidation.Valid("sample-skill", validSkill),
            result,
        )
        assertEquals(
            SkillFileValidation.Invalid(SkillFileImportError.INVALID_FILE),
            SkillFileImportParser.validate("README.txt", validSkill),
        )
    }

    @Test
    fun requiresNameDescriptionAndSafeDirectoryName() {
        assertEquals(
            SkillFileValidation.Invalid(SkillFileImportError.MISSING_NAME),
            SkillFileImportParser.validate("SKILL.md", "---\ndescription: A skill\n---\nbody"),
        )
        assertEquals(
            SkillFileValidation.Invalid(SkillFileImportError.MISSING_DESCRIPTION),
            SkillFileImportParser.validate("SKILL.md", "---\nname: sample-skill\n---\nbody"),
        )
        assertEquals(
            SkillFileValidation.Invalid(SkillFileImportError.INVALID_NAME),
            SkillFileImportParser.validate(
                "SKILL.md",
                "---\nname: ../outside\ndescription: A skill\n---\nbody",
            ),
        )
    }

    private companion object {
        const val validSkill = "---\nname: sample-skill\ndescription: A skill\n---\nDo the work."
    }
}

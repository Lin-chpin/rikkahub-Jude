package me.rerere.rikkahub.data.files

sealed interface SkillFileImportResult {
    data class Imported(val name: String) : SkillFileImportResult
    data class Failed(val reason: SkillFileImportError) : SkillFileImportResult
}

enum class SkillFileImportError {
    INVALID_FILE,
    MISSING_NAME,
    MISSING_DESCRIPTION,
    INVALID_NAME,
    ALREADY_EXISTS,
    READ_FAILED,
    SAVE_FAILED,
}

internal sealed interface SkillFileValidation {
    data class Valid(val name: String, val content: String) : SkillFileValidation
    data class Invalid(val error: SkillFileImportError) : SkillFileValidation
}

internal object SkillFileImportParser {
    fun validate(displayName: String?, content: String): SkillFileValidation {
        val filename = displayName?.substringAfterLast('/')?.substringAfterLast('\\')
        if (filename != null && !filename.equals("SKILL.md", ignoreCase = true)) {
            return SkillFileValidation.Invalid(SkillFileImportError.INVALID_FILE)
        }

        val normalizedContent = content.removePrefix("\uFEFF")
        val frontmatter = SkillFrontmatterParser.parse(normalizedContent)
        val name = frontmatter["name"]?.trim().orEmpty()
        if (name.isBlank()) {
            return SkillFileValidation.Invalid(SkillFileImportError.MISSING_NAME)
        }
        if (!SkillPaths.isValidSkillName(name)) {
            return SkillFileValidation.Invalid(SkillFileImportError.INVALID_NAME)
        }
        if (frontmatter["description"].isNullOrBlank()) {
            return SkillFileValidation.Invalid(SkillFileImportError.MISSING_DESCRIPTION)
        }

        return SkillFileValidation.Valid(name, normalizedContent)
    }
}

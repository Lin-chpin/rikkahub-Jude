package me.rerere.rikkahub.data.files

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore

class SkillManager(
    private val context: Context,
    private val settingsStore: SettingsStore,
) {
    companion object {
        private const val TAG = "SkillManager"
        const val BUILT_IN_USER_GUIDE_NAME = "app-user-guide"
        const val BUILT_IN_USER_GUIDE_ASSET_PATH = "skills/app-user-guide/SKILL.md"
    }

    @Volatile
    private var builtInSkillsSynced = false

    fun ensureBuiltInSkillsInstalled() {
        if (builtInSkillsSynced) return
        synchronized(this) {
            if (builtInSkillsSynced) return
            runCatching {
                val assetContent = context.assets.open(BUILT_IN_USER_GUIDE_ASSET_PATH)
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                val targetFile = resolveSkillDir(BUILT_IN_USER_GUIDE_NAME)?.resolve("SKILL.md") ?: return@runCatching
                val prefs = context.getSharedPreferences("bundled_skills", Context.MODE_PRIVATE)
                val previous = prefs.getString(BUILT_IN_USER_GUIDE_NAME, null)
                val current = if (targetFile.exists()) targetFile.readText() else null
                val refresh = shouldRefreshGuide(previous, current, assetContent)
                if (refresh) {
                    targetFile.parentFile?.mkdirs()
                    val output = AtomicFile(targetFile)
                    val stream = output.startWrite()
                    try {
                        stream.write(assetContent.toByteArray())
                        output.finishWrite(stream)
                    } catch (error: Exception) {
                        output.failWrite(stream)
                        throw error
                    }
                }
                val marker = guideSyncMarker(previous, current, assetContent, refresh)
                if (previous != marker) {
                    prefs.edit().putString(BUILT_IN_USER_GUIDE_NAME, marker).apply()
                }
            }.onFailure { error ->
                Log.w(TAG, "ensureBuiltInSkillsInstalled: Failed to sync built-in skill", error)
            }.onSuccess { builtInSkillsSynced = true }
        }
    }

    fun getSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.SKILLS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listSkills(): List<SkillMetadata> {
        ensureBuiltInSkillsInstalled()
        val skillsDir = getSkillsDir()
        return skillsDir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                val skillFile = dir.resolve("SKILL.md")
                if (!skillFile.exists()) return@mapNotNull null
                parseSkillFile(skillFile, dir)
            }
            ?: emptyList()
    }

    fun readSkillBody(skillName: String): String? {
        ensureBuiltInSkillsInstalled()
        val skillFile = resolveSkillDir(skillName)?.resolve("SKILL.md") ?: return null
        if (!skillFile.exists()) return null
        return SkillFrontmatterParser.extractBody(skillFile.readText())
    }

    fun readSkillContent(skillName: String): String? {
        ensureBuiltInSkillsInstalled()
        val skillFile = resolveSkillDir(skillName)?.resolve("SKILL.md") ?: return null
        if (!skillFile.exists()) return null
        return skillFile.readText()
    }

    fun saveSkill(name: String, content: String): SkillMetadata? {
        val skillDir = resolveSkillDir(name) ?: return null
        skillDir.mkdirs()
        val skillFile = skillDir.resolve("SKILL.md")
        skillFile.writeText(content)
        return parseSkillFile(skillFile, skillDir)
    }

    suspend fun importSkillFile(uri: Uri): SkillFileImportResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameColumn >= 0) cursor.getString(nameColumn) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        val content = runCatching {
            resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull() ?: return@withContext SkillFileImportResult.Failed(SkillFileImportError.READ_FAILED)

        val validated = when (val validation = SkillFileImportParser.validate(displayName, content)) {
            is SkillFileValidation.Invalid -> {
                return@withContext SkillFileImportResult.Failed(validation.error)
            }

            is SkillFileValidation.Valid -> validation
        }

        val skillDir = resolveSkillDir(validated.name)
            ?: return@withContext SkillFileImportResult.Failed(SkillFileImportError.INVALID_NAME)
        if (skillDir.exists()) {
            return@withContext SkillFileImportResult.Failed(SkillFileImportError.ALREADY_EXISTS)
        }

        val saved = saveSkillFilesAtomically(
            skillName = validated.name,
            files = mapOf("SKILL.md" to validated.content),
            replaceExisting = false,
        )
        if (!saved) {
            val error = if (skillDir.exists()) {
                SkillFileImportError.ALREADY_EXISTS
            } else {
                SkillFileImportError.SAVE_FAILED
            }
            return@withContext SkillFileImportResult.Failed(error)
        }

        SkillFileImportResult.Imported(validated.name)
    }

    suspend fun deleteSkill(name: String): Boolean = withContext(Dispatchers.IO) {
        val skillDir = resolveSkillDir(name) ?: return@withContext false
        val deleted = skillDir.deleteRecursively()
        if (deleted) {
            settingsStore.update { settings ->
                settings.copy(
                    assistants = settings.assistants.map { assistant ->
                        if (assistant.enabledSkills.contains(name)) {
                            assistant.copy(enabledSkills = assistant.enabledSkills - name)
                        } else {
                            assistant
                        }
                    }
                )
            }
        }
        deleted
    }

    fun getSkillDir(skillName: String): File? = resolveSkillDir(skillName)

    fun saveSkillFile(skillName: String, relativePath: String, content: String): Boolean {
        val skillDir = resolveSkillDir(skillName) ?: return false
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return false
        target.parentFile?.mkdirs()
        target.writeText(content)
        return true
    }

    fun saveSkillFilesAtomically(
        skillName: String,
        files: Map<String, String>,
        replaceExisting: Boolean = true,
    ): Boolean {
        val skillsDir = getSkillsDir()
        val targetDir = resolveSkillDir(skillName) ?: return false
        val stagingDir = createTempSkillDir(skillsDir, skillName, "staging") ?: return false
        var backupDir: File? = null

        try {
            for ((relativePath, content) in files) {
                val target = SkillPaths.resolveSkillFile(stagingDir, relativePath) ?: return false
                target.parentFile?.mkdirs()
                target.writeText(content)
            }

            if (!stagingDir.resolve("SKILL.md").exists()) return false

            if (targetDir.exists()) {
                if (!replaceExisting) return false
                backupDir = createTempSkillDir(skillsDir, skillName, "backup") ?: return false
                if (!targetDir.renameTo(backupDir)) return false
            }

            if (!stagingDir.renameTo(targetDir)) {
                if (backupDir != null && !targetDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                return false
            }

            backupDir?.deleteRecursively()
            return true
        } catch (e: Exception) {
            Log.w(TAG, "saveSkillFilesAtomically: Failed to save $skillName", e)
            if (backupDir != null && !targetDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            return false
        } finally {
            if (stagingDir.exists()) {
                stagingDir.deleteRecursively()
            }
            if (backupDir?.exists() == true && targetDir.exists()) {
                backupDir.deleteRecursively()
            }
        }
    }

    fun deleteSkillFile(skillName: String, relativePath: String): Boolean {
        val skillDir = resolveSkillDir(skillName) ?: return false
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return false
        return target.delete()
    }

    fun resolveSkillFile(skillName: String, relativePath: String): File? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        return SkillPaths.resolveSkillFile(skillDir, relativePath)
    }

    private fun resolveSkillDir(skillName: String): File? {
        return SkillPaths.resolveSkillDir(getSkillsDir(), skillName)
    }

    private fun createTempSkillDir(skillsRoot: File, skillName: String, suffix: String): File? {
        repeat(100) { attempt ->
            val candidate = skillsRoot.resolve(".$skillName.$suffix.$attempt.tmp")
            if (!candidate.exists() && candidate.mkdirs()) {
                return candidate
            }
        }
        return null
    }

    private fun parseSkillFile(skillFile: File, skillDir: File): SkillMetadata? {
        return runCatching {
            val content = skillFile.readText()
            val frontmatter = SkillFrontmatterParser.parse(content)
            val name = frontmatter["name"]?.takeIf { it.isNotBlank() } ?: return null
            val description = frontmatter["description"]?.takeIf { it.isNotBlank() } ?: return null
            SkillMetadata(
                name = name,
                description = description,
                compatibility = frontmatter["compatibility"],
                allowedTools = frontmatter["allowed-tools"]?.split(" ")?.filter { it.isNotBlank() } ?: emptyList(),
                skillDir = skillDir,
            )
        }.getOrElse {
            Log.w(TAG, "parseSkillFile: Failed to parse ${skillFile.absolutePath}", it)
            null
        }
    }
}

// Versions before the first sync marker only left the guide itself on disk.
private val legacyGuides = setOf(
    "54286a0627511692d8a98928ab92469ed23c38d8b601044d1b591fbb63faa209",
    "2edffc26c36a1f97c67d01106a0ec54900314457fa430126c7e3188b77cc2123",
    "cdc8c0e5e9151be203bde70fe148741d3367fd0e2b681c5501c252a861784547",
)

// A pre-marker custom copy also counts as migrated. Its later deletion must survive restart.
internal fun guideSyncMarker(previous: String?, current: String?, bundled: String, refreshed: Boolean): String =
    if (refreshed || current == bundled) bundled else previous ?: bundled

internal fun shouldRefreshGuide(previous: String?, current: String?, bundled: String): Boolean {
    if (current == bundled) return false
    if (previous != null || current == null) return previous == current
    val normalized = current.replace("\r\n", "\n")
    return MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray()).toHexString() in legacyGuides
}

data class SkillMetadata(
    val name: String,
    val description: String,
    val compatibility: String? = null,
    val allowedTools: List<String> = emptyList(),
    val skillDir: File,
) {
    val skillFile: File get() = skillDir.resolve("SKILL.md")
}

object SkillFrontmatterParser {
    private val frontmatterEndRegex = Regex("""\r?\n---(?:\r?\n|$)""")

    fun parse(content: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        if (!content.startsWith("---")) return result
        val endRange = findFrontmatterEndRange(content) ?: return result
        val yaml = content.substring(3, endRange.first).trim()
        yaml.lines().forEach { line ->
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val key = line.substring(0, colonIdx).trim()
                val value = line.substring(colonIdx + 1).trim().removeSurrounding("\"")
                if (key.isNotBlank() && value.isNotBlank()) {
                    result[key] = value
                }
            }
        }
        return result
    }

    fun extractBody(content: String): String {
        if (!content.startsWith("---")) return content
        val endRange = findFrontmatterEndRange(content) ?: return content
        return content.substring(endRange.last + 1).trimStart('\r', '\n')
    }

    private fun findFrontmatterEndRange(content: String): IntRange? {
        if (!content.startsWith("---")) return null
        return frontmatterEndRegex.find(content, startIndex = 3)?.range
    }
}

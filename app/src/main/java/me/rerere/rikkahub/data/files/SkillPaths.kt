package me.rerere.rikkahub.data.files

import java.io.File

internal object SkillPaths {
    fun isValidSkillName(skillName: String): Boolean {
        return skillName.isNotBlank() &&
            skillName != "." &&
            skillName != ".." &&
            !skillName.contains('/') &&
            !skillName.contains('\\')
    }

    fun resolveSkillDir(skillsRoot: File, skillName: String): File? {
        if (!isValidSkillName(skillName)) return null

        val canonicalRoot = skillsRoot.canonicalFile
        val canonicalDir = canonicalRoot.resolve(skillName).canonicalFile
        val parent = canonicalDir.parentFile ?: return null

        if (parent != canonicalRoot) return null
        if (!canonicalDir.isSameOrInside(canonicalRoot)) return null

        return canonicalDir
    }

    fun resolveSkillFile(skillDir: File, relativePath: String): File? {
        if (relativePath.isBlank()) return null

        val canonicalSkillDir = skillDir.canonicalFile
        val canonicalTarget = canonicalSkillDir.resolve(relativePath).canonicalFile

        return canonicalTarget.takeIf { it.isSameOrInside(canonicalSkillDir) }
    }

    private fun File.isSameOrInside(root: File): Boolean {
        val rootPath = root.canonicalFile.path
        val currentPath = canonicalFile.path
        return currentPath == rootPath || currentPath.startsWith(rootPath + File.separator)
    }
}

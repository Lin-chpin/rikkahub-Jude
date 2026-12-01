package me.rerere.rikkahub.ui.pages.extensions

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.content.FileProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dokar.sonner.Toaster
import com.dokar.sonner.rememberToasterState
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SkillFileImportEntryTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context by lazy {
        InstrumentationRegistry.getInstrumentation().targetContext
    }
    private val skillName = "instrumented-skill-import-${UUID.randomUUID().toString().take(8)}"
    private val skillDir by lazy {
        context.filesDir.resolve(FileFolders.SKILLS).resolve(skillName)
    }
    private val sourceDir by lazy {
        context.cacheDir.resolve("skill-import-entry-test").apply { mkdirs() }
    }
    private val sourceFile by lazy { sourceDir.resolve("helper.md") }
    private val resultRegistry = RecordingActivityResultRegistry()

    @Before
    fun setUp() {
        skillDir.deleteRecursively()
        sourceDir.deleteRecursively()
        sourceDir.mkdirs()
        composeRule.setContent {
            val toasterState = rememberToasterState()
            androidx.compose.runtime.CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides RegistryOwner(resultRegistry),
                LocalNavController provides Navigator(mutableListOf(Screen.Skills)),
                LocalToaster provides toasterState,
            ) {
                RikkahubTheme {
                    Toaster(
                        state = toasterState,
                        darkTheme = false,
                        richColors = true,
                        alignment = Alignment.TopCenter,
                        showCloseButton = true,
                    )
                    SkillsPage()
                }
            }
        }
    }

    @After
    fun tearDown() {
        skillDir.deleteRecursively()
        sourceDir.deleteRecursively()
    }

    @Test
    fun chooseSkillFile_readsAndSavesIt_andDoesNotOverwriteAnExistingSkill() {
        val firstContent = skillContent("First imported body")
        writeSource(firstContent)

        openFilePickerFromSkillsPage()
        assertArrayEquals(arrayOf("text/*", "application/octet-stream"), resultRegistry.launchedMimeTypes)
        composeRule.runOnUiThread { resultRegistry.dispatchSelectedFile(sourceUri()) }

        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(skillName).fetchSemanticsNodes().isNotEmpty() &&
                skillDir.resolve("SKILL.md").isFile
        }
        assertEquals(firstContent, skillDir.resolve("SKILL.md").readText())
        composeRule.onAllNodesWithText(skillName).assertCountEquals(1)

        writeSource(skillContent("Replacement body must not be saved"))
        openFilePickerFromSkillsPage()
        composeRule.runOnUiThread { resultRegistry.dispatchSelectedFile(sourceUri()) }

        composeRule.onNodeWithText(
            context.getString(
                R.string.skills_page_import_failed,
                context.getString(R.string.skills_page_import_file_exists),
            ),
            substring = true,
        ).assertExists()
        assertEquals(firstContent, skillDir.resolve("SKILL.md").readText())
        composeRule.onAllNodesWithText(skillName).assertCountEquals(1)
    }

    private fun openFilePickerFromSkillsPage() {
        composeRule.onNodeWithContentDescription(
            context.getString(R.string.skills_page_import_from_github),
        ).performClick()
        composeRule.onNodeWithText(context.getString(R.string.skills_page_import_file)).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { resultRegistry.launchedMimeTypes != null }
    }

    private fun sourceUri(): Uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        sourceFile,
    )

    private fun writeSource(content: String) {
        sourceFile.writeText(content)
    }

    private fun skillContent(body: String) = """---
name: $skillName
description: Device test skill import
---

$body
"""

    private class RegistryOwner(
        override val activityResultRegistry: ActivityResultRegistry,
    ) : androidx.activity.result.ActivityResultRegistryOwner

    private class RecordingActivityResultRegistry : ActivityResultRegistry() {
        @Volatile
        var launchedMimeTypes: Array<String>? = null
            private set

        private var launchedRequestCode: Int? = null

        override fun <I : Any?, O : Any?> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            check(contract is androidx.activity.result.contract.ActivityResultContracts.OpenDocument)
            @Suppress("UNCHECKED_CAST")
            launchedMimeTypes = input as Array<String>
            launchedRequestCode = requestCode
        }

        fun dispatchSelectedFile(uri: Uri) {
            val requestCode = checkNotNull(launchedRequestCode)
            dispatchResult(
                requestCode,
                Activity.RESULT_OK,
                Intent(Intent.ACTION_OPEN_DOCUMENT).setData(uri),
            )
            launchedRequestCode = null
            launchedMimeTypes = null
        }
    }
}

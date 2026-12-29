package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController

internal data class LookupEntry(val title: Int, val parent: Int, val route: Screen, val aliases: String = "") {
    fun matches(query: String, label: String, group: String): Boolean =
        query.trim().split(Regex("\\s+")).all { term ->
            sequenceOf(label, aliases, group).any { it.contains(term, ignoreCase = true) }
        }
}

private val GENERAL = R.string.setting_page_general_settings
private val SERVICE = R.string.setting_page_model_and_services
private val PREF = R.string.setting_page_preferences
private val MODEL = R.string.setting_page_default_model
private val VOICE = R.string.setting_page_tts_service

internal val lookupEntries = listOf(
    LookupEntry(R.string.speech_tab_asr, VOICE, Screen.LookupSpeech(1), "ASR 语音识别 转写"),
    LookupEntry(R.string.speech_tab_tts, VOICE, Screen.LookupSpeech(0), "TTS 语音合成 朗读"),
    LookupEntry(R.string.liquid_glass_title, PREF, Screen.SettingLiquidGlass, "玻璃 blur glass 模糊 透明度"),
    LookupEntry(R.string.setting_model_page_ocr_model, MODEL, Screen.LookupModel(4), "OCR 图片识别 文字识别"),
    LookupEntry(R.string.stickers_title, GENERAL, Screen.Stickers, "贴纸 stickers"),
    LookupEntry(R.string.image_reference_title, GENERAL, Screen.SettingImageReference, "参考图"),
    LookupEntry(R.string.setting_page_user_guide, R.string.setting_page_about, Screen.SettingUserGuide, "指南 help"),
    LookupEntry(PREF, GENERAL, Screen.SettingPreferences),
    LookupEntry(R.string.setting_page_assistant, GENERAL, Screen.Assistant),
    LookupEntry(R.string.setting_page_extensions, GENERAL, Screen.Extensions, "技能 skills"),
    LookupEntry(R.string.setting_page_preferences_theme, PREF, Screen.SettingPreferencesTheme, "外观 theme"),
    LookupEntry(R.string.setting_page_preferences_notification, PREF, Screen.SettingPreferencesNotification),
    LookupEntry(R.string.setting_page_preferences_general, PREF, Screen.SettingPreferencesGeneral),
    LookupEntry(R.string.setting_page_preferences_ui, PREF, Screen.SettingPreferencesUI, "UI 聊天界面"),
    LookupEntry(MODEL, SERVICE, Screen.SettingModels),
    LookupEntry(R.string.setting_model_page_chat_model, MODEL, Screen.LookupModel(0)),
    LookupEntry(R.string.setting_model_page_title_model, MODEL, Screen.LookupModel(1)),
    LookupEntry(R.string.setting_model_page_suggestion_model, MODEL, Screen.LookupModel(2)),
    LookupEntry(R.string.setting_model_page_translate_model, MODEL, Screen.LookupModel(3)),
    LookupEntry(R.string.setting_model_page_image_generation_model, MODEL, Screen.LookupModel(5)),
    LookupEntry(R.string.setting_model_page_compress_model, MODEL, Screen.LookupModel(6)),
    LookupEntry(R.string.setting_model_page_mcp_semantic_model, MODEL, Screen.LookupModel(7), "MCP 语义"),
    LookupEntry(R.string.setting_page_providers, SERVICE, Screen.SettingProvider, "API 供应商 provider"),
    LookupEntry(R.string.setting_page_search_service, SERVICE, Screen.SettingSearch, "联网 search"),
    LookupEntry(VOICE, SERVICE, Screen.SettingSpeech),
    LookupEntry(R.string.setting_page_mcp, SERVICE, Screen.SettingMcp, "MCP"),
    LookupEntry(R.string.setting_page_data_backup, R.string.setting_page_data_settings, Screen.Backup, "恢复 backup"),
    LookupEntry(R.string.setting_page_chat_storage, R.string.setting_page_data_settings, Screen.SettingFiles, "文件 附件"),
    LookupEntry(R.string.setting_page_weather_mcp, R.string.settings, Screen.Weather),
    LookupEntry(R.string.setting_page_usage_tracker, R.string.settings, Screen.UsageTracker),
    LookupEntry(R.string.setting_page_about, R.string.settings, Screen.SettingAbout),
    LookupEntry(R.string.setting_page_request_logs, R.string.setting_page_about, Screen.Log),
)

@Composable
internal fun SettingsLookup() {
    val nav = LocalNavController.current
    var query by rememberSaveable { mutableStateOf("") }
    var first by rememberSaveable { mutableStateOf(true) }
    val focus = remember { FocusRequester() }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    val matches = lookupEntries.filter { entry ->
        entry.matches(query, stringResource(entry.title), stringResource(entry.parent))
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            BackButton()
            OutlinedTextField(
                value = query,
                onValueChange = { query = it; list.requestScrollToItem(0) },
                placeholder = { Text(stringResource(R.string.lookup_title)) },
                singleLine = true,
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { query = ""; list.requestScrollToItem(0) }) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.lookup_clear))
                    }
                },
                modifier = Modifier.weight(1f).padding(end = 12.dp).focusRequester(focus)
            )
        }
        if (matches.isEmpty()) Text(stringResource(R.string.lookup_empty), Modifier.padding(24.dp))
        LazyColumn(state = list) {
            items(matches, key = { it.title }) { item ->
                ListItem(
                    headlineContent = { Text(stringResource(item.title)) },
                    supportingContent = { Text(stringResource(item.parent)) },
                    modifier = Modifier.clickable { nav.navigate(item.route) }
                )
            }
        }
    }
    LaunchedEffect(Unit) {
        if (first) {
            first = false
            focus.requestFocus()
        }
    }
}

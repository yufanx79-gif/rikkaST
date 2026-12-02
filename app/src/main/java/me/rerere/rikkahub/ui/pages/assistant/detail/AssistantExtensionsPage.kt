package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.st.runtime.listCardScripts
import me.rerere.rikkahub.data.st.runtime.listGlobalScripts
import me.rerere.rikkahub.data.st.runtime.listPresetScriptBuckets
import me.rerere.rikkahub.ui.components.ai.EmbeddedRegexSection
import me.rerere.rikkahub.ui.components.ai.ExtensionEmptyState
import me.rerere.rikkahub.ui.components.ai.LorebooksContent
import me.rerere.rikkahub.ui.components.ai.ModeInjectionsContent
import me.rerere.rikkahub.ui.components.ai.PresetManagementSection
import me.rerere.rikkahub.ui.components.ai.QuickMessagesContent
import me.rerere.rikkahub.ui.components.ai.SkillsContent
import me.rerere.rikkahub.ui.components.ai.TavernScriptsSection
import me.rerere.rikkahub.ui.components.ai.ThirdPartyExtensionsSection
import me.rerere.rikkahub.ui.components.ai.togglePresetEntryForAssistant
import me.rerere.rikkahub.ui.components.ai.togglePresetGroupForAssistant
import me.rerere.rikkahub.ui.components.ui.PageScaffold
import me.rerere.rikkahub.ui.context.LocalNavController
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

private data class ExtensionTabSpec(
    val label: String,
    val activeCount: Int,
)

@Composable
fun AssistantExtensionsPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState { 8 }
    val chipListState = rememberLazyListState()

    val enabledRegexCount = remember(assistant.tavernData) {
        assistant.tavernData?.embeddedRegexScripts.orEmpty().count { !it.disabled }
    }
    val enabledPresetCount = remember(settings.modeInjections, assistant.modeInjectionIds) {
        settings.modeInjections.count { it.enabled && it.id in assistant.modeInjectionIds }
    }
    val enabledScriptCount = remember(assistant.tavernData, settings.tavernGlobalScripts, settings.tavernPresetScripts) {
        val card = runCatching { listCardScripts(assistant).count { it.enabled } }.getOrDefault(0)
        val global = runCatching { listGlobalScripts(settings.tavernGlobalScripts).count { it.enabled } }.getOrDefault(0)
        val preset = runCatching {
            listPresetScriptBuckets(settings.tavernPresetScripts).values.sumOf { list -> list.count { it.enabled } }
        }.getOrDefault(0)
        card + global + preset
    }
    val enabledThirdPartyCount = 0

    val tabs = listOf(
        ExtensionTabSpec(
            label = stringResource(R.string.assistant_extensions_page_tab_quick_messages),
            activeCount = assistant.quickMessageIds.count { qid -> settings.quickMessages.any { it.id == qid } },
        ),
        ExtensionTabSpec(
            label = stringResource(R.string.assistant_extensions_page_tab_prompt_injections),
            activeCount = assistant.modeInjectionIds.count { mid -> settings.promptInjections.any { it.id == mid } },
        ),
        ExtensionTabSpec(
            label = stringResource(R.string.assistant_extensions_page_tab_lorebooks),
            activeCount = assistant.lorebookIds.count { lid -> settings.lorebooks.any { it.id == lid } },
        ),
        ExtensionTabSpec(
            label = stringResource(R.string.assistant_extensions_page_tab_skills),
            activeCount = assistant.enabledSkills.count { name -> skills.any { it.name == name } },
        ),
        ExtensionTabSpec(
            label = stringResource(R.string.tavern_ext_tab_regex),
            activeCount = enabledRegexCount,
        ),
        ExtensionTabSpec(
            label = stringResource(R.string.tavern_ext_tab_presets),
            activeCount = enabledPresetCount,
        ),
        ExtensionTabSpec(
            label = stringResource(R.string.tavern_ext_tab_scripts),
            activeCount = enabledScriptCount,
        ),
        ExtensionTabSpec(
            label = stringResource(R.string.tavern_ext_tab_third_party),
            activeCount = enabledThirdPartyCount,
        ),
    )

    // 翻页时自动把当前选中的胶囊滚入舒适可视区域
    LaunchedEffect(pagerState.currentPage) {
        chipListState.animateScrollToItem(
            index = pagerState.currentPage,
            scrollOffset = -64,
        )
    }

    PageScaffold(
        title = stringResource(R.string.assistant_extensions_page_title),
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            LazyRow(
                state = chipListState,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(tabs) { index, tab ->
                    val selected = pagerState.currentPage == index
                    val containerColor by animateColorAsState(
                        targetValue = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        label = "extTabBg",
                    )
                    val contentColor by animateColorAsState(
                        targetValue = if (selected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        label = "extTabFg",
                    )
                    Surface(
                        onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                        shape = CircleShape,
                        color = containerColor,
                        contentColor = contentColor,
                        modifier = Modifier.heightIn(min = 42.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = tab.label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                            )
                            if (tab.activeCount > 0) {
                                Spacer(Modifier.width(6.dp))
                                Surface(
                                    shape = CircleShape,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.2f)
                                    } else {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    },
                                ) {
                                    Text(
                                        text = tab.activeCount.toString(),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { page ->
                when (page) {
                    0 -> {
                        if (settings.quickMessages.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_quick_messages),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_extensions),
                                onAction = { navController.navigate(Screen.QuickMessages) },
                            )
                        } else {
                            Column {
                                QuickMessagesContent(
                                    modifier = Modifier.weight(1f),
                                    quickMessages = settings.quickMessages,
                                    selectedIds = assistant.quickMessageIds,
                                    onToggle = { quickMessageId, checked ->
                                        val newIds = if (checked) assistant.quickMessageIds + quickMessageId
                                        else assistant.quickMessageIds - quickMessageId
                                        vm.update(assistant.copy(quickMessageIds = newIds))
                                    },
                                )
                                TextButton(
                                    onClick = { navController.navigate(Screen.QuickMessages) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.assistant_extensions_page_goto_extensions))
                                }
                            }
                        }
                    }

                    1 -> {
                        if (settings.promptInjections.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_mode_injections),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_prompts),
                                onAction = { navController.navigate(Screen.Prompts) },
                            )
                        } else {
                            Column {
                                ModeInjectionsContent(
                                    modifier = Modifier.weight(1f),
                                    modeInjections = settings.promptInjections,
                                    selectedIds = assistant.modeInjectionIds,
                                    onToggle = { injId, checked ->
                                        val newIds = if (checked) assistant.modeInjectionIds + injId
                                        else assistant.modeInjectionIds - injId
                                        vm.update(assistant.copy(modeInjectionIds = newIds))
                                    },
                                )
                                TextButton(
                                    onClick = { navController.navigate(Screen.Prompts) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.assistant_extensions_page_goto_prompts))
                                }
                            }
                        }
                    }

                    2 -> {
                        if (settings.lorebooks.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_lorebooks),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_prompts),
                                onAction = { navController.navigate(Screen.Prompts) },
                            )
                        } else {
                            Column {
                                LorebooksContent(
                                    modifier = Modifier.weight(1f),
                                    lorebooks = settings.lorebooks,
                                    selectedIds = assistant.lorebookIds,
                                    onToggle = { injId, checked ->
                                        val newIds = if (checked) assistant.lorebookIds + injId
                                        else assistant.lorebookIds - injId
                                        vm.update(assistant.copy(lorebookIds = newIds))
                                    },
                                )
                                TextButton(
                                    onClick = { navController.navigate(Screen.Prompts) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.assistant_extensions_page_goto_prompts))
                                }
                            }
                        }
                    }

                    3 -> {
                        if (skills.isEmpty()) {
                            ExtensionEmptyState(
                                message = stringResource(R.string.assistant_extensions_page_empty_skills),
                                buttonText = stringResource(R.string.assistant_extensions_page_goto_extensions),
                                onAction = { navController.navigate(Screen.Skills) },
                            )
                        } else {
                            Column {
                                SkillsContent(
                                    modifier = Modifier.weight(1f),
                                    skills = skills,
                                    enabledSkills = assistant.enabledSkills,
                                    onToggle = { name, checked ->
                                        val newSkills = if (checked) assistant.enabledSkills + name
                                        else assistant.enabledSkills - name
                                        vm.update(assistant.copy(enabledSkills = newSkills))
                                    },
                                )
                                TextButton(
                                    onClick = { navController.navigate(Screen.Skills) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.assistant_extensions_page_goto_extensions))
                                }
                            }
                        }
                    }

                    4 -> {
                        EmbeddedRegexSection(
                            assistant = assistant,
                            onUpdateAssistant = { vm.update(it) },
                            onNavigateToRegexScripts = { navController.navigate(Screen.RegexScripts) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    5 -> {
                        PresetManagementSection(
                            modeInjections = settings.modeInjections,
                            entryChecked = { it.enabled && assistant.modeInjectionIds.contains(it.id) },
                            onToggleEntry = { entry, checked ->
                                vm.patchSettings { current ->
                                    togglePresetEntryForAssistant(current, assistant.id, entry.id, checked)
                                }
                            },
                            onToggleGroup = { entries, checked ->
                                val groupName = entries.firstOrNull()?.presetGroup.orEmpty()
                                if (groupName.isNotEmpty()) {
                                    vm.patchSettings { current ->
                                        togglePresetGroupForAssistant(current, assistant.id, groupName, checked)
                                    }
                                } else {
                                    val ids = entries.map { it.id }.toSet()
                                    vm.patchSettings { current ->
                                        current.copy(
                                            assistants = current.assistants.map { a ->
                                                if (a.id == assistant.id) {
                                                    val newIds = if (checked) a.modeInjectionIds + ids else a.modeInjectionIds - ids
                                                    a.copy(modeInjectionIds = newIds)
                                                } else {
                                                    a
                                                }
                                            },
                                        )
                                    }
                                }
                            },
                            onUpdateEntries = { newList ->
                                vm.patchSettings { current ->
                                    val patched = me.rerere.rikkahub.data.st.runtime.applyModeInjectionEnabledDiffToPresets(
                                        tavernPresetsJson = current.tavernPresets,
                                        previous = current.modeInjections,
                                        next = newList,
                                    )
                                    current.copy(
                                        modeInjections = newList,
                                        tavernPresets = patched ?: current.tavernPresets,
                                    )
                                }
                            },
                            onNavigateToPrompts = { navController.navigate(Screen.Prompts) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    6 -> {
                        TavernScriptsSection(
                            assistant = assistant,
                            settings = settings,
                            onUpdateAssistant = { vm.update(it) },
                            onUpdateSettings = { vm.updateSettings(it) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    7 -> {
                        ThirdPartyExtensionsSection(
                            settings = settings,
                            onUpdateSettings = { vm.updateSettings(it) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

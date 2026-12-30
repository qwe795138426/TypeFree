package com.typefree.ime.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.core.ime.profile.SchemaProfile
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.InputScheme
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.engine.PresetSchemaCatalog
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ui.components.ContinuousRoundedCornerShape
import com.typefree.ime.ui.components.MochiGroupedCard
import com.typefree.ime.ui.components.SmoothDisclosure
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.search.LocalSettingsSearchController
import com.typefree.ime.ui.search.SettingAnchorId
import com.typefree.ime.ui.search.SettingsExpandSectionIds
import com.typefree.ime.ui.search.settingSearchAnchor
import com.typefree.ime.ui.theme.TypeFreeEmerald
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalizedCodetableAdvancedManagementCard(
    repository: AppRepository,
    activeProfile: SchemaProfile,
    rimeDeployState: RimeDeploymentState,
    defaultExpanded: Boolean = false,
    onGoToQuickSymbols: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appLang = LocalAppLanguage.current
    val rimeDataManager = remember { TypeFreeApp.instance.rimeDataManager }
    val metadataVersion by rimeDataManager.metadataVersion.collectAsState()
    val schemaId = activeProfile.schemaId.ifBlank { "flypy" }
    val isDeploying = rimeDeployState is RimeDeploymentState.Deploying

    val searchController = LocalSettingsSearchController.current
    var cardExpanded by rememberSaveable(defaultExpanded) { mutableStateOf(defaultExpanded) }
    var feedbackMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    var presetsExpanded by rememberSaveable { mutableStateOf(false) }
    var phrasesExpanded by rememberSaveable { mutableStateOf(false) }
    var subDictsExpanded by rememberSaveable { mutableStateOf(false) }
    var shadowExpanded by rememberSaveable { mutableStateOf(false) }
    var contextTriggersExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(searchController?.expandRequestToken) {
        when {
            searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_CODETABLE_PRESETS) == true -> {
                cardExpanded = true
                presetsExpanded = true
            }
            searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_CODETABLE_USER_PHRASES) == true -> {
                cardExpanded = true
                phrasesExpanded = true
            }
            searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_CODETABLE_SUBDICTS) == true -> {
                cardExpanded = true
                subDictsExpanded = true
            }
            searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_CODETABLE_SHADOW) == true -> {
                cardExpanded = true
                shadowExpanded = true
            }
            searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_CODETABLE_CONTEXT_TRIGGERS) == true -> {
                cardExpanded = true
                contextTriggersExpanded = true
            }
        }
    }

    val profileLabel = formatCustomSchemaChipLabel(
        schemaId = schemaId,
        rawDisplayName = activeProfile.displayName,
        lang = appLang
    )

    MochiGroupedCard(
        modifier = modifier
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ContinuousRoundedCornerShape(10.dp))
                    .clickable { cardExpanded = !cardExpanded }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = TypeFreeIcons.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = tr("高阶词库与规则", "Codetable & Rules", "高階詞庫與規則"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            LocalizedCodetableBadgePill(
                                text = profileLabel,
                                highlight = true
                            )
                        }
                        Text(
                            text = tr(
                                "开源方案、自造词、分库、置顶/屏蔽词、暗词库与快符表",
                                "Preset schemas, user phrases, sub-dicts, pin/block, triggers & quick symbols",
                                "開源方案、自造詞、分庫、置頂/封鎖詞、暗詞庫與快符表"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Icon(
                    imageVector = if (cardExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = tr("展开或收起", "Toggle", "展開或收起"),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            feedbackMessage?.let { (isSuccess, text) ->
                Box(modifier = Modifier.padding(top = 12.dp)) {
                    LocalizedFeedbackBanner(
                        isSuccess = isSuccess,
                        text = text,
                        onDismiss = { feedbackMessage = null }
                    )
                }
            }

            SmoothDisclosure(expanded = cardExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                    LocalizedExpandableSubsection(
                        title = tr("内置开源码表方案一键安装", "Built-in Open Schemas", "內建開源碼表方案一鍵安裝"),
                        badge = tr(
                            "${PresetSchemaCatalog.BUILT_IN_PRESETS.size} 套",
                            "${PresetSchemaCatalog.BUILT_IN_PRESETS.size} packs",
                            "${PresetSchemaCatalog.BUILT_IN_PRESETS.size} 套"
                        ),
                        expanded = presetsExpanded,
                        onToggle = { presetsExpanded = !presetsExpanded },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_PRESET_SCHEMAS, cornerRadius = 14.dp)
                    ) {
                        LocalizedPresetSchemaInstallSection(
                            context = context,
                            rimeDataManager = rimeDataManager,
                            repository = repository,
                            isBusy = isDeploying,
                            onFeedback = { ok, msg -> feedbackMessage = ok to msg }
                        )
                    }

                    LocalizedExpandableSubsection(
                        title = tr("自造词与置顶词管理 (_top / _user)", "Pinned & User Phrases (_top / _user)", "自造詞與置頂詞管理 (_top / _user)"),
                        badge = schemaId,
                        expanded = phrasesExpanded,
                        onToggle = { phrasesExpanded = !phrasesExpanded },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_USER_PHRASES, cornerRadius = 14.dp)
                    ) {
                        LocalizedUserPhraseEditorSection(
                            context = context,
                            rimeDataManager = rimeDataManager,
                            schemaId = schemaId,
                            deployState = rimeDeployState,
                            metadataVersion = metadataVersion,
                            isBusy = isDeploying,
                            onFeedback = { ok, msg -> feedbackMessage = ok to msg }
                        )
                    }

                    LocalizedExpandableSubsection(
                        title = tr("分类子词库与扩展词库 (ext/)", "Sub-Dictionaries & Extensions (ext/)", "分類子詞庫與擴充詞庫 (ext/)"),
                        badge = "Layer +1",
                        expanded = subDictsExpanded,
                        onToggle = { subDictsExpanded = !subDictsExpanded },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_SUBDICTS, cornerRadius = 14.dp)
                    ) {
                        LocalizedSubDictManagerSection(
                            context = context,
                            rimeDataManager = rimeDataManager,
                            schemaId = schemaId,
                            deployState = rimeDeployState,
                            metadataVersion = metadataVersion,
                            isBusy = isDeploying,
                            onFeedback = { ok, msg -> feedbackMessage = ok to msg }
                        )
                    }

                    LocalizedExpandableSubsection(
                        title = tr("固定排第一的词 / 屏蔽词", "Pinned First & Blocked Words", "固定排第一的詞 / 封鎖詞"),
                        badge = tr("固定/屏蔽", "Pin/Block", "固定/封鎖"),
                        expanded = shadowExpanded,
                        onToggle = { shadowExpanded = !shadowExpanded },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_PIN_BLOCK, cornerRadius = 14.dp)
                    ) {
                        LocalizedShadowRulesSection(
                            context = context,
                            rimeDataManager = rimeDataManager,
                            schemaId = schemaId,
                            deployState = rimeDeployState,
                            metadataVersion = metadataVersion,
                            onFeedback = { ok, msg -> feedbackMessage = ok to msg }
                        )
                    }

                    LocalizedExpandableSubsection(
                        title = tr("暗词库与双检规则 (兼容小胖语法)", "Context Triggers & Dual-Lookup (PangIME)", "暗詞庫與雙檢規則 (相容小胖語法)"),
                        badge = tr("双检/ocul", "Dual-Lookup", "雙檢/ocul"),
                        expanded = contextTriggersExpanded,
                        onToggle = { contextTriggersExpanded = !contextTriggersExpanded },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_CONTEXT_TRIGGERS, cornerRadius = 14.dp)
                    ) {
                        ContextTriggerRulesSection(
                            context = context,
                            rimeDataManager = rimeDataManager,
                            schemaId = schemaId,
                            deployState = rimeDeployState,
                            metadataVersion = metadataVersion,
                            isBusy = isDeploying,
                            onFeedback = { ok, msg -> feedbackMessage = ok to msg }
                        )
                    }

                    val quickSymbolCount = remember(schemaId, rimeDeployState, metadataVersion) {
                        rimeDataManager.activeSymbolTrie.size
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(onClick = onGoToQuickSymbols)
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = tr(
                                    "分号快符表 · $quickSymbolCount 项",
                                    "; Quick Symbols · $quickSymbolCount items",
                                    "分號快符表 · $quickSymbolCount 項"
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .padding(end = 8.dp)
                            )
                            Text(
                                text = tr(
                                    "前往「按键」可视化编辑 ›",
                                    "Edit in Keys ›",
                                    "前往「按鍵」視覺化編輯 ›"
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = TypeFreeEmerald,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LocalizedBuiltInPresetSchemasCard(
    repository: AppRepository,
    rimeDeployState: RimeDeploymentState,
    defaultExpanded: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val rimeDataManager = remember { TypeFreeApp.instance.rimeDataManager }
    val isDeploying = rimeDeployState is RimeDeploymentState.Deploying

    val searchController = LocalSettingsSearchController.current
    var cardExpanded by rememberSaveable(defaultExpanded) { mutableStateOf(defaultExpanded) }
    LaunchedEffect(searchController?.expandRequestToken) {
        if (searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_CODETABLE_PRESETS) == true) {
            cardExpanded = true
        }
    }
    var feedbackMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    MochiGroupedCard(
        modifier = modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_PRESET_SCHEMAS, cornerRadius = 20.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ContinuousRoundedCornerShape(10.dp))
                    .clickable { cardExpanded = !cardExpanded }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = TypeFreeIcons.KeyboardGrid,
                        contentDescription = null,
                        tint = TypeFreeEmerald,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = tr("内置开源码表方案一键安装", "Built-in Open Codetables", "內建開源碼表方案一鍵安裝"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            LocalizedCodetableBadgePill(
                                text = tr(
                                    "${PresetSchemaCatalog.BUILT_IN_PRESETS.size} 套",
                                    "${PresetSchemaCatalog.BUILT_IN_PRESETS.size} packs",
                                    "${PresetSchemaCatalog.BUILT_IN_PRESETS.size} 套"
                                ),
                                highlight = true
                            )
                        }
                        Text(
                            text = tr(
                                "五笔 86 / 虎码 / 键道 6 / 仓颉 / 朙月等一键安装",
                                "One-tap install for Wubi 86, Tiger, XKJD 6, Cangjie & more",
                                "五筆 86 / 虎碼 / 鍵道 6 / 倉頡 / 朙月等一鍵安裝"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Icon(
                    imageVector = if (cardExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = tr("展开或收起", "Toggle", "展開或收起"),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            feedbackMessage?.let { (isSuccess, text) ->
                Box(modifier = Modifier.padding(top = 12.dp)) {
                    LocalizedFeedbackBanner(
                        isSuccess = isSuccess,
                        text = text,
                        onDismiss = { feedbackMessage = null }
                    )
                }
            }

            SmoothDisclosure(expanded = cardExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    LocalizedPresetSchemaInstallSection(
                        context = context,
                        rimeDataManager = rimeDataManager,
                        repository = repository,
                        isBusy = isDeploying,
                        onFeedback = { ok, msg -> feedbackMessage = ok to msg }
                    )
                }
            }
        }
    }
}

@Composable
private fun LocalizedFeedbackBanner(
    isSuccess: Boolean,
    text: String,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = if (isSuccess) {
            TypeFreeEmerald.copy(alpha = 0.12f)
        } else {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
        },
        border = BorderStroke(
            0.8.dp,
            if (isSuccess) TypeFreeEmerald.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = if (isSuccess) TypeFreeEmerald else MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(22.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = tr("关闭提示", "Dismiss", "關閉提示"),
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

@Composable
private fun LocalizedExpandableSubsection(
    title: String,
    badge: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onToggle)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    LocalizedCodetableBadgePill(text = badge, highlight = false)
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = tr("展开或收起", "Toggle", "展開或收起"),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SmoothDisclosure(expanded = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    content()
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalizedPresetSchemaInstallSection(
    context: Context,
    rimeDataManager: RimeDataManager,
    repository: AppRepository,
    isBusy: Boolean,
    onFeedback: (Boolean, String) -> Unit
) {
    val appLang = LocalAppLanguage.current
    val scope = rememberCoroutineScope()
    val metadataVersion by rimeDataManager.metadataVersion.collectAsState()
    val installedIds = remember(metadataVersion) {
        rimeDataManager.listInstalledCustomSchemas().map { it.schemaId }.toSet()
    }
    var installingId by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PresetSchemaCatalog.BUILT_IN_PRESETS.forEach { preset ->
            val isInstallingThis = installingId == preset.id
            val isInstalled = preset.id in installedIds
            val (localizedTitle, localizedArchetype, localizedDesc) = localizedPresetInfo(preset, appLang)
            val localizedLicense = if (preset.license.contains("官方码表")) {
                AppStrings.pick(appLang, preset.license, "Official Table (2026.08)", "官方碼表 (2026.08.15)")
            } else {
                preset.license
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = localizedTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                if (isInstalled) {
                                    LocalizedCodetableBadgePill(
                                        text = tr("已安装", "Installed", "已安裝"),
                                        highlight = true
                                    )
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                LocalizedCodetableBadgePill(text = localizedLicense, highlight = false)
                                LocalizedCodetableBadgePill(text = localizedArchetype, highlight = true)
                            }
                        }

                        FilledTonalButton(
                            onClick = {
                                installingId = preset.id
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            rimeDataManager.installPresetSchema(context, preset.assetPath)
                                        }
                                        TypeFreeApp.instance.rimeInputEngine.setInputScheme(InputScheme.RIME_CUSTOM)
                                        repository.updateSettings {
                                            it.copy(
                                                inputScheme = InputScheme.RIME_CUSTOM,
                                                lastQwertyIsChinese = true
                                            )
                                        }
                                        val okMsg = AppStrings.pick(
                                            appLang,
                                            "✓ 已安装并切换至「$localizedTitle」",
                                            "✓ Installed & activated \"$localizedTitle\"",
                                            "✓ 已安裝並切換至「$localizedTitle」"
                                        )
                                        onFeedback(true, okMsg)
                                        Toast.makeText(context, okMsg, Toast.LENGTH_LONG).show()
                                    } catch (e: Exception) {
                                        val errMsg = AppStrings.pick(
                                            appLang,
                                            "安装「$localizedTitle」失败: ${e.message ?: "未知错误"}",
                                            "Failed to install \"$localizedTitle\": ${e.message ?: "Unknown error"}",
                                            "安裝「$localizedTitle」失敗: ${e.message ?: "未知錯誤"}"
                                        )
                                        onFeedback(false, errMsg)
                                        Toast.makeText(context, errMsg, Toast.LENGTH_LONG).show()
                                    } finally {
                                        installingId = null
                                    }
                                }
                            },
                            enabled = !isBusy && installingId == null,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            if (isInstallingThis) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(tr("安装中", "Installing", "安裝中"), style = MaterialTheme.typography.labelMedium)
                            } else {
                                Text(
                                    text = if (isInstalled) {
                                        tr("重新安装", "Reinstall", "重新安裝")
                                    } else {
                                        tr("一键安装", "Install", "一鍵安裝")
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    Text(
                        text = localizedDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 17.sp
                    )
                }
            }
        }
    }
}

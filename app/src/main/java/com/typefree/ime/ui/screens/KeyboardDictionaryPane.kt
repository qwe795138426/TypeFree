package com.typefree.ime.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.core.ime.enhancer.UserDbPrunePreview
import com.typefree.core.ime.profile.SchemaProfile
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.stats.StatsTimeRange
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.engine.GrammarModelPreset
import com.typefree.ime.ime.engine.PresetSchemaCatalog
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ime.engine.SogouPack
import com.typefree.core.offline.OfflineMode
import com.typefree.ime.ime.flypy.FlypyDictionary
import com.typefree.ime.ui.components.ContinuousRoundedCornerShape
import com.typefree.ime.ui.components.MochiGroupedCard
import com.typefree.ime.ui.components.TypeFreeIcons
import com.typefree.ime.ui.search.SettingAnchorId
import com.typefree.ime.ui.search.settingSearchAnchor
import com.typefree.ime.ui.theme.TypeFreeAmber
import com.typefree.ime.ui.theme.TypeFreeEmerald
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun KeyboardDictionaryPane(
    repository: AppRepository,
    settings: AppSettings,
    isolationKind: SchemeIsolationKind,
    activeProfile: SchemaProfile,
    rimeDeployState: RimeDeploymentState,
    onGoToQuickSymbols: () -> Unit = {}
) {
    val context = LocalContext.current
    val appLang = LocalAppLanguage.current
    val scope = rememberCoroutineScope()
    val rimeDataManager = remember { TypeFreeApp.instance.rimeDataManager }
    val metadataVersion by rimeDataManager.metadataVersion.collectAsState()
    val flypyDict by TypeFreeApp.instance.flypyDictionary.collectAsState()
    val statsRev by repository.dailyStatsRevision.collectAsState()
    val allSnapshot = remember(settings, statsRev) {
        repository.computeInsightsSnapshot(StatsTimeRange.ALL)
    }

    val schemaIdForCount = activeProfile.schemaId.ifBlank { "flypy" }
    var customUserPhraseCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(isolationKind, schemaIdForCount, rimeDeployState, metadataVersion) {
        customUserPhraseCount = if (isolationKind == SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN) {
            0
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val editor = rimeDataManager.getUserPhraseEditor(schemaIdForCount)
                    editor.listPhrases(isTopPinned = true).size + editor.listPhrases(isTopPinned = false).size
                }.getOrDefault(0)
            }
        }
    }

    val personalPredictionCount = allSnapshot.personalBigramCount + allSnapshot.personalTrigramCount
    val isCustomActive = remember(flypyDict) { FlypyDictionary.isCustomDictionaryActive(context) }
    val xiaoheSchemaInstalled = remember(rimeDeployState, metadataVersion) {
        rimeDataManager.hasXiaoheSchemaInstalled()
    }
    val isDeployingRime = rimeDeployState is RimeDeploymentState.Deploying
    val readyRimeState = rimeDeployState as? RimeDeploymentState.Ready
    val deployTaskId = (rimeDeployState as? RimeDeploymentState.Deploying)?.taskId
        ?: (rimeDeployState as? RimeDeploymentState.Error)?.taskId
    val isGrammarTask = deployTaskId?.startsWith("gram:") == true
    val isSchemaTask = deployTaskId?.startsWith("schema:") == true

    var lastReadyState by remember {
        mutableStateOf(rimeDeployState as? RimeDeploymentState.Ready)
    }
    LaunchedEffect(rimeDeployState) {
        if (rimeDeployState is RimeDeploymentState.Ready) {
            lastReadyState = rimeDeployState
        }
    }

    val hasFullIce = readyRimeState?.hasFullRimeIce ?: lastReadyState?.hasFullRimeIce ?: rimeDataManager.hasFullRimeIceDictionary()
    val hasExtIce = readyRimeState?.hasExtRimeIce ?: lastReadyState?.hasExtRimeIce ?: rimeDataManager.hasExtRimeIceDictionary()
    val hasTencentIce = readyRimeState?.hasTencentRimeIce ?: lastReadyState?.hasTencentRimeIce ?: rimeDataManager.hasTencentRimeIceDictionary()
    val hasBigCharset41448 = readyRimeState?.hasBigCharset41448 ?: lastReadyState?.hasBigCharset41448 ?: rimeDataManager.hasBigCharset41448Dictionary()
    val activeGrammarId = readyRimeState?.activeGrammarModelId ?: if (deployTaskId == "gram:remove") {
        lastReadyState?.activeGrammarModelId ?: rimeDataManager.installedGrammarModelId()
    } else {
        rimeDataManager.installedGrammarModelId()
    }

    val effectiveLexiconState: RimeDeploymentState = when {
        (rimeDeployState is RimeDeploymentState.Deploying || rimeDeployState is RimeDeploymentState.Error) &&
            (isGrammarTask || isSchemaTask) -> {
            lastReadyState ?: if (rimeDataManager.isReady) {
                RimeDeploymentState.Ready(
                    wordCount = rimeDataManager.rimeBridge.wordCount,
                    hasFullRimeIce = hasFullIce,
                    activeSchemaId = rimeDataManager.rimeBridge.activeSchemaId,
                    hasExtRimeIce = hasExtIce,
                    hasTencentRimeIce = hasTencentIce,
                    activeGrammarModelId = activeGrammarId,
                    hasBigCharset41448 = hasBigCharset41448
                )
            } else {
                RimeDeploymentState.Idle
            }
        }
        else -> rimeDeployState
    }
    val isLexiconCardDeploying = effectiveLexiconState is RimeDeploymentState.Deploying
    val isLexiconCardError = effectiveLexiconState is RimeDeploymentState.Error

    var showRimeImportDialog by remember { mutableStateOf(false) }
    var showRestoreConfirmDialog by remember { mutableStateOf(false) }
    var mountedPinyinDicts by remember { mutableStateOf<List<RimeDataManager.PinyinUserDictDescriptor>>(emptyList()) }
    var pinyinDictPreviewSpec by remember { mutableStateOf<CustomDictPreviewSpec?>(null) }

    val mountedPinyinEntryCount = remember(mountedPinyinDicts) {
        mountedPinyinDicts.sumOf { it.entryCount }
    }
    val customDictCount = allSnapshot.totalDictCount + if (isolationKind == SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN) {
        mountedPinyinEntryCount
    } else {
        customUserPhraseCount
    }

    fun refreshMountedPinyinDicts() {
        scope.launch {
            mountedPinyinDicts = withContext(Dispatchers.IO) {
                runCatching { rimeDataManager.listPinyinUserDictDescriptors() }.getOrDefault(emptyList())
            }
        }
    }

    LaunchedEffect(rimeDeployState, metadataVersion) {
        refreshMountedPinyinDicts()
    }

    val pinyinUserDictPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                try {
                    val fileName = runCatching {
                        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                        }
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "custom_pinyin.dict.yaml"

                    val (stem, deployed) = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            rimeDataManager.importPinyinUserDict(
                                fileName,
                                stream,
                                settings.inputScheme,
                                settings.doublePinyinLayout
                            )
                        } ?: throw IllegalArgumentException(
                            AppStrings.pick(appLang, "无法读取所选词库文件", "Cannot read selected file", "無法讀取所選詞庫檔案")
                        )
                    }
                    refreshMountedPinyinDicts()
                    check(deployed is RimeDeploymentState.Ready) { (deployed as? RimeDeploymentState.Error)?.message ?: "词库部署未完成" }
                    val count = deployed.wordCount
                    Toast.makeText(
                        context,
                        AppStrings.pick(
                            appLang,
                            "✓ 已挂载自定义拼音词库「$stem」（全拼/双拼/九键通用，共 $count 词条）",
                            "✓ Mounted custom Pinyin dict \"$stem\" ($count total entries)",
                            "✓ 已掛載自訂拼音詞庫「$stem」（全拼/雙拼/九鍵通用，共 $count 詞條）"
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        context,
                        AppStrings.pick(
                            appLang,
                            "导入拼音词库失败: ${e.message ?: "格式错误"}",
                            "Failed to import Pinyin dict: ${e.message ?: "Invalid format"}",
                            "匯入拼音詞庫失敗: ${e.message ?: "格式錯誤"}"
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    val rimeZipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                try {
                    val importResult = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            rimeDataManager.importEnhancedSchemaPackage(stream)
                        } ?: throw IllegalArgumentException(
                            AppStrings.pick(appLang, "无法读取所选 ZIP 文件", "Cannot read selected ZIP file", "無法讀取所選 ZIP 檔案")
                        )
                    }
                    TypeFreeApp.instance.rimeInputEngine.setInputScheme(InputScheme.RIME_CUSTOM)
                    repository.updateSettings {
                        it.copy(
                            inputScheme = InputScheme.RIME_CUSTOM,
                            lastQwertyIsChinese = true
                        )
                    }
                    val label = importResult.displayName.ifBlank {
                        AppStrings.pick(appLang, "自定义 Rime 方案", "Custom Rime Schema", "自訂 Rime 方案")
                    }
                    Toast.makeText(
                        context,
                        AppStrings.pick(appLang, "✓ 已导入并部署「$label」", "✓ Imported & deployed \"$label\"", "✓ 已匯入並部署「$label」"),
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        context,
                        AppStrings.pick(
                            appLang,
                            "导入 Rime 方案包失败: ${e.message ?: "格式错误"}",
                            "Failed to import Rime package: ${e.message ?: "Invalid format"}",
                            "匯入 Rime 方案包失敗: ${e.message ?: "格式錯誤"}"
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 卡片 1：紧凑合并卡（Rime 引擎就绪态 + 端侧输入资产三栏）
        MochiGroupedCard {
            val statusText = when (val st = effectiveLexiconState) {
                is RimeDeploymentState.Idle -> tr("Rime 引擎待部署", "Rime Engine: Idle", "Rime 引擎待部署")
                is RimeDeploymentState.Deploying -> if (appLang == AppLang.EN) "Deploying Rime lexicon…" else st.message
                is RimeDeploymentState.Ready -> {
                    val parts = buildList {
                        if (isolationKind == SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN) {
                            add(
                                when {
                                    st.hasFullRimeIce && st.hasExtRimeIce ->
                                        tr("完整雾凇", "Full Rime-Ice", "完整霧凇")
                                    st.hasFullRimeIce ->
                                        tr("雾凇基础", "Rime-Ice Base", "霧凇基礎")
                                    else ->
                                        tr("内置精简", "Built-in Compact", "內建精簡")
                                }
                            )
                            if (st.hasTencentRimeIce) add(tr("腾讯", "Tencent", "騰訊"))
                            if (st.hasBigCharset41448) add("41448")
                            if (!st.activeGrammarModelId.isNullOrBlank()) {
                                val gPreset = RimeDataManager.GRAMMAR_MODEL_PRESETS
                                    .firstOrNull { it.id == st.activeGrammarModelId }
                                val gName = if (gPreset != null) {
                                    localizedGrammarPresetName(gPreset, appLang)
                                } else {
                                    st.activeGrammarModelId
                                }
                                add("${tr("语法", "Grammar", "語法")}:$gName")
                            }
                        } else if (isolationKind == SchemeIsolationKind.XIAOHE_YINXING) {
                            add(tr("小鹤音形", "Flypy", "小鶴音形"))
                        } else {
                            add(
                                formatCustomSchemaChipLabel(
                                    schemaId = activeProfile.schemaId,
                                    rawDisplayName = activeProfile.displayName,
                                    lang = appLang
                                )
                            )
                        }
                    }
                    tr(
                        "Rime 就绪 · ${parts.joinToString(" · ")}",
                        "Rime Ready · ${parts.joinToString(" · ")}",
                        "Rime 就緒 · ${parts.joinToString(" · ")}"
                    )
                }
                is RimeDeploymentState.Error -> tr("Rime 异常：${st.message}", "Rime Error: ${st.message}", "Rime 異常：${st.message}")
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isLexiconCardDeploying) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.8.dp)
                    } else {
                        val dotColor = when {
                            isLexiconCardError -> MaterialTheme.colorScheme.error
                            effectiveLexiconState is RimeDeploymentState.Ready -> TypeFreeEmerald
                            else -> TypeFreeAmber
                        }
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isLexiconCardError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (effectiveLexiconState is RimeDeploymentState.Deploying) {
                    LinearProgressIndicator(
                        progress = { effectiveLexiconState.progress.coerceIn(0.02f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                KeyboardAssetMetricTile(
                    label = tr("自定词条", "Custom Dict", "自訂詞條"),
                    value = SetupStatsHelper.formatCharCount(customDictCount, appLang),
                    unit = tr("条", "items", "條"),
                    modifier = Modifier.weight(1f)
                )
                KeyboardAssetMetricTile(
                    label = tr("私人联想", "L2 Phrases", "私人聯想"),
                    value = SetupStatsHelper.formatCharCount(personalPredictionCount, appLang),
                    unit = tr("条", "items", "條"),
                    modifier = Modifier.weight(1f)
                )
                KeyboardAssetMetricTile(
                    label = tr("短语省字", "Saved Chars", "短語省字"),
                    value = SetupStatsHelper.formatCharCount(allSnapshot.snippetSavedChars, appLang),
                    unit = tr("字", "chars", "字"),
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (isolationKind != SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN) {
            MochiGroupedCard(
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_CODETABLE_IMPORT, cornerRadius = 20.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = TypeFreeIcons.KeyboardGrid,
                            contentDescription = null,
                            tint = TypeFreeEmerald,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = tr("码表词库与方案包", "Codetable & Schema Pack", "碼表詞庫與方案包"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = TypeFreeEmerald.copy(alpha = 0.14f)
                    ) {
                        val badgeLabel = if (isolationKind == SchemeIsolationKind.XIAOHE_YINXING) {
                            if (xiaoheSchemaInstalled) {
                                tr(
                                    "小鹤音形 (Rime 方案)",
                                    "Flypy (Rime Schema)",
                                    "小鶴音形 (Rime 方案)"
                                )
                            } else {
                                tr(
                                    "小鹤音形 (${flypyDict.codeCount} 编码)",
                                    "Flypy (${flypyDict.codeCount} codes)",
                                    "小鶴音形 (${flypyDict.codeCount} 編碼)"
                                )
                            }
                        } else {
                            val localizedName = formatCustomSchemaChipLabel(
                                schemaId = activeProfile.schemaId,
                                rawDisplayName = activeProfile.displayName,
                                lang = appLang
                            )
                            "$localizedName (${activeProfile.schemaId})"
                        }
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = TypeFreeEmerald,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            rimeZipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                        },
                        enabled = !isDeployingRime,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = tr("导入 Rime 方案包 (.zip)", "Import Rime (.zip)", "匯入 Rime 方案包 (.zip)"),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = { showRimeImportDialog = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = tr("导入 TSV 码表", "Import TSV Table", "匯入 TSV 碼表"),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (isCustomActive) {
                    TextButton(
                        onClick = { showRestoreConfirmDialog = true },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = tr("恢复内置默认开源词库", "Restore Built-in Open Dict", "恢復內建預設開源詞庫"),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }

            LocalizedCodetableAdvancedManagementCard(
                repository = repository,
                activeProfile = activeProfile,
                rimeDeployState = rimeDeployState,
                defaultExpanded = false,
                onGoToQuickSymbols = onGoToQuickSymbols
            )
        } else {
            // 卡片 2：雾凇拼音词库（标准分组列表行，消除按钮墙）
            MochiGroupedCard(
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_RIME_ICE, cornerRadius = 20.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = tr("雾凇拼音词库", "Rime-Ice Pinyin Lexicon", "霧凇拼音詞庫"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = tr(
                            "内置 8,200+ 联想与中英混输，按需追加扩展",
                            "Built-in CN/EN & collocations; add packs on demand",
                            "內建 8,200+ 聯想與中英混輸，按需追加擴充"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                // 行 1：完整雾凇扩展词库
                DictionaryPackageRow(
                    title = tr("完整雾凇扩展词库", "Full Rime-Ice Lexicon", "完整霧凇擴充詞庫"),
                    sizeBadge = "~16 MB",
                    installedBadge = if (hasFullIce && hasExtIce) tr("已装", "Installed", "已裝") else null,
                    subtitle = tr("基础、扩充与中英混输常用词", "Base, extended & mixed CN/EN words", "基礎、擴充與中英混輸常用詞"),
                    actionLabel = if (hasFullIce && hasExtIce) tr("更新", "Update", "更新") else tr("下载", "Download", "下載"),
                    isPrimaryAction = !(hasFullIce && hasExtIce),
                    enabled = !isDeployingRime,
                    onClick = {
                        scope.launch {
                            try {
                                val ready = rimeDataManager.downloadFullRimeIceDictionary()
                                val count = (ready as? RimeDeploymentState.Ready)?.wordCount ?: 0
                                Toast.makeText(
                                    context,
                                    AppStrings.pick(
                                        appLang,
                                        "✓ 完整雾凇扩展词库已部署 ($count 词条)",
                                        "✓ Full Rime-Ice lexicon deployed ($count entries)",
                                        "✓ 完整霧凇擴充詞庫已部署 ($count 詞條)"
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            } catch (e: Exception) {
                                Toast.makeText(
                                    context,
                                    AppStrings.pick(
                                        appLang,
                                        "雾凇词库下载失败: ${e.message ?: "请检查网络"}",
                                        "Rime-Ice download failed: ${e.message ?: "Check network"}",
                                        "霧凇詞庫下載失敗: ${e.message ?: "請檢查網路"}"
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                // 行 2：腾讯词向量扩展库
                DictionaryPackageRow(
                    title = tr("腾讯词向量扩展库", "Tencent Colloquial Corpus", "騰訊詞向量擴充庫"),
                    sizeBadge = "~17 MB",
                    installedBadge = if (hasTencentIce) tr("已装", "Installed", "已裝") else null,
                    subtitle = tr("补齐海量口语与流行词汇", "Adds colloquial & trending phrases", "補齊海量口語與流行詞彙"),
                    actionLabel = if (hasTencentIce) tr("卸载", "Remove", "解除安裝") else tr("下载", "Download", "下載"),
                    isPrimaryAction = !hasTencentIce,
                    enabled = !isDeployingRime,
                    onClick = {
                        scope.launch {
                            try {
                                if (hasTencentIce) {
                                    rimeDataManager.removeTencentRimeIceDictionary()
                                    Toast.makeText(
                                        context,
                                        AppStrings.pick(appLang, "已卸载腾讯词向量扩展库", "Removed Tencent corpus extension", "已解除安裝騰訊詞向量擴充庫"),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    val ready = rimeDataManager.downloadTencentRimeIceDictionary()
                                    val count = (ready as? RimeDeploymentState.Ready)?.wordCount ?: 0
                                    Toast.makeText(
                                        context,
                                        AppStrings.pick(appLang, "✓ 腾讯词向量扩展库已部署 ($count 词条)", "✓ Tencent corpus deployed ($count entries)", "✓ 騰訊詞向量擴充庫已部署 ($count 詞條)"),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            } catch (e: Exception) {
                                Toast.makeText(
                                    context,
                                    AppStrings.pick(appLang, "腾讯词库操作失败: ${e.message ?: "请检查网络"}", "Tencent corpus failed: ${e.message ?: "Check network"}", "騰訊詞庫操作失敗: ${e.message ?: "請檢查網路"}"),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                SogouDictionaryRows(repository, settings, rimeDataManager, metadataVersion, isDeployingRime)

                // 行 3：41448 通用大字集
                DictionaryPackageRow(
                    title = tr("41448 通用大字集", "41448 Big Charset", "41448 通用大字集"),
                    sizeBadge = "~0.4 MB",
                    installedBadge = if (hasBigCharset41448) tr("已启用", "Active", "已啟用") else null,
                    subtitle = tr("覆盖 4.6 万生僻姓氏与古籍汉字", "46k rare surnames & archaic CJK chars", "覆蓋 4.6 萬生僻姓氏與古籍漢字"),
                    actionLabel = if (hasBigCharset41448) tr("卸载", "Remove", "解除安裝") else tr("下载", "Download", "下載"),
                    isPrimaryAction = !hasBigCharset41448,
                    enabled = !isDeployingRime,
                    onClick = {
                        scope.launch {
                            try {
                                if (hasBigCharset41448) {
                                    rimeDataManager.removeBigCharset41448Dictionary()
                                    Toast.makeText(
                                        context,
                                        AppStrings.pick(
                                            appLang,
                                            "已卸载 41448 通用大字集，已恢复精简字表",
                                            "Removed 41448 Big Charset; restored compact character table",
                                            "已解除安裝 41448 通用大字集，已恢復精簡字表"
                                        ),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    val ready = rimeDataManager.downloadBigCharset41448Dictionary()
                                    val count = (ready as? RimeDeploymentState.Ready)?.wordCount ?: 0
                                    Toast.makeText(
                                        context,
                                        AppStrings.pick(
                                            appLang,
                                            "✓ 41448 通用大字集已启用 ($count 词条)",
                                            "✓ 41448 Big Charset enabled ($count entries)",
                                            "✓ 41448 通用大字集已啟用 ($count 詞條)"
                                        ),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            } catch (e: Exception) {
                                Toast.makeText(
                                    context,
                                    AppStrings.pick(
                                        appLang,
                                        "41448 大字集操作失败: ${e.message ?: "请检查网络"}",
                                        "41448 Big Charset failed: ${e.message ?: "Check network"}",
                                        "41448 大字集操作失敗: ${e.message ?: "請檢查網路"}"
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                // 行 4：自定义拼音词库（无 emoji + 已挂载芯片 + 样本助手）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .settingSearchAnchor(SettingAnchorId.KB_DICT_CUSTOM_PINYIN, cornerRadius = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DictionaryPackageRow(
                        title = tr("自定义拼音词库", "Custom Pinyin Dicts", "自訂拼音詞庫"),
                        sizeBadge = if (mountedPinyinDicts.isNotEmpty()) {
                            tr("${mountedPinyinDicts.size} 份", "${mountedPinyinDicts.size} files", "${mountedPinyinDicts.size} 份")
                        } else null,
                        installedBadge = null,
                        subtitle = tr("本地导入搜狗 .scel、.dict.yaml、.tsv 或 .txt", "Import .scel, .dict.yaml, .tsv or .txt locally", "本機匯入搜狗 .scel、.dict.yaml、.tsv 或 .txt"),
                        actionLabel = tr("导入", "Import", "匯入"),
                        isPrimaryAction = false,
                        enabled = !isDeployingRime,
                        onClick = { pinyinUserDictPickerLauncher.launch(arrayOf("*/*")) }
                    )

                    if (mountedPinyinDicts.isNotEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            mountedPinyinDicts.forEach { dictDesc ->
                                val openPreview = {
                                    pinyinDictPreviewSpec = CustomDictPreviewSpec(
                                        title = dictDesc.stem,
                                        relativePath = dictDesc.relativePath,
                                        isPinyin = true,
                                        canDelete = true,
                                        loadPage = { query, limit ->
                                            rimeDataManager.previewPinyinUserDict(dictDesc.stem, query, limit)
                                        },
                                        onDelete = {
                                            rimeDataManager.removePinyinUserDict(
                                                dictDesc.stem,
                                                settings.inputScheme,
                                                settings.doublePinyinLayout
                                            )
                                            refreshMountedPinyinDicts()
                                            Toast.makeText(
                                                context,
                                                AppStrings.pick(
                                                    appLang,
                                                    "已移除拼音词库「${dictDesc.stem}」",
                                                    "Removed custom Pinyin dict \"${dictDesc.stem}\"",
                                                    "已移除拼音詞庫「${dictDesc.stem}」"
                                                ),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        },
                                        onUpdateEntry = { entry, newWord, newCode, newWeight ->
                                            val ok = rimeDataManager.updateCustomDictEntrySync(
                                                isPinyin = true,
                                                schemaId = "rime_ice",
                                                dictIdOrStem = dictDesc.stem,
                                                lineIndex = entry.lineIndex,
                                                expectedWord = entry.word,
                                                newWord = newWord,
                                                newCode = newCode,
                                                newWeight = newWeight,
                                                currentScheme = settings.inputScheme,
                                                doublePinyinLayout = settings.doublePinyinLayout
                                            )
                                            if (ok) refreshMountedPinyinDicts()
                                            ok
                                        },
                                        onRemoveEntry = { entry ->
                                            val ok = rimeDataManager.removeCustomDictEntrySync(
                                                isPinyin = true,
                                                schemaId = "rime_ice",
                                                dictIdOrStem = dictDesc.stem,
                                                lineIndex = entry.lineIndex,
                                                expectedWord = entry.word,
                                                currentScheme = settings.inputScheme,
                                                doublePinyinLayout = settings.doublePinyinLayout
                                            )
                                            if (ok) refreshMountedPinyinDicts()
                                            ok
                                        },
                                        onReadSource = {
                                            rimeDataManager.readCustomDictEditableSourceSync(isPinyin = true, dictIdOrStem = dictDesc.stem)
                                        },
                                        onSaveSource = { rawText ->
                                            val res = rimeDataManager.saveCustomDictEditableSourceSync(
                                                isPinyin = true,
                                                schemaId = "rime_ice",
                                                dictIdOrStem = dictDesc.stem,
                                                rawText = rawText,
                                                currentScheme = settings.inputScheme,
                                                doublePinyinLayout = settings.doublePinyinLayout
                                            )
                                            if (res.first) refreshMountedPinyinDicts()
                                            res
                                        }
                                    )
                                }
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(ContinuousRoundedCornerShape(10.dp))
                                        .clickable(enabled = !isDeployingRime) { openPreview() },
                                    shape = ContinuousRoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(end = 6.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(
                                                    text = dictDesc.stem,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Surface(
                                                    shape = RoundedCornerShape(999.dp),
                                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                                                ) {
                                                    Text(
                                                        text = tr(
                                                            "${dictDesc.entryCount} 词",
                                                            "${dictDesc.entryCount} words",
                                                            "${dictDesc.entryCount} 詞"
                                                        ),
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                                    )
                                                }
                                            }
                                            Text(
                                                text = dictDesc.relativePath,
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            TextButton(
                                                onClick = { openPreview() },
                                                enabled = !isDeployingRime,
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                            ) {
                                                Text(tr("查看", "View", "查看"), fontSize = 12.sp)
                                            }
                                            TextButton(
                                                onClick = {
                                                    scope.launch {
                                                        runCatching {
                                                            rimeDataManager.removePinyinUserDict(
                                                                dictDesc.stem,
                                                                settings.inputScheme,
                                                                settings.doublePinyinLayout
                                                            )
                                                        }.onSuccess {
                                                            refreshMountedPinyinDicts()
                                                            Toast.makeText(
                                                                context,
                                                                AppStrings.pick(
                                                                    appLang,
                                                                    "已移除拼音词库「${dictDesc.stem}」",
                                                                    "Removed custom Pinyin dict \"${dictDesc.stem}\"",
                                                                    "已移除拼音詞庫「${dictDesc.stem}」"
                                                                ),
                                                                Toast.LENGTH_SHORT
                                                            ).show()
                                                        }.onFailure {
                                                            Toast.makeText(
                                                                context,
                                                                AppStrings.pick(
                                                                    appLang,
                                                                    "移除失败: ${it.message}",
                                                                    "Remove failed: ${it.message}",
                                                                    "移除失敗: ${it.message}"
                                                                ),
                                                                Toast.LENGTH_SHORT
                                                            ).show()
                                                        }
                                                    }
                                                },
                                                enabled = !isDeployingRime,
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                            ) {
                                                Text(
                                                    text = tr("移除", "Remove", "移除"),
                                                    fontSize = 12.sp,
                                                    color = MaterialTheme.colorScheme.error
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    PinyinCustomDictSampleHelper(context = context)
                }

                pinyinDictPreviewSpec?.let { spec ->
                    CustomDictEntriesPreviewDialog(
                        spec = spec,
                        onDismiss = { pinyinDictPreviewSpec = null }
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                // 行 5：词频库瘦身（纯手动预览式清理，100% 保留自造生词与高频词）
                var showUserDbPruneDialog by remember { mutableStateOf(false) }
                var isScanningUserDbPrune by remember { mutableStateOf(false) }
                var isExecutingUserDbPrune by remember { mutableStateOf(false) }
                var userDbPrunePreview by remember { mutableStateOf<UserDbPrunePreview?>(null) }
                var userDbPruneError by remember { mutableStateOf<String?>(null) }


                DictionaryPackageRow(
                    title = tr("词频库瘦身", "Prune Pinyin UserDB", "詞頻庫瘦身"),
                    sizeBadge = null,
                    installedBadge = null,
                    subtitle = tr("清理陈旧单次词频，自造生词全保留", "Clean stale single hits; keeps custom words", "清理陳舊單次詞頻，自造生詞全保留"),
                    actionLabel = tr("扫描预览", "Scan", "掃描預覽"),
                    isPrimaryAction = false,
                    enabled = !isDeployingRime && !isExecutingUserDbPrune,
                    modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_USERDB_PRUNE, cornerRadius = 12.dp),
                    onClick = {
                        showUserDbPruneDialog = true
                        isScanningUserDbPrune = true
                        userDbPrunePreview = null
                        userDbPruneError = null
                        scope.launch {
                            val res = previewLocalUserDbPrune(rimeDataManager)
                            isScanningUserDbPrune = false
                            res.fold(
                                onSuccess = { preview -> userDbPrunePreview = preview },
                                onFailure = { err -> userDbPruneError = err.message ?: "扫描失败" }
                            )
                        }
                    }
                )

                if (showUserDbPruneDialog) {
                    AlertDialog(
                        onDismissRequest = { if (!isExecutingUserDbPrune) showUserDbPruneDialog = false },
                        title = {
                            Text(tr("词频库瘦身", "Prune Pinyin UserDB", "詞頻庫瘦身"))
                        },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                when {
                                    isScanningUserDbPrune -> {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                            Text(
                                                text = tr(
                                                    "正在扫描拼音词频库（自造生词与高频词均豁免保留）…",
                                                    "Scanning Pinyin UserDB (unique & frequent words are preserved)…",
                                                    "正在掃描拼音詞頻庫（自造生詞與高頻詞均豁免保留）…"
                                                ),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }
                                    !userDbPruneError.isNullOrBlank() -> {
                                        Text(
                                            text = userDbPruneError.orEmpty(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    userDbPrunePreview != null -> {
                                        val preview = userDbPrunePreview!!
                                        if (preview.removableCount <= 0) {
                                            Text(
                                                text = tr(
                                                    "当前拼音词频库很干净（有效词条 ${preview.totalActiveEntries} 条，已豁免保护独有生词 ${preview.preservedUniqueWordsCount} 个），暂无可清理的陈旧内置词单次调频记录。",
                                                    "Your Pinyin UserDB is already clean (${preview.totalActiveEntries} active entries; ${preview.preservedUniqueWordsCount} unique words protected). Nothing to prune.",
                                                    "目前拼音詞頻庫很乾淨（有效詞條 ${preview.totalActiveEntries} 條，已豁免保護獨有生詞 ${preview.preservedUniqueWordsCount} 個），暫無可清理的陳舊內建詞單次調頻記錄。"
                                                ),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        } else {
                                            val savedLabel = formatUserDbBytes(preview.estimatedSavedBytes)
                                            Text(
                                                text = tr(
                                                    "发现可清理的陈旧内置词单次调频记录 ${preview.removableCount} 条（预计缩减 $savedLabel），你的所有自造生词（${preview.preservedUniqueWordsCount} 个独有候选）与高频词均完整保留。",
                                                    "Found ${preview.removableCount} stale single-commit built-in entries (~$savedLabel reclaimable). All unique words (${preview.preservedUniqueWordsCount}) and frequent words will be preserved.",
                                                    "發現可清理的陳舊內建詞單次調頻記錄 ${preview.removableCount} 條（預計縮減 $savedLabel），你的所有自造生詞（${preview.preservedUniqueWordsCount} 個獨有候選）與高頻詞均完整保留。"
                                                ),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                            if (preview.sampleRemovableWords.isNotEmpty()) {
                                                Text(
                                                    text = tr(
                                                        "示例词条：${preview.sampleRemovableWords.take(12).joinToString("、")}",
                                                        "Examples: ${preview.sampleRemovableWords.take(12).joinToString(", ")}",
                                                        "範例詞條：${preview.sampleRemovableWords.take(12).joinToString("、")}"
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Text(
                                                text = tr(
                                                    "点击「确认瘦身」后，会先自动保存一份本地保护快照，再重建干净词频库。",
                                                    "A local safety snapshot will be saved automatically before rebuilding your UserDB.",
                                                    "點擊「確認瘦身」後，會先自動儲存一份本機保護快照，再重建乾淨詞頻庫。"
                                                ),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            val canPrune = !isScanningUserDbPrune &&
                                !isExecutingUserDbPrune &&
                                (userDbPrunePreview?.removableCount ?: 0) > 0
                            if (canPrune) {
                                Button(
                                    onClick = {
                                        isExecutingUserDbPrune = true
                                        scope.launch {
                                            val res = executeLocalUserDbPrune(rimeDataManager)
                                            isExecutingUserDbPrune = false
                                            res.fold(
                                                onSuccess = { execRes ->
                                                    showUserDbPruneDialog = false
                                                    val savedText = formatUserDbBytes(execRes.savedBytes)
                                                    Toast.makeText(
                                                        context,
                                                        AppStrings.pick(
                                                            appLang,
                                                            "✓ 已瘦身 ${execRes.removedCount} 条陈旧记录（缩减 $savedText，已留存瘦身前快照）",
                                                            "✓ Pruned ${execRes.removedCount} stale entries ($savedText saved; pre-prune backup saved)",
                                                            "✓ 已瘦身 ${execRes.removedCount} 條陳舊記錄（縮減 $savedText，已留存瘦身前快照）"
                                                        ),
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                },
                                                onFailure = { err ->
                                                    userDbPruneError = err.message ?: "词频瘦身失败"
                                                }
                                            )
                                        }
                                    }
                                ) {
                                    Text(tr("确认瘦身", "Prune Now", "確認瘦身"))
                                }
                            }
                        },
                        dismissButton = {
                            TextButton(
                                enabled = !isExecutingUserDbPrune,
                                onClick = { showUserDbPruneDialog = false }
                            ) {
                                Text(tr("关闭", "Close", "關閉"))
                            }
                        }
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                // 行 6：紧凑底部操作胶囊（导入 Rime 方案包 + 恢复默认）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            rimeZipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                        },
                        enabled = !isDeployingRime,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = tr("导入 Rime 方案包 (.zip)", "Import Rime (.zip)", "匯入 Rime 方案包 (.zip)"),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    rimeDataManager.restoreDefaultRimeData(
                                        settings.inputScheme,
                                        settings.doublePinyinLayout
                                    )
                                }
                                    .onSuccess {
                                        refreshMountedPinyinDicts()
                                        Toast.makeText(
                                            context,
                                            AppStrings.pick(appLang, "已恢复默认雾凇词库", "Restored default Rime-Ice lexicon", "已恢復預設霧凇詞庫"),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                    .onFailure {
                                        Toast.makeText(
                                            context,
                                            AppStrings.pick(appLang, "恢复失败: ${it.message}", "Restore failed: ${it.message}", "恢復失敗: ${it.message}"),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                            }
                        },
                        enabled = !isDeployingRime,
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(tr("恢复默认", "Reset", "恢復預設"), fontSize = 12.sp)
                    }
                }
            }

            // 卡片 3：整句上下文语法模型（BSD-3-Clause librime-octagram，隔离进度条）
            MochiGroupedCard(
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_GRAMMAR_MODEL, cornerRadius = 20.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = tr("整句上下文语法模型", "Sentence Grammar Model", "整句上下文語法模型"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = tr(
                                "按需下载开源语法模型，离线提升长句准确率",
                                "Optional community model for offline sentence accuracy",
                                "按需下載開源語法模型，離線提升長句準確率"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!activeGrammarId.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = TypeFreeEmerald.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = tr("已启用", "Active", "已啟用"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = TypeFreeEmerald,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                val grammarDeploying = (rimeDeployState as? RimeDeploymentState.Deploying)?.takeIf { isGrammarTask }
                val grammarError = (rimeDeployState as? RimeDeploymentState.Error)?.takeIf { isGrammarTask }
                if (grammarError != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = ContinuousRoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
                    ) {
                        Text(
                            text = tr(
                                grammarError.message,
                                "Grammar model error: ${grammarError.message}",
                                grammarError.message
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                var matchedGrammarProgressRow = false
                RimeDataManager.GRAMMAR_MODEL_PRESETS.forEachIndexed { idx, preset ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                    }
                    val isInstalled = activeGrammarId == preset.id
                    val isDownloadingThis = grammarDeploying != null && deployTaskId == "gram:${preset.id}"
                    val isRemovingThis = grammarDeploying != null && deployTaskId == "gram:remove" && isInstalled
                    val isThisPresetBusy = isDownloadingThis || isRemovingThis
                    if (isThisPresetBusy) {
                        matchedGrammarProgressRow = true
                    }
                    val localizedName = localizedGrammarPresetName(preset, appLang)
                    val localizedSub = localizedGrammarPresetSubtitle(preset, appLang)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = localizedName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant
                                    ) {
                                        Text(
                                            text = preset.sizeLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                        )
                                    }
                                    if (isInstalled) {
                                        LocalizedCodetableBadgePill(
                                            text = tr("已启用", "Active", "已啟用"),
                                            highlight = true
                                        )
                                    }
                                }
                                Text(
                                    text = localizedSub,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 16.sp
                                )
                            }
                            if (isInstalled) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            runCatching { rimeDataManager.removeGrammarModel() }
                                                .onSuccess {
                                                    Toast.makeText(
                                                        context,
                                                        AppStrings.pick(appLang, "已停用并删除语法模型", "Removed grammar model", "已停用並刪除語法模型"),
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                                .onFailure {
                                                    Toast.makeText(
                                                        context,
                                                        AppStrings.pick(appLang, "停用失败: ${it.message}", "Failed: ${it.message}", "停用失敗: ${it.message}"),
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                        }
                                    },
                                    enabled = !isDeployingRime,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier.heightIn(min = 34.dp),
                                    shape = RoundedCornerShape(50)
                                ) {
                                    if (isRemovingThis) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(12.dp),
                                            strokeWidth = 1.8.dp
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(tr("卸载中…", "Removing…", "解除中…"), fontSize = 12.sp)
                                    } else {
                                        Text(tr("卸载", "Remove", "解除安裝"), fontSize = 12.sp)
                                    }
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                rimeDataManager.downloadGrammarModel(preset)
                                                Toast.makeText(
                                                    context,
                                                    AppStrings.pick(appLang, "✓ 已启用「$localizedName」", "✓ Enabled \"$localizedName\"", "✓ 已啟用「$localizedName」"),
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            } catch (e: Exception) {
                                                Toast.makeText(
                                                    context,
                                                    AppStrings.pick(appLang, "语法模型下载失败: ${e.message ?: "请检查网络"}", "Download failed: ${e.message ?: "Check network"}", "語法模型下載失敗: ${e.message ?: "請檢查網路"}"),
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    },
                                    enabled = !isDeployingRime,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier.heightIn(min = 34.dp),
                                    shape = RoundedCornerShape(50)
                                ) {
                                    if (grammarDeploying != null && isDownloadingThis) {
                                        val pct = (grammarDeploying.progress.coerceIn(0f, 1f) * 100).toInt()
                                        val label = if (grammarDeploying.progress >= 0.85f) {
                                            tr("启用中…", "Enabling…", "啟用中…")
                                        } else {
                                            "$pct%"
                                        }
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(12.dp),
                                            strokeWidth = 1.8.dp
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    } else {
                                        Text(tr("安装", "Install", "安裝"), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                        if (grammarDeploying != null && isThisPresetBusy) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                LinearProgressIndicator(
                                    progress = { grammarDeploying.progress.coerceIn(0.02f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                val pct = (grammarDeploying.progress.coerceIn(0f, 1f) * 100).toInt()
                                Text(
                                    text = if (appLang == AppLang.EN) {
                                        when {
                                            isRemovingThis -> "Removing grammar model and reloading…"
                                            grammarDeploying.progress >= 0.85f -> "Enabling $localizedName…"
                                            else -> "Downloading $localizedName ($pct%)…"
                                        }
                                    } else {
                                        grammarDeploying.message
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }

                if (grammarDeploying != null && !matchedGrammarProgressRow) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = ContinuousRoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Text(
                                    text = if (appLang == AppLang.EN) "Updating grammar model…" else grammarDeploying.message,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            LinearProgressIndicator(
                                progress = { grammarDeploying.progress.coerceIn(0.02f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }

            // 卡片 4：内置与集市开源方案一键安装（默认收起）
            LocalizedBuiltInPresetSchemasCard(
                repository = repository,
                rimeDeployState = rimeDeployState,
                defaultExpanded = false
            )
        }

        // 底部工具卡（从顶部降噪下沉）：AI 词库格式转换工具
        MochiGroupedCard(
            modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DICT_AI_CONVERTER, cornerRadius = 20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = tr("AI 词库格式转换工具", "AI Dict Format Converter", "AI 詞庫格式轉換工具"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = tr(
                            "把搜狗 .scel / Excel 转为 TypeFree 词库",
                            "Convert .scel / Excel word lists for TypeFree",
                            "把搜狗 .scel / Excel 轉為 TypeFree 詞庫"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2
                    )
                }
                FilledTonalButton(
                    onClick = {
                        com.typefree.ime.theme.ThemeAiSkillPromptBuilder.copyDictPromptToClipboard(context, appLang)
                    },
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.heightIn(min = 34.dp)
                ) {
                    Text(
                        text = tr("复制指令", "Copy Prompt", "複製指令"),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
    }

    if (showRimeImportDialog) {
        LocalizedRimeDictionaryImportDialog(onDismiss = { showRimeImportDialog = false })
    }

    if (showRestoreConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRestoreConfirmDialog = false },
            title = { Text(tr("恢复内置开源词库", "Restore Built-in Dictionary", "恢復內建開源詞庫")) },
            text = {
                Text(
                    tr(
                        "确定要清除当前自定义私有码表并恢复默认内置开源词库吗？",
                        "Clear the custom TSV codetable and restore the default built-in open dictionary?",
                        "確定要清除目前自訂私有碼表並恢復預設內建開源詞庫嗎？"
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    FlypyDictionary.restoreDefaultDictionary(context)
                                    TypeFreeApp.instance.reloadFlypyDictionary()
                                }
                                Toast.makeText(
                                    context,
                                    AppStrings.pick(appLang, "已恢复内置默认开源词库", "Restored built-in open dictionary", "已恢復內建預設開源詞庫"),
                                    Toast.LENGTH_SHORT
                                ).show()
                            } catch (e: Exception) {
                                Toast.makeText(
                                    context,
                                    AppStrings.pick(appLang, "恢复失败: ${e.message}", "Restore failed: ${e.message}", "恢復失敗: ${e.message}"),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            showRestoreConfirmDialog = false
                        }
                    }
                ) { Text(tr("确认恢复", "Restore", "確認恢復")) }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreConfirmDialog = false }) {
                    Text(tr("取消", "Cancel", "取消"))
                }
            }
        )
    }
}

@Composable
private fun SogouDictionaryRows(
    repository: AppRepository,
    settings: AppSettings,
    manager: RimeDataManager,
    revision: Long,
    deploying: Boolean
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<SogouPack?>(null) }
    var mounted by remember { mutableStateOf<Set<SogouPack>?>(null) }
    LaunchedEffect(revision) {
        mounted = withContext(Dispatchers.IO) { SogouPack.entries.filter(manager::hasSogouPack).toSet() }
    }
    val offline = settings.offlineConfig.mode == OfflineMode.OFFLINE_ONLY
    val failed = tr("搜狗词库操作失败，请检查网络或稍后再试", "Sogou dictionary unavailable. Check your connection or retry later.", "搜狗詞庫操作失敗，請檢查網路或稍後重試")
    val installedText = tr("已挂载，全拼、双拼和九键共用", "Installed for Full, Double and T9 Pinyin", "已掛載，全拼、雙拼和九鍵共用")
    val removedText = tr("词库已移除", "Dictionary removed", "詞庫已移除")
    for (pack in SogouPack.entries) {
        val installed = mounted?.contains(pack) == true
        val title = when (pack) {
            SogouPack.TRENDING -> tr("搜狗 · 网络流行新词", "Sogou · Trending", "搜狗 · 網路流行新詞")
            SogouPack.TECH -> tr("搜狗 · 计算机词汇", "Sogou · Computing", "搜狗 · 電腦詞彙")
            SogouPack.IDIOMS -> tr("搜狗 · 成语俗语", "Sogou · Idioms", "搜狗 · 成語俗語")
        }
        DictionaryPackageRow(
            title = title, sizeBadge = null, installedBadge = null,
            subtitle = when {
                busy == pack && installed -> tr("正在移除…", "Removing…", "正在移除…")
                busy == pack -> tr("正在下载、校验并部署…", "Downloading, checking and installing…", "正在下載、校驗並部署…")
                installed -> installedText
                offline -> tr("纯离线模式下不可下载", "Offline-only mode", "純離線模式下不可下載")
                else -> tr("搜狗官网直下，本地转换后自动挂载", "Download from Sogou and install locally", "搜狗官網直下，本機轉換後自動掛載")
            },
            actionLabel = if (installed) tr("卸载", "Remove", "解除安裝") else tr("下载", "Download", "下載"),
            isPrimaryAction = !installed,
            enabled = !deploying && mounted != null && busy == null && (installed || !offline),
            onClick = {
                if (busy == null) {
                    busy = pack
                    scope.launch {
                        try {
                            val data = if (installed) null else pack.fetch(repository.settings.value.offlineConfig.mode)
                            val latest = repository.settings.value
                            check(installed || latest.offlineConfig.mode != OfflineMode.OFFLINE_ONLY)
                            manager.changeSogouPack(pack, data, latest.inputScheme, latest.doublePinyinLayout)
                            mounted = withContext(Dispatchers.IO) { SogouPack.entries.filter(manager::hasSogouPack).toSet() }
                            Toast.makeText(context, if (installed) removedText else installedText, Toast.LENGTH_SHORT).show()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            Toast.makeText(context, failed, Toast.LENGTH_LONG).show()
                        } finally {
                            busy = null
                        }
                    }
                }
            }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
    }
}

@Composable
private fun DictionaryPackageRow(
    title: String,
    sizeBadge: String?,
    installedBadge: String?,
    subtitle: String,
    actionLabel: String,
    isPrimaryAction: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!sizeBadge.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = sizeBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
                if (!installedBadge.isNullOrBlank()) {
                    LocalizedCodetableBadgePill(
                        text = installedBadge,
                        highlight = true
                    )
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (isPrimaryAction) {
            FilledTonalButton(
                onClick = onClick,
                enabled = enabled,
                shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 34.dp)
            ) {
                Text(
                    text = actionLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        } else {
            OutlinedButton(
                onClick = onClick,
                enabled = enabled,
                shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 34.dp)
            ) {
                Text(
                    text = actionLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

private fun localizedGrammarPresetName(preset: GrammarModelPreset, lang: AppLang): String {
    return when (preset.id) {
        "zh-hans-t-essay-bgc-compact" -> AppStrings.pick(lang, "八股文 · 轻量", "Essay Compact", "八股文 · 輕量")
        "zh-hans-t-essay-bgw-compact" -> AppStrings.pick(lang, "八股文 · 标准", "Essay Standard", "八股文 · 標準")
        "wanxiang-lts-zh-hans" -> AppStrings.pick(lang, "万象 LTS · 旗舰", "Wanxiang LTS Flagship", "萬象 LTS · 旗艦")
        else -> preset.displayName
    }
}

private fun localizedGrammarPresetSubtitle(preset: GrammarModelPreset, lang: AppLang): String {
    return when (preset.id) {
        "zh-hans-t-essay-bgc-compact" -> AppStrings.pick(
            lang,
            "轻量低内存，快速体验长句纠偏",
            "Lightweight & low RAM for fast sentence accuracy",
            "輕量低記憶體，快速體驗長句糾偏"
        )
        "zh-hans-t-essay-bgw-compact" -> AppStrings.pick(
            lang,
            "覆盖更广，日常全拼与双拼均衡推荐",
            "Balanced daily accuracy for Pinyin & Shuangpin",
            "覆蓋更廣，日常全拼與雙拼均衡推薦"
        )
        "wanxiang-lts-zh-hans" -> AppStrings.pick(
            lang,
            "现代语料旗舰精度，建议 Wi-Fi 下载",
            "Flagship sentence accuracy (Wi-Fi recommended)",
            "現代語料旗艦精度，建議 Wi-Fi 下載"
        )
        else -> preset.subtitle
    }
}

internal fun localizedPresetInfo(
    preset: PresetSchemaCatalog.PresetSchemaInfo,
    lang: AppLang
): Triple<String, String, String> {
    return when (preset.id) {
        "xkjd6" -> Triple(
            AppStrings.pick(lang, preset.displayName, "XKJD 6 (KeyTao)", "星空鍵道 6"),
            AppStrings.pick(lang, preset.archetypeLabel, "Push-Commit (PUSH_TOPUP)", "頂功碼表 (PUSH_TOPUP_CODE)"),
            AppStrings.pick(
                lang,
                preset.description,
                "Open-source sound-shape push-commit scheme (xkinput/KeyTao) with native librime-lua top-up processor.",
                "開源音形頂功方案（xkinput/KeyTao），聲韻雙拼 + a/e/i/o/u/v 頂功筆畫分離，內建原生頂屏。"
            )
        )
        "wubi86" -> Triple(
            AppStrings.pick(lang, preset.displayName, "Wubi 86", "五筆 86"),
            AppStrings.pick(lang, preset.archetypeLabel, "4-Code Shape (FIXED_SHAPECODE)", "純形定長 (FIXED_SHAPECODE)"),
            AppStrings.pick(
                lang,
                preset.description,
                "Classic 86 Wubi shape-code table (rime/rime-wubi) with strict 4-code length and 5th-key auto-commit.",
                "經典 86 版五筆字型碼表（rime/rime-wubi），四碼定長空碼不亂切分，第 5 碼自動頂首選上屏。"
            )
        )
        "tigress" -> Triple(
            AppStrings.pick(lang, preset.displayName, "Tiger Code (Words & Phrases)", "虎碼官方字詞"),
            AppStrings.pick(lang, preset.archetypeLabel, "4-Code Shape (FIXED_SHAPECODE)", "純形定長 (FIXED_SHAPECODE)"),
            AppStrings.pick(
                lang,
                preset.description,
                "Official Tiger Code phrase edition (117k chars + 130k words), unique 4-code auto-commit & 5th-key push.",
                "虎碼官方字詞版（11.7 萬單字 + 13 萬全碼詞 + 3 千簡詞），四碼唯一自動上屏、五碼頂。"
            )
        )
        "tiger" -> Triple(
            AppStrings.pick(lang, preset.displayName, "Tiger Code (Single-Char)", "虎碼官方單字"),
            AppStrings.pick(lang, preset.archetypeLabel, "4-Code Shape (FIXED_SHAPECODE)", "純形定長 (FIXED_SHAPECODE)"),
            AppStrings.pick(
                lang,
                preset.description,
                "Official Tiger Code single-character edition (117k chars, zero phrase collisions), ideal for char-by-char masters.",
                "虎碼官方單字全集版（11.7 萬單字，零詞組干擾），四碼唯一自動上屏、五碼頂，適合單字流。"
            )
        )
        else -> Triple(preset.displayName, preset.archetypeLabel, preset.description)
    }
}

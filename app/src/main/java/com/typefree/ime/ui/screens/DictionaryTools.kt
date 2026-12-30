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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.typefree.core.ime.enhancer.ShadowDictManager
import com.typefree.core.ime.enhancer.UserDbPrunePreview
import com.typefree.core.ime.enhancer.UserDbPruneScanner
import com.typefree.core.ime.importer.SubDictToggleManager
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ime.flypy.FlypyDictionary
import com.typefree.ime.ui.components.SmoothDisclosure
import com.typefree.ime.ui.components.TypeFreeSwitch
import com.typefree.ime.ui.theme.TypeFreeAmber
import com.typefree.ime.ui.theme.TypeFreeEmerald
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalizedSubDictManagerSection(
    context: Context,
    rimeDataManager: RimeDataManager,
    schemaId: String,
    deployState: RimeDeploymentState,
    metadataVersion: Long,
    isBusy: Boolean,
    onFeedback: (Boolean, String) -> Unit
) {
    val appLang = LocalAppLanguage.current
    val scope = rememberCoroutineScope()
    var subDicts by remember { mutableStateOf<List<SubDictToggleManager.SubDictDescriptor>>(emptyList()) }
    var isImportingExt by remember { mutableStateOf(false) }
    var isReloading by remember { mutableStateOf(false) }
    var previewSpec by remember { mutableStateOf<CustomDictPreviewSpec?>(null) }

    fun refreshSubDicts() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    rimeDataManager.getSubDictToggleManager().listAvailableSubDicts(schemaId)
                }.getOrDefault(emptyList())
            }
            subDicts = loaded
        }
    }

    LaunchedEffect(schemaId, deployState, metadataVersion) {
        refreshSubDicts()
    }

    val extDictPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            isImportingExt = true
            scope.launch {
                try {
                    val fileName = resolveStudioDocName(context, uri) ?: "custom_ext.tsv"
                    val descriptor = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            rimeDataManager.importExtSubDictionary(fileName, stream, schemaId)
                        } ?: throw IllegalArgumentException(
                            AppStrings.pick(appLang, "无法读取所选词库文件", "Cannot read selected file", "無法讀取所選詞庫檔案")
                        )
                    }
                    refreshSubDicts()
                    val okMsg = AppStrings.pick(
                        appLang,
                        "✓ 已导入并生效扩展词库「${descriptor.displayName}」（共 ${descriptor.entryCount} 词，点击词库可查看词条）",
                        "✓ Imported & activated \"${descriptor.displayName}\" (${descriptor.entryCount} words)",
                        "✓ 已匯入並生效擴充詞庫「${descriptor.displayName}」（共 ${descriptor.entryCount} 詞）"
                    )
                    onFeedback(true, okMsg)
                    Toast.makeText(context, okMsg, Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    onFeedback(
                        false,
                        AppStrings.pick(
                            appLang,
                            "导入扩展词库失败: ${e.message ?: "格式错误"}",
                            "Failed to import ext dict: ${e.message ?: "Invalid format"}",
                            "匯入擴充詞庫失敗: ${e.message ?: "格式錯誤"}"
                        )
                    )
                } finally {
                    isImportingExt = false
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (subDicts.isEmpty()) {
            Text(
                text = tr(
                    "未发现可用子词库或 ext/ 扩展词库，可点击下方导入 .dict.yaml / .tsv / .txt 词库。",
                    "No sub-dictionaries or ext/ files yet. Import a .dict.yaml / .tsv / .txt lexicon below.",
                    "未發現可用子詞庫或 ext/ 擴充詞庫，可點擊下方匯入 .dict.yaml / .tsv / .txt 詞庫。"
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            subDicts.forEach { desc ->
                val openPreview = {
                    val isEditableExt = !desc.isBuiltIn
                    previewSpec = CustomDictPreviewSpec(
                        title = desc.displayName,
                        relativePath = desc.relativePath,
                        isPinyin = false,
                        canDelete = isEditableExt,
                        loadPage = { query, limit ->
                            rimeDataManager.getSubDictToggleManager().previewSubDict(desc.name, query, limit)
                        },
                        onDelete = if (isEditableExt) {
                            {
                                rimeDataManager.removeExtSubDictionary(desc.name, schemaId)
                                refreshSubDicts()
                                val msg = AppStrings.pick(
                                    appLang,
                                    "已移除扩展词库「${desc.displayName}」",
                                    "Removed ext dict \"${desc.displayName}\"",
                                    "已移除擴充詞庫「${desc.displayName}」"
                                )
                                onFeedback(true, msg)
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            null
                        },
                        onUpdateEntry = if (isEditableExt) {
                            { entry, newWord, newCode, newWeight ->
                                val ok = rimeDataManager.updateCustomDictEntrySync(
                                    isPinyin = false,
                                    schemaId = schemaId,
                                    dictIdOrStem = desc.name,
                                    lineIndex = entry.lineIndex,
                                    expectedWord = entry.word,
                                    newWord = newWord,
                                    newCode = newCode,
                                    newWeight = newWeight
                                )
                                if (ok) refreshSubDicts()
                                ok
                            }
                        } else null,
                        onRemoveEntry = if (isEditableExt) {
                            { entry ->
                                val ok = rimeDataManager.removeCustomDictEntrySync(
                                    isPinyin = false,
                                    schemaId = schemaId,
                                    dictIdOrStem = desc.name,
                                    lineIndex = entry.lineIndex,
                                    expectedWord = entry.word
                                )
                                if (ok) refreshSubDicts()
                                ok
                            }
                        } else null,
                        onReadSource = if (isEditableExt) {
                            { rimeDataManager.readCustomDictEditableSourceSync(isPinyin = false, dictIdOrStem = desc.name) }
                        } else null,
                        onSaveSource = if (isEditableExt) {
                            { rawText ->
                                val res = rimeDataManager.saveCustomDictEditableSourceSync(
                                    isPinyin = false,
                                    schemaId = schemaId,
                                    dictIdOrStem = desc.name,
                                    rawText = rawText
                                )
                                if (res.first) refreshSubDicts()
                                res
                            }
                        } else null
                    )
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { openPreview() },
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = desc.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                LocalizedCodetableBadgePill(
                                    text = if (desc.isBuiltIn) tr("内置", "Built-in", "內建") else tr("扩展", "Ext", "擴充"),
                                    highlight = !desc.isBuiltIn
                                )
                                if (desc.entryCount > 0) {
                                    LocalizedCodetableBadgePill(
                                        text = tr("${desc.entryCount} 词", "${desc.entryCount} words", "${desc.entryCount} 詞"),
                                        highlight = false
                                    )
                                }
                            }
                            Text(
                                text = tr(
                                    "${desc.relativePath} · 点击查看词条",
                                    "${desc.relativePath} · Tap to view entries",
                                    "${desc.relativePath} · 點擊查看詞條"
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TypeFreeSwitch(
                            checked = desc.enabled,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        rimeDataManager.getSubDictToggleManager()
                                            .setSubDictEnabled(schemaId, desc.name, checked)
                                        rimeDataManager.reloadActiveEnhancedSchema(schemaId)
                                    }
                                    refreshSubDicts()
                                    onFeedback(
                                        true,
                                        AppStrings.pick(
                                            appLang,
                                            "✓ ${desc.displayName} 已${if (checked) "启用" else "停用"}并生效",
                                            "✓ ${desc.displayName} ${if (checked) "enabled" else "disabled"}",
                                            "✓ ${desc.displayName} 已${if (checked) "啟用" else "停用"}並生效"
                                        )
                                    )
                                }
                            }
                        )
                    }
                }
            }
        }

        previewSpec?.let { spec ->
            CustomDictEntriesPreviewDialog(
                spec = spec,
                onDismiss = { previewSpec = null }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(
                onClick = {
                    extDictPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*"))
                },
                enabled = !isBusy && !isImportingExt,
                modifier = Modifier.weight(1.3f),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = if (isImportingExt) {
                        tr("导入中...", "Importing...", "匯入中...")
                    } else {
                        tr("导入扩展词库 (.dict.yaml / .tsv / .txt)", "Import Ext (.dict.yaml / .tsv / .txt)", "匯入擴充詞庫 (.dict.yaml / .tsv / .txt)")
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = {
                    isReloading = true
                    scope.launch {
                        try {
                            val resultState = withContext(Dispatchers.IO) {
                                rimeDataManager.reloadActiveEnhancedSchema(schemaId)
                            }
                            if (resultState is RimeDeploymentState.Error) {
                                onFeedback(
                                    false,
                                    AppStrings.pick(appLang, "重新部署失败: ${resultState.message}", "Redeploy failed: ${resultState.message}", "重新部署失敗: ${resultState.message}")
                                )
                            } else {
                                onFeedback(
                                    true,
                                    AppStrings.pick(appLang, "✓ 子词库配置已重新部署生效", "✓ Sub-dictionaries redeployed", "✓ 子詞庫設定已重新部署生效")
                                )
                            }
                        } catch (e: Exception) {
                            onFeedback(
                                false,
                                AppStrings.pick(appLang, "重新部署失败: ${e.message ?: "未知错误"}", "Redeploy failed: ${e.message ?: "Error"}", "重新部署失敗: ${e.message ?: "未知錯誤"}")
                            )
                        } finally {
                            isReloading = false
                        }
                    }
                },
                enabled = !isBusy && !isReloading,
                modifier = Modifier.weight(0.7f),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
            ) {
                Text(
                    text = if (isReloading) tr("部署中...", "Deploying...", "部署中...") else tr("重新部署", "Redeploy", "重新部署"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
internal fun LocalizedShadowRulesSection(
    context: Context,
    rimeDataManager: RimeDataManager,
    schemaId: String,
    deployState: RimeDeploymentState,
    metadataVersion: Long,
    onFeedback: (Boolean, String) -> Unit
) {
    val appLang = LocalAppLanguage.current
    val scope = rememberCoroutineScope()
    var rules by remember { mutableStateOf(ShadowDictManager.ShadowRuleState()) }

    fun refreshRules() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    rimeDataManager.getShadowDictManager(schemaId).loadRules()
                }.getOrDefault(ShadowDictManager.ShadowRuleState())
            }
            rules = loaded
        }
    }

    LaunchedEffect(schemaId, deployState, metadataVersion) {
        refreshRules()
    }

    fun applyShadowMutation(feedbackText: String, mutation: (ShadowDictManager) -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) {
                mutation(rimeDataManager.getShadowDictManager(schemaId))
                if (rimeDataManager.isReady) {
                    runCatching { rimeDataManager.reloadActiveEnhancedSchema(schemaId) }
                }
            }
            refreshRules()
            onFeedback(true, feedbackText)
        }
    }

    val pinnedTotal = rules.pinnedByCode.values.sumOf { it.size }
    val blockedTotal = rules.blockedWords.size

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = tr(
                    "置顶 $pinnedTotal 条 · 屏蔽 $blockedTotal 词",
                    "$pinnedTotal pinned · $blockedTotal blocked",
                    "置頂 $pinnedTotal 條 · 封鎖 $blockedTotal 詞"
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(
                    onClick = { refreshRules() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(tr("刷新", "Refresh", "重新整理"), style = MaterialTheme.typography.labelMedium)
                }
                if (rules.pinnedByCode.isNotEmpty() || rules.blockedWords.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            val clearMsg = AppStrings.pick(appLang, "✓ 已清空全部置顶与屏蔽规则", "✓ Cleared all pin & block rules", "✓ 已清空全部置頂與封鎖規則")
                            applyShadowMutation(clearMsg) { it.clearAll() }
                            Toast.makeText(context, clearMsg, Toast.LENGTH_SHORT).show()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(tr("清空全部", "Clear All", "清空全部"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        if (rules.pinnedByCode.isEmpty() && rules.blockedWords.isEmpty()) {
            Text(
                text = tr(
                    "暂无置顶或屏蔽规则。打字时长按候选词即可快速置顶首选或屏蔽词条。",
                    "No pin or block rules yet. Long-press any candidate on the keyboard to pin it to 1st or block it.",
                    "尚無置頂或封鎖規則。打字時長按候選詞即可快速置頂首選或封鎖詞條。"
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            rules.pinnedByCode.forEach { (code, words) ->
                words.forEach { word ->
                    LocalizedShadowRuleRow(
                        tag = code,
                        tagHighlight = true,
                        word = word,
                        actionLabel = tr("取消置顶", "Unpin", "取消置頂"),
                        onAction = {
                            applyShadowMutation(
                                AppStrings.pick(appLang, "已取消置顶「$word ($code)」", "Unpinned \"$word ($code)\"", "已取消置頂「$word ($code)」")
                            ) {
                                it.unpinWord(code, word)
                            }
                        }
                    )
                }
            }
            rules.blockedWords.forEach { word ->
                LocalizedShadowRuleRow(
                    tag = tr("已屏蔽", "Blocked", "已封鎖"),
                    tagHighlight = false,
                    word = word,
                    actionLabel = tr("取消屏蔽", "Unblock", "取消封鎖"),
                    onAction = {
                        applyShadowMutation(
                            AppStrings.pick(appLang, "已取消屏蔽「$word」", "Unblocked \"$word\"", "已取消封鎖「$word」")
                        ) {
                            it.unblockWord(word)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun LocalizedShadowRuleRow(
    tag: String,
    tagHighlight: Boolean,
    word: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LocalizedCodetableBadgePill(text = tag, highlight = tagHighlight, monospace = tagHighlight)
                Text(
                    text = word,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(
                onClick = onAction,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (tagHighlight) MaterialTheme.colorScheme.primary else TypeFreeAmber
                )
            }
        }

        CodetableExtDictSampleHelper(context = androidx.compose.ui.platform.LocalContext.current)
    }
}

@Composable
internal fun LocalizedCodetableSegmentTab(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
        )
    }
}

@Composable
internal fun LocalizedCodetableBadgePill(
    text: String,
    highlight: Boolean,
    monospace: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (highlight) {
            TypeFreeEmerald.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }
    ) {
        Text(
            text = text,
            style = if (monospace) {
                MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.labelSmall
            },
            fontWeight = FontWeight.SemiBold,
            color = if (highlight) TypeFreeEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

@Composable
internal fun LocalizedRimeDictionaryImportDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val appLang = LocalAppLanguage.current
    val coroutineScope = rememberCoroutineScope()

    var mainDictUri by remember { mutableStateOf<Uri?>(null) }
    var mainDictFileName by remember { mutableStateOf("") }
    var dzDictUri by remember { mutableStateOf<Uri?>(null) }
    var dzDictFileName by remember { mutableStateOf("") }

    var isPasteExpanded by remember { mutableStateOf(false) }
    var rawTsvText by rememberSaveable { mutableStateOf("") }

    var isImporting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val fileMimeTypes = remember {
        arrayOf("text/*", "application/octet-stream", "*/*")
    }

    val mainDictLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            mainDictUri = uri
            mainDictFileName = resolveStudioDocName(context, uri) ?: uri.lastPathSegment ?: "dict.tsv"
            errorMessage = null
        }
    }

    val dzDictLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            dzDictUri = uri
            dzDictFileName = resolveStudioDocName(context, uri) ?: uri.lastPathSegment ?: "dz.tsv"
        }
    }

    AlertDialog(
        onDismissRequest = {
            if (!isImporting) onDismiss()
        },
        title = {
            Text(
                text = tr("导入自定义 TSV 码表", "Import Custom TSV Codetable", "匯入自訂 TSV 碼表"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = tr(
                        "通过系统安全文件选择器选取手机中的 TSV/TXT 码表文件，纯本地写入应用私有空间。",
                        "Pick a TSV/TXT codetable file from your device. Stored strictly offline in app-private storage.",
                        "透過系統安全檔案選擇器選取手機中的 TSV/TXT 碼表檔案，純本機寫入應用私有空間。"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = tr("主词库文件 (必需)", "Main Codetable File (Required)", "主詞庫檔案 (必需)"),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = tr(
                                "格式: 编码\\t候选词1\\t候选词2...",
                                "Format: code\\tword1\\tword2...",
                                "格式: 編碼\\t候選詞1\\t候選詞2..."
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (mainDictUri != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(TypeFreeEmerald.copy(alpha = 0.12f))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = mainDictFileName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TypeFreeEmerald,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = {
                                        mainDictUri = null
                                        mainDictFileName = ""
                                    },
                                    enabled = !isImporting,
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = tr("清除", "Clear", "清除"),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = { mainDictLauncher.launch(fileMimeTypes) },
                                enabled = !isImporting,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(vertical = 8.dp)
                            ) {
                                Text(tr("选择主词库文件 (.tsv/.txt)", "Select Main TSV/TXT File", "選擇主詞庫檔案 (.tsv/.txt)"))
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = tr("单字四码反查表 (可选)", "4-Code Reverse Lookup Table (Optional)", "單字四碼反查表 (可選)"),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = tr(
                                "格式: 4码编码\\t单字（用于 ` 通配符反查）",
                                "Format: 4code\\tchar (used for '`' wildcard lookup)",
                                "格式: 4碼編碼\\t單字（用於 ` 萬用字元反查）"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (dzDictUri != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(TypeFreeEmerald.copy(alpha = 0.12f))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = dzDictFileName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TypeFreeEmerald,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = {
                                        dzDictUri = null
                                        dzDictFileName = ""
                                    },
                                    enabled = !isImporting,
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = tr("清除", "Clear", "清除"),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = { dzDictLauncher.launch(fileMimeTypes) },
                                enabled = !isImporting,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(vertical = 8.dp)
                            ) {
                                Text(tr("选择反查表文件 (可选)", "Select Reverse Table (Optional)", "選擇反查表檔案 (可選)"))
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { isPasteExpanded = !isPasteExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isPasteExpanded) {
                                tr("▼ 收起文本粘贴区", "▼ Hide Direct TSV Paste", "▼ 收起文字貼上區")
                            } else {
                                tr("▶ 展开文本直接粘贴区 (限小片段)", "▶ Paste Small TSV Snippet Directly", "▶ 展開文字直接貼上區 (限小片段)")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    SmoothDisclosure(expanded = isPasteExpanded) {
                        OutlinedTextField(
                            value = rawTsvText,
                            onValueChange = {
                                rawTsvText = it
                                if (it.isNotBlank()) mainDictUri = null
                            },
                            label = { Text(tr("粘贴主词库小片段 (TSV)", "Paste TSV Snippet", "貼上主詞庫小片段 (TSV)")) },
                            placeholder = { Text("uijm\\t时间\\t实践\\nxhyx\\t小鹤音形") },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                                .height(90.dp),
                            maxLines = 4,
                            enabled = !isImporting
                        )
                    }
                }

                if (errorMessage != null) {
                    Text(
                        text = errorMessage ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (isImporting) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = tr("正在导入并构建内存索引…", "Importing & indexing in memory…", "正在匯入並建立記憶體索引…"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        },
        confirmButton = {
            val canSubmit = (mainDictUri != null || rawTsvText.isNotBlank()) && !isImporting
            Button(
                onClick = {
                    isImporting = true
                    errorMessage = null
                    coroutineScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val dictIn = when {
                                    mainDictUri != null -> {
                                        context.contentResolver.openInputStream(mainDictUri!!)
                                            ?: throw IllegalStateException(
                                                AppStrings.pick(appLang, "无法读取选中的主词库文件", "Cannot read selected main file", "無法讀取選取的主詞庫檔案")
                                            )
                                    }
                                    rawTsvText.isNotBlank() -> ByteArrayInputStream(rawTsvText.toByteArray(Charsets.UTF_8))
                                    else -> throw IllegalStateException(
                                        AppStrings.pick(appLang, "请选择主词库文件或输入文本", "Please select a TSV file or paste text", "請選擇主詞庫檔案或輸入文字")
                                    )
                                }
                                val dzIn = dzDictUri?.let { context.contentResolver.openInputStream(it) }
                                dictIn.use { dStream ->
                                    if (dzIn != null) {
                                        dzIn.use { zStream ->
                                            FlypyDictionary.importCustomDictionary(context, dStream, zStream)
                                        }
                                    } else {
                                        FlypyDictionary.importCustomDictionary(context, dStream, null)
                                    }
                                }
                                TypeFreeApp.instance.reloadFlypyDictionary()
                            }
                            Toast.makeText(
                                context,
                                AppStrings.pick(appLang, "✓ 已导入自定义 TSV 码表", "✓ Imported custom TSV codetable", "✓ 已匯入自訂 TSV 碼表"),
                                Toast.LENGTH_LONG
                            ).show()
                            isImporting = false
                            onDismiss()
                        } catch (e: Exception) {
                            isImporting = false
                            errorMessage = e.message ?: AppStrings.pick(appLang, "导入失败", "Import failed", "匯入失敗")
                        }
                    }
                },
                enabled = canSubmit
            ) {
                Text(tr("开始导入", "Import", "開始匯入"))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { if (!isImporting) onDismiss() },
                enabled = !isImporting
            ) {
                Text(tr("取消", "Cancel", "取消"))
            }
        }
    )
}

private fun resolveStudioDocName(context: Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx != -1 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    } catch (_: Exception) {
        null
    }
}

@Composable
internal fun KeyboardAssetMetricTile(
    label: String,
    value: String,
    unit: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(modifier = Modifier.width(3.dp))
                Text(
                    text = unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(bottom = 1.dp)
                )
            }
        }
    }
}

internal data class LocalUserDbPruneExecResult(
    val removedCount: Int,
    val savedBytes: Long
)

internal fun formatUserDbBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "$safe B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
    }
}

private fun collectBuiltInPinyinDictFiles(sharedDir: File): List<File> {
    val cnDicts = File(sharedDir, "cn_dicts")
    if (!cnDicts.isDirectory) return emptyList()
    return cnDicts.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".dict.yaml", ignoreCase = true) && !it.name.startsWith("user_") }
}

private fun collectSyncedUserDbTxtFiles(userDir: File): List<File> {
    val syncRoot = File(userDir, "sync")
    if (!syncRoot.isDirectory) return emptyList()
    return syncRoot.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".userdb.txt", ignoreCase = true) }
        .toList()
}

internal suspend fun previewLocalUserDbPrune(
    rimeDataManager: RimeDataManager
): Result<UserDbPrunePreview> = withContext(Dispatchers.IO) {
    runCatching {
        rimeDataManager.syncUserDataLocked()
        val userFiles = collectSyncedUserDbTxtFiles(rimeDataManager.userDir)
        val builtInFiles = collectBuiltInPinyinDictFiles(rimeDataManager.sharedDir)
        UserDbPruneScanner.scanFiles(
            userDbFiles = userFiles,
            builtInDictFiles = builtInFiles
        )
    }
}

internal suspend fun executeLocalUserDbPrune(
    rimeDataManager: RimeDataManager
): Result<LocalUserDbPruneExecResult> = withContext(Dispatchers.IO) {
    runCatching {
        rimeDataManager.syncUserDataLocked()
        val userFiles = collectSyncedUserDbTxtFiles(rimeDataManager.userDir)
        val builtInFiles = collectBuiltInPinyinDictFiles(rimeDataManager.sharedDir)
        val preview = UserDbPruneScanner.scanFiles(
            userDbFiles = userFiles,
            builtInDictFiles = builtInFiles
        )
        if (preview.removableCount <= 0 || preview.matchedBuiltInWords.isEmpty()) {
            return@runCatching LocalUserDbPruneExecResult(removedCount = 0, savedBytes = 0L)
        }
        val backupDir = File(rimeDataManager.userDir, "userdb_prune_backup").apply { mkdirs() }
        var totalRemoved = 0
        var totalSavedBytes = 0L
        for (file in userFiles) {
            val rawText = file.readText(StandardCharsets.UTF_8)
            val backupFile = File(backupDir, "${file.parentFile?.name.orEmpty()}_${file.name}.bak")
            backupFile.writeText(rawText, StandardCharsets.UTF_8)
            val pruned = UserDbPruneScanner.pruneUserDbText(
                rawText = rawText,
                removableWords = preview.matchedBuiltInWords
            )
            if (pruned.removedCount > 0) {
                file.writeText(pruned.prunedText, StandardCharsets.UTF_8)
                totalRemoved += pruned.removedCount
                totalSavedBytes += pruned.savedBytes
            }
        }
        if (totalRemoved > 0) {
            rimeDataManager.syncExternalUserDbFromPeerSync(clearExistingUserDb = true)
        }
        LocalUserDbPruneExecResult(removedCount = totalRemoved, savedBytes = totalSavedBytes)
    }
}

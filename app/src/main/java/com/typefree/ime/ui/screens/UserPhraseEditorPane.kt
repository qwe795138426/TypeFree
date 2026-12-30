package com.typefree.ime.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.core.ime.enhancer.DdcmdCompatibilityParser
import com.typefree.core.ime.enhancer.DdcmdParseResult
import com.typefree.core.ime.enhancer.DirectCommandEngine
import com.typefree.core.ime.importer.CustomUserPhraseFileEditor
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ui.theme.TypeFreeEmerald
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalizedUserPhraseEditorSection(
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
    var managePersonalEn by rememberSaveable { mutableStateOf(false) }
    val targetSchemaId = if (managePersonalEn) "en_personal" else schemaId
    // selectedTab: 0 = 置顶词 (_top.txt), 1 = 自造词/英文词 (_user.txt), 2 = 待转正临时词 (.temp_phrases.tsv / .staging.tsv)
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val isTempTab = selectedTab == 2
    val isTopPinned = if (managePersonalEn || isTempTab) false else (selectedTab == 0)

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var displayLimit by remember(targetSchemaId, selectedTab, searchQuery) { mutableIntStateOf(100) }
    var showAddPhraseDialog by remember { mutableStateOf(false) }
    var editingPhraseEntry by remember { mutableStateOf<CustomUserPhraseFileEditor.UserPhraseEntry?>(null) }
    var showBatchTsvDialog by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<CustomUserPhraseFileEditor.UserPhraseEntry>>(emptyList()) }
    var tempEntries by remember {
        mutableStateOf<List<com.typefree.core.ime.enhancer.PersistentCodetablePhraseLearner.TempPhraseSnapshot>>(emptyList())
    }
    var isReloading by remember { mutableStateOf(false) }
    val isXiaoheSchema = targetSchemaId == "flypy"
    var fallbackReverseMap by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }

    val effectiveReverseMap = remember(isXiaoheSchema, rimeDataManager.activeReverseLookupMap, fallbackReverseMap, metadataVersion) {
        if (!isXiaoheSchema) {
            emptyMap()
        } else {
            rimeDataManager.activeReverseLookupMap.ifEmpty { fallbackReverseMap }
        }
    }

    LaunchedEffect(schemaId, metadataVersion) {
        if (isXiaoheSchema && rimeDataManager.activeReverseLookupMap.isEmpty() && fallbackReverseMap.isEmpty()) {
            fallbackReverseMap = withContext(Dispatchers.IO) {
                runCatching {
                    context.assets.open("flypy_dz.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
                        DirectCommandEngine.loadReverseLookupFromDictLines(lines)
                    }
                }.getOrDefault(emptyMap())
            }
        }
    }

    fun reloadList() {
        scope.launch {
            val (loadedActive, loadedTemp) = withContext(Dispatchers.IO) {
                val active = runCatching {
                    rimeDataManager.getUserPhraseEditor(targetSchemaId).listPhrases(isTopPinned)
                }.getOrDefault(emptyList())
                val temp = runCatching {
                    rimeDataManager.listTempStagingPhrasesSync(targetSchemaId)
                }.getOrDefault(emptyList())
                active to temp
            }
            entries = loadedActive
            tempEntries = loadedTemp
        }
    }

    LaunchedEffect(targetSchemaId, isTopPinned, isTempTab, deployState, metadataVersion) {
        reloadList()
    }

    val normalizedQuery = remember(searchQuery) { searchQuery.trim().lowercase() }
    val filteredEntries = remember(entries, normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            entries
        } else {
            entries.filter {
                it.word.lowercase().contains(normalizedQuery) || it.code.lowercase().contains(normalizedQuery)
            }
        }
    }
    val filteredTempEntries = remember(tempEntries, normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            tempEntries
        } else {
            tempEntries.filter {
                it.word.lowercase().contains(normalizedQuery) || it.code.lowercase().contains(normalizedQuery)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                LocalizedCodetableSegmentTab(
                    title = tr("当前方案 ($schemaId)", "Active ($schemaId)", "目前方案 ($schemaId)"),
                    selected = !managePersonalEn,
                    onClick = {
                        managePersonalEn = false
                        if (selectedTab !in 0..2) selectedTab = 0
                    },
                    modifier = Modifier.weight(1f)
                )
                LocalizedCodetableSegmentTab(
                    title = tr("个人英文 (en_personal)", "Personal English", "個人英文 (en_personal)"),
                    selected = managePersonalEn,
                    onClick = {
                        managePersonalEn = true
                        if (selectedTab == 0) selectedTab = 1
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!managePersonalEn) {
                    LocalizedCodetableSegmentTab(
                        title = tr("置顶词", "Pinned", "置頂詞"),
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        modifier = Modifier.weight(1f)
                    )
                    LocalizedCodetableSegmentTab(
                        title = tr("自造词", "User", "自造詞"),
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        modifier = Modifier.weight(1f)
                    )
                    LocalizedCodetableSegmentTab(
                        title = tr("待转正 (${tempEntries.size})", "Staging (${tempEntries.size})", "待轉正 (${tempEntries.size})"),
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    LocalizedCodetableSegmentTab(
                        title = tr("已生效英文词", "Active Words", "已生效英文詞"),
                        selected = selectedTab != 2,
                        onClick = { selectedTab = 1 },
                        modifier = Modifier.weight(1f)
                    )
                    LocalizedCodetableSegmentTab(
                        title = tr("待转正 (${tempEntries.size})", "Staging (${tempEntries.size})", "待轉正 (${tempEntries.size})"),
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    editingPhraseEntry = null
                    showAddPhraseDialog = true
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = when {
                        managePersonalEn -> tr("添加英文词", "Add English Word", "新增英文詞")
                        isTopPinned -> tr("添加置顶词条", "Add Pinned Phrase", "新增置頂詞條")
                        else -> tr("添加自造词条", "Add User Phrase", "新增自造詞條")
                    },
                    fontWeight = FontWeight.Bold
                )
            }

            OutlinedButton(
                onClick = { showBatchTsvDialog = true },
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    text = tr("批量 TSV", "Batch TSV", "批次 TSV"),
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(10.dp),
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = tr("清空搜索", "Clear", "清空搜尋"),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            },
            placeholder = {
                Text(
                    text = tr("搜索词条或编码…", "Search phrase or code…", "搜尋詞條或編碼…"),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        )

        if (isTempTab) {
            if (filteredTempEntries.isEmpty()) {
                Text(
                    text = if (normalizedQuery.isEmpty()) {
                        tr(
                            "暂无待转正临时词（开启双层自动造词或英文记忆后，未满转正次数的词条会显示在此处）",
                            "No staging phrases yet",
                            "尚無待轉正臨時詞（開啟雙層自動造詞或英文記憶後，未滿轉正次數的詞條會顯示在此處）"
                        )
                    } else {
                        tr("没有匹配的待转正词条", "No matching staging phrases", "沒有符合的待轉正詞條")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            } else {
                val visibleTemp = filteredTempEntries.take(displayLimit)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    visibleTemp.forEach { item ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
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
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    LocalizedCodetableBadgePill(
                                        text = "${item.count}/${item.targetCount}",
                                        highlight = false,
                                        monospace = true
                                    )
                                    LocalizedCodetableBadgePill(text = item.code, highlight = true, monospace = true)
                                    Text(
                                        text = item.word,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                val ok = withContext(Dispatchers.IO) {
                                                    rimeDataManager.promoteTempStagingPhraseSync(
                                                        schemaId = targetSchemaId,
                                                        word = item.word,
                                                        code = item.code,
                                                        isTopPinned = false
                                                    )
                                                }
                                                if (ok) {
                                                    reloadList()
                                                    onFeedback(
                                                        true,
                                                        AppStrings.pick(
                                                            appLang,
                                                            "✓ 已提前转正「${item.word}」并立即生效",
                                                            "✓ Promoted \"${item.word}\" · Active now",
                                                            "✓ 已提前轉正「${item.word}」並立即生效"
                                                        )
                                                    )
                                                }
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(tr("转正", "Promote", "轉正"), style = MaterialTheme.typography.labelMedium)
                                    }
                                    IconButton(
                                        onClick = {
                                            scope.launch {
                                                val removed = withContext(Dispatchers.IO) {
                                                    rimeDataManager.removeTempStagingPhraseSync(
                                                        schemaId = targetSchemaId,
                                                        word = item.word,
                                                        code = item.code
                                                    )
                                                }
                                                if (removed) {
                                                    reloadList()
                                                    onFeedback(
                                                        true,
                                                        AppStrings.pick(
                                                            appLang,
                                                            "✓ 已移除临时词「${item.word}」",
                                                            "✓ Dismissed \"${item.word}\"",
                                                            "✓ 已移除臨時詞「${item.word}」"
                                                        )
                                                    )
                                                }
                                            }
                                        },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = tr("删除临时词", "Delete", "刪除臨時詞"),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (filteredTempEntries.size > visibleTemp.size) {
                        val remaining = filteredTempEntries.size - visibleTemp.size
                        TextButton(
                            onClick = { displayLimit += 100 },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(tr("显示更多（剩余 $remaining 条）", "Show More ($remaining left)", "顯示更多（剩餘 $remaining 條）"))
                        }
                    }
                }
            }
        } else if (filteredEntries.isEmpty()) {
            Text(
                text = if (normalizedQuery.isNotEmpty()) {
                    tr("没有匹配的词条", "No matching phrases", "沒有符合的詞條")
                } else if (isTopPinned) {
                    tr("暂无置顶词记录", "No pinned phrases yet", "尚無置頂詞記錄")
                } else {
                    tr("暂无自造词记录", "No user phrases yet", "尚無自造詞記錄")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
        } else {
            val visibleActive = filteredEntries.take(displayLimit)
            Text(
                text = tr(
                    "当前列表共 ${filteredEntries.size} 条（增删改与置顶切换均自动即时热生效）",
                    "${filteredEntries.size} entries (edits hot-reload automatically)",
                    "目前清單共 ${filteredEntries.size} 條（增刪改與置頂切換均自動即時熱生效）"
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                visibleActive.forEach { item ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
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
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                LocalizedCodetableBadgePill(text = item.code, highlight = true, monospace = true)
                                Text(
                                    text = item.word,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                if (!managePersonalEn) {
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                val toggledResult = withContext(Dispatchers.IO) {
                                                    runCatching {
                                                        rimeDataManager.updatePersonalPhraseSync(
                                                            schemaId = targetSchemaId,
                                                            oldWord = item.word,
                                                            oldCode = item.code,
                                                            oldIsTopPinned = item.isTopPinned,
                                                            newWord = item.word,
                                                            newCode = item.code,
                                                            newIsTopPinned = !item.isTopPinned,
                                                            fallbackReverseMap = effectiveReverseMap
                                                        )
                                                    }
                                                }
                                                toggledResult.onSuccess {
                                                    reloadList()
                                                    onFeedback(
                                                        true,
                                                        if (!item.isTopPinned) {
                                                            AppStrings.pick(appLang, "✓ 已将「${item.word}」设为置顶词并生效", "✓ Pinned \"${item.word}\"", "✓ 已將「${item.word}」設為置頂詞並生效")
                                                        } else {
                                                            AppStrings.pick(appLang, "✓ 已将「${item.word}」转为普通自造词并生效", "✓ Unpinned \"${item.word}\"", "✓ 已將「${item.word}」轉為普通自造詞並生效")
                                                        }
                                                    )
                                                }.onFailure { err ->
                                                    onFeedback(false, err.message ?: "切换置顶失败")
                                                }
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = if (item.isTopPinned) tr("取消置顶", "Unpin", "取消置頂") else tr("置顶", "Pin", "置頂"),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        editingPhraseEntry = item
                                        showAddPhraseDialog = true
                                    },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Edit,
                                        contentDescription = tr("编辑词条", "Edit", "編輯詞條"),
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            val removed = withContext(Dispatchers.IO) {
                                                rimeDataManager.removePersonalPhraseSync(
                                                    schemaId = targetSchemaId,
                                                    word = item.word,
                                                    code = item.code,
                                                    isTopPinned = item.isTopPinned
                                                )
                                            }
                                            if (removed) {
                                                reloadList()
                                                onFeedback(
                                                    true,
                                                    AppStrings.pick(
                                                        appLang,
                                                        "✓ 已删除「${item.word}」并立即生效",
                                                        "✓ Removed \"${item.word}\" · Active now",
                                                        "✓ 已刪除「${item.word}」並立即生效"
                                                    )
                                                )
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = tr("删除词条", "Delete", "刪除詞條"),
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                if (filteredEntries.size > visibleActive.size) {
                    val remaining = filteredEntries.size - visibleActive.size
                    TextButton(
                        onClick = { displayLimit += 100 },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(tr("显示更多词条（剩余 $remaining 条）", "Show More ($remaining left)", "顯示更多詞條（剩餘 $remaining 條）"))
                    }
                }
            }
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
                                AppStrings.pick(appLang, "✓ 已重新部署「$schemaId」", "✓ Redeployed \"$schemaId\"", "✓ 已重新部署「$schemaId」")
                            )
                            Toast.makeText(
                                context,
                                AppStrings.pick(appLang, "✓ 词库已重新部署生效", "✓ Lexicon redeployed", "✓ 詞庫已重新部署生效"),
                                Toast.LENGTH_SHORT
                            ).show()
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
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)
        ) {
            if (isReloading) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(6.dp))
                Text(tr("正在部署...", "Deploying...", "正在部署..."))
            } else {
                Icon(imageVector = Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(tr("手动完整重部署词库", "Full Redeploy Lexicon", "手動完整重部署詞庫"), fontWeight = FontWeight.SemiBold)
            }
        }
    }

    if (showAddPhraseDialog) {
        val editing = editingPhraseEntry
        LocalizedAddUserPhraseDialog(
            schemaId = targetSchemaId,
            initialIsTopPinned = editing?.isTopPinned ?: isTopPinned,
            editingEntry = editing,
            codeDeriver = { raw ->
                rimeDataManager.derivePhraseCodeForSchema(targetSchemaId, raw, effectiveReverseMap)
            },
            onDismiss = {
                showAddPhraseDialog = false
                editingPhraseEntry = null
            },
            onConfirmAdd = { cleanWord, cleanCode, targetTopPinned ->
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        runCatching {
                            if (editing != null) {
                                val resolved = rimeDataManager.updatePersonalPhraseSync(
                                    schemaId = targetSchemaId,
                                    oldWord = editing.word,
                                    oldCode = editing.code,
                                    oldIsTopPinned = editing.isTopPinned,
                                    newWord = cleanWord,
                                    newCode = cleanCode,
                                    newIsTopPinned = if (managePersonalEn) false else targetTopPinned,
                                    fallbackReverseMap = effectiveReverseMap
                                )
                                AppStrings.pick(
                                    appLang,
                                    "✓ 已修改为「$cleanWord ($resolved)」并立即生效",
                                    "✓ Updated \"$cleanWord ($resolved)\" · Active now",
                                    "✓ 已修改為「$cleanWord ($resolved)」並立即生效"
                                )
                            } else {
                                val cmdParsed = if (managePersonalEn) {
                                    null
                                } else {
                                    rimeDataManager.tryUpsertDirectCommandFromPhraseInput(
                                        rawWord = cleanWord,
                                        rawCode = cleanCode,
                                        schemaId = targetSchemaId
                                    )
                                }
                                when (cmdParsed) {
                                    is DdcmdParseResult.Accepted -> {
                                        val cmd = cmdParsed.command
                                        AppStrings.pick(
                                            appLang,
                                            "✓ 已自动识别为直通模板「${cmd.label}」(${cmd.code})，立即生效（支持换行与首部空格）",
                                            "✓ Saved as direct template \"${cmd.label}\" (${cmd.code}) · Ready immediately",
                                            "✓ 已自動識別為直通模板「${cmd.label}」(${cmd.code})，立即生效（支援換行與首部空格）"
                                        )
                                    }
                                    is DdcmdParseResult.Rejected -> {
                                        throw IllegalArgumentException(cmdParsed.reason)
                                    }
                                    null -> {
                                        val effectiveTop = if (managePersonalEn) false else targetTopPinned
                                        val resolved = rimeDataManager.addPersonalPhraseSync(
                                            schemaId = targetSchemaId,
                                            word = cleanWord,
                                            code = cleanCode,
                                            isTopPinned = effectiveTop,
                                            fallbackReverseMap = effectiveReverseMap
                                        )
                                        AppStrings.pick(
                                            appLang,
                                            "✓ 已写入「$cleanWord ($resolved)」并立即生效",
                                            "✓ Saved \"$cleanWord ($resolved)\" · Active now",
                                            "✓ 已寫入「$cleanWord ($resolved)」並立即生效"
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val err = outcome.exceptionOrNull()
                    if (err != null) {
                        onFeedback(
                            false,
                            AppStrings.pick(appLang, "保存失败: ${err.message ?: "输入不合法"}", "Failed to save: ${err.message ?: "Invalid input"}", "儲存失敗: ${err.message ?: "輸入不合法"}")
                        )
                    } else {
                        selectedTab = if (managePersonalEn) 1 else if (targetTopPinned) 0 else 1
                        showAddPhraseDialog = false
                        editingPhraseEntry = null
                        reloadList()
                        onFeedback(true, outcome.getOrThrow())
                    }
                }
            }
        )
    }

    if (showBatchTsvDialog) {
        LocalizedBatchPhraseTsvDialog(
            context = context,
            rimeDataManager = rimeDataManager,
            schemaId = targetSchemaId,
            effectiveReverseMap = effectiveReverseMap,
            onDismiss = { showBatchTsvDialog = false },
            onImported = { summaryMsg ->
                reloadList()
                onFeedback(true, summaryMsg)
            }
        )
    }
}

@Composable
private fun LocalizedAddUserPhraseDialog(
    schemaId: String,
    initialIsTopPinned: Boolean,
    editingEntry: CustomUserPhraseFileEditor.UserPhraseEntry? = null,
    codeDeriver: (String) -> String?,
    onDismiss: () -> Unit,
    onConfirmAdd: (word: String, code: String, isTopPinned: Boolean) -> Unit
) {
    var wordInput by rememberSaveable(editingEntry?.word) { mutableStateOf(editingEntry?.word.orEmpty()) }
    var codeInput by rememberSaveable(editingEntry?.code) { mutableStateOf(editingEntry?.code.orEmpty()) }
    var codeManuallyEdited by rememberSaveable(editingEntry?.code) { mutableStateOf(editingEntry != null) }
    var targetTopPinned by rememberSaveable(editingEntry?.isTopPinned, initialIsTopPinned) {
        mutableStateOf(editingEntry?.isTopPinned ?: initialIsTopPinned)
    }

    val isPersonalEn = schemaId == "en_personal"
    val isXiaoheSchema = schemaId == "flypy"
    val isCmdExprInput = remember(wordInput) {
        val trimmed = wordInput.trim()
        editingEntry == null && !isPersonalEn && (
            DdcmdCompatibilityParser.isCmdExpression(trimmed) ||
                (trimmed.contains('\t') && trimmed.split('\t').any { DdcmdCompatibilityParser.isCmdExpression(it) })
            )
    }
    val derivedCode = remember(schemaId, wordInput, isCmdExprInput) {
        if (!isCmdExprInput) codeDeriver(wordInput) else null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (editingEntry != null) {
                    tr("编辑个人词条 ($schemaId)", "Edit Phrase ($schemaId)", "編輯個人詞條 ($schemaId)")
                } else {
                    tr("添加个人词条 ($schemaId)", "Add Phrase ($schemaId)", "新增個人詞條 ($schemaId)")
                }
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!isPersonalEn) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LocalizedCodetableSegmentTab(
                            title = tr("置顶词 (_top.txt)", "Pinned (_top)", "置頂詞 (_top.txt)"),
                            selected = targetTopPinned,
                            onClick = { targetTopPinned = true },
                            modifier = Modifier.weight(1f)
                        )
                        LocalizedCodetableSegmentTab(
                            title = tr("自造词 (_user.txt)", "User (_user)", "自造詞 (_user.txt)"),
                            selected = !targetTopPinned,
                            onClick = { targetTopPinned = false },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                OutlinedTextField(
                    value = wordInput,
                    onValueChange = { next ->
                        val tabParts = if (!isPersonalEn && next.contains('\t')) {
                            next.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
                        } else {
                            emptyList()
                        }
                        if (tabParts.size >= 2 && DdcmdCompatibilityParser.isCmdExpression(tabParts[0])) {
                            wordInput = tabParts[0]
                            codeInput = tabParts[1]
                            codeManuallyEdited = true
                        } else if (tabParts.size >= 2 && DdcmdCompatibilityParser.isCmdExpression(tabParts[1])) {
                            wordInput = tabParts[1]
                            codeInput = tabParts[0]
                            codeManuallyEdited = true
                        } else {
                            wordInput = next
                            if (!codeManuallyEdited && (isPersonalEn || !DdcmdCompatibilityParser.isCmdExpression(next))) {
                                val auto = codeDeriver(next)
                                if (auto != null) {
                                    codeInput = auto
                                } else if (next.trim().length < 2) {
                                    codeInput = ""
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = !isCmdExprInput,
                    maxLines = if (isCmdExprInput) 4 else 1,
                    shape = RoundedCornerShape(10.dp),
                    label = { Text(tr("词条 *", "Word / Phrase *", "詞條 *")) },
                    placeholder = {
                        Text(
                            if (isXiaoheSchema) {
                                tr("输入 2~4+ 汉字，如：双拼输入", "2–4+ Chinese chars, e.g. 双拼输入", "輸入 2~4+ 漢字，如：雙拼輸入")
                            } else {
                                tr("输入要添加的词条", "Enter word or phrase", "輸入要新增的詞條")
                            }
                        )
                    }
                )

                if (!isPersonalEn) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = codeInput,
                            onValueChange = {
                                codeInput = it
                                codeManuallyEdited = true
                            },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            shape = RoundedCornerShape(10.dp),
                            label = { Text(tr("编码 *", "Code *", "編碼 *")) },
                            placeholder = {
                                Text(
                                    if (isXiaoheSchema) {
                                        tr("如：uupb", "e.g. uupb", "如：uupb")
                                    } else {
                                        tr("输入当前方案对应的编码", "Enter code for this schema", "輸入目前方案對應的編碼")
                                    }
                                )
                            }
                        )
                        if (derivedCode != null) {
                            FilledTonalButton(
                                onClick = {
                                    codeInput = derivedCode
                                    codeManuallyEdited = false
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp)
                            ) {
                                Text(
                                    text = tr("自动算码", "Auto Code", "自動算碼"),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                if (isCmdExprInput) {
                    Text(
                        text = tr(
                            "检测到 \$cmd / \$ddcmd 直通模板：保存后将自动写入直通命令并立即生效，支持 \\r\\n 换行与首部空格",
                            "Detected \$cmd / \$ddcmd template: saves directly as an active direct command (supports \\r\\n newlines & leading spaces)",
                            "偵測到 \$cmd / \$ddcmd 直通模板：儲存後將自動寫入直通命令並立即生效，支援 \\r\\n 換行與首部空格"
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = TypeFreeEmerald,
                        fontWeight = FontWeight.SemiBold
                    )
                } else if (isXiaoheSchema) {
                    if (derivedCode != null) {
                        Text(
                            text = tr("按单字反查表推算小鹤 4 码：$derivedCode", "Derived Flypy 4-code: $derivedCode", "按單字反查表推算小鶴 4 碼：$derivedCode"),
                            style = MaterialTheme.typography.labelSmall,
                            color = TypeFreeEmerald,
                            fontWeight = FontWeight.SemiBold
                        )
                    } else if (wordInput.trim().isNotEmpty()) {
                        Text(
                            text = tr(
                                "输入 2~4+ 个纯汉字可自动推导小鹤 4 码，也可手动填写自定义编码",
                                "Enter 2+ Chinese chars to auto-derive Flypy 4-code, or type any custom code",
                                "輸入 2~4+ 個純漢字可自動推導小鶴 4 碼，也可手動填寫自訂編碼"
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = wordInput.isNotBlank() && (isPersonalEn || codeInput.isNotBlank() || derivedCode != null),
                onClick = {
                    val finalCode = if (isPersonalEn) {
                        wordInput.trim().lowercase()
                    } else {
                        codeInput.trim().ifEmpty { derivedCode.orEmpty() }
                    }
                    onConfirmAdd(wordInput.trim(), finalCode, targetTopPinned)
                }
            ) {
                Text(
                    if (editingEntry != null) {
                        tr("保存修改", "Save Changes", "儲存修改")
                    } else {
                        tr("写入词库", "Save Phrase", "寫入詞庫")
                    }
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("取消", "Cancel", "取消"))
            }
        }
    )
}

@Composable
private fun LocalizedBatchPhraseTsvDialog(
    context: Context,
    rimeDataManager: RimeDataManager,
    schemaId: String,
    effectiveReverseMap: Map<String, List<String>>,
    onDismiss: () -> Unit,
    onImported: (String) -> Unit
) {
    val appLang = LocalAppLanguage.current
    val scope = rememberCoroutineScope()
    val isPersonalEn = schemaId == "en_personal"
    var tsvBuffer by remember { mutableStateOf("") }
    var defaultTopPinned by rememberSaveable { mutableStateOf(false) }
    var isWorking by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    fun loadExport() {
        scope.launch {
            isWorking = true
            val exported = withContext(Dispatchers.IO) {
                runCatching { rimeDataManager.exportPersonalPhrasesTsvSync(schemaId) }.getOrDefault("")
            }
            tsvBuffer = exported
            isError = false
            statusMessage = if (exported.isBlank()) {
                AppStrings.pick(appLang, "当前词库为空，可直接在下方粘贴多行词条导入", "Lexicon is empty — paste multi-line entries below", "目前詞庫為空，可直接在下方貼上多行詞條匯入")
            } else {
                val count = exported.lineSequence().count { it.isNotBlank() && !it.trim().startsWith("#") }
                AppStrings.pick(appLang, "已加载当前词库共 $count 条记录", "Loaded $count entries", "已載入目前詞庫共 $count 條記錄")
            }
            isWorking = false
        }
    }

    LaunchedEffect(schemaId) {
        loadExport()
    }

    AlertDialog(
        onDismissRequest = { if (!isWorking) onDismiss() },
        title = {
            Text(tr("批量粘贴 / 导出 TSV ($schemaId)", "Batch TSV ($schemaId)", "批次貼上 / 匯出 TSV ($schemaId)"))
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (isPersonalEn) {
                        tr("每行一个 3~24 位纯英文单词，支持一键复制备份或粘贴批量导入。", "One 3–24 letter English word per line.", "每行一個 3~24 位純英文單詞，支援一鍵複製備份或貼上批次匯入。")
                    } else {
                        tr("支持「词条\t编码」「编码\t汉字词条」「词条 编码」或仅粘贴词条自动推码；支持 # [置顶词] / # [自造词] 分组。", "Supports 'word\\tcode', 'code\\tword', 'word code', or bare phrases with auto-derived codes.", "支援「詞條\t編碼」「編碼\t漢字詞條」「詞條 編碼」或僅貼上詞條自動推碼。")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (!isPersonalEn) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LocalizedCodetableSegmentTab(
                            title = tr("默认入自造词", "Default: User", "預設入自造詞"),
                            selected = !defaultTopPinned,
                            onClick = { defaultTopPinned = false },
                            modifier = Modifier.weight(1f)
                        )
                        LocalizedCodetableSegmentTab(
                            title = tr("默认入置顶词", "Default: Pinned", "預設入置頂詞"),
                            selected = defaultTopPinned,
                            onClick = { defaultTopPinned = true },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedButton(
                        onClick = { loadExport() },
                        enabled = !isWorking,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text(tr("读取词库", "Load TSV", "讀取詞庫"), style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("TypeFree Lexicon TSV", tsvBuffer))
                            isError = false
                            statusMessage = AppStrings.pick(appLang, "✓ 已复制到剪贴板", "✓ Copied to clipboard", "✓ 已複製到剪貼簿")
                        },
                        enabled = tsvBuffer.isNotBlank(),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text(tr("复制全部", "Copy All", "複製全部"), style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(
                        onClick = {
                            tsvBuffer = ""
                            statusMessage = null
                        },
                        enabled = tsvBuffer.isNotEmpty()
                    ) {
                        Text(tr("清空", "Clear", "清空"), style = MaterialTheme.typography.labelMedium)
                    }
                }

                OutlinedTextField(
                    value = tsvBuffer,
                    onValueChange = { tsvBuffer = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 240.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    placeholder = {
                        Text(
                            text = if (isPersonalEn) "WorkBuddy\nTypeFree" else "双拼输入\tuupb\n反重力\tfzli",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        )
                    }
                )

                if (!statusMessage.isNullOrBlank()) {
                    Text(
                        text = statusMessage.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isError) MaterialTheme.colorScheme.error else TypeFreeEmerald,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !isWorking && tsvBuffer.isNotBlank(),
                onClick = {
                    scope.launch {
                        isWorking = true
                        val outcome = withContext(Dispatchers.IO) {
                            runCatching {
                                rimeDataManager.importPersonalPhrasesTsvSync(
                                    schemaId = schemaId,
                                    rawText = tsvBuffer,
                                    defaultIsTopPinned = defaultTopPinned,
                                    fallbackReverseMap = effectiveReverseMap
                                )
                            }
                        }
                        isWorking = false
                        outcome.onSuccess { res ->
                            val msg = AppStrings.pick(
                                appLang,
                                "✓ 批量导入完成：新增 ${res.totalAdded} 条，跳过重复 ${res.skippedDuplicateCount} 条" +
                                    if (res.invalidLineCount > 0) "，忽略无效行 ${res.invalidLineCount} 条" else "",
                                "✓ Imported ${res.totalAdded} entries (${res.skippedDuplicateCount} duplicates skipped)",
                                "✓ 批次匯入完成：新增 ${res.totalAdded} 條，跳過重複 ${res.skippedDuplicateCount} 條"
                            )
                            isError = false
                            statusMessage = msg
                            onImported(msg)
                        }.onFailure { err ->
                            isError = true
                            statusMessage = err.message ?: "导入失败"
                        }
                    }
                }
            ) {
                Text(tr("执行导入", "Import", "執行匯入"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isWorking) {
                Text(tr("关闭", "Close", "關閉"))
            }
        }
    )
}

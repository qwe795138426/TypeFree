package com.typefree.ime.ui.screens

import android.content.Context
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.typefree.core.ime.enhancer.PinyinTypoCorrectionCatalog
import com.typefree.core.ime.profile.SchemaArchetype
import com.typefree.core.ime.profile.SchemaProfile
import com.typefree.ime.BuildConfig
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.CandidateFontScale
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.KeyboardHeightMode
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.data.SnippetMatcher
import com.typefree.ime.data.SpaceLongPressAction
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.i18n.LocalAppLanguage
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.KeyboardMetrics
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ui.AppDestinations
import com.typefree.ime.ui.components.AlignedOptionTile
import com.typefree.ime.ui.components.AlignedSelectionGrid
import com.typefree.ime.ui.components.ContinuousRoundedCornerShape
import com.typefree.ime.ui.components.MochiGroupedCard
import com.typefree.ime.ui.components.SmoothDisclosure
import com.typefree.ime.ui.components.SpringSegmentedControl
import com.typefree.ime.ui.components.tabContentMotion
import com.typefree.ime.ui.search.LocalSettingsSearchController
import com.typefree.ime.ui.search.SettingAnchorId
import com.typefree.ime.ui.search.SettingsExpandSectionIds
import com.typefree.ime.ui.search.SettingsSearchIconButton
import com.typefree.ime.ui.search.settingSearchAnchor
import com.typefree.ime.ui.theme.TypeFreeAmber
import com.typefree.ime.ui.theme.TypeFreeEmerald
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


enum class SchemeIsolationKind {
    XIAOHE_YINXING,
    CUSTOM_CODETABLE,
    PINYIN_OR_DOUBLE_PINYIN
}

fun resolveSchemeIsolationKind(
    inputScheme: InputScheme,
    archetype: SchemaArchetype,
    hasCustomSchema: Boolean = false
): SchemeIsolationKind {
    return when (inputScheme) {
        InputScheme.FLYPY_TABLE -> SchemeIsolationKind.XIAOHE_YINXING
        InputScheme.RIME_CUSTOM -> {
            if (archetype == SchemaArchetype.SENTENCE_PINYIN && !hasCustomSchema) {
                SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN
            } else if (archetype == SchemaArchetype.SENTENCE_PINYIN) {
                SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN
            } else {
                SchemeIsolationKind.CUSTOM_CODETABLE
            }
        }
        InputScheme.RIME_PINYIN,
        InputScheme.RIME_T9_PINYIN,
        InputScheme.RIME_DOUBLE_PINYIN_FLYPY -> SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN
    }
}

internal fun formatCustomSchemaChipLabel(
    schemaId: String,
    rawDisplayName: String,
    lang: AppLang
): String {
    return when (schemaId) {
        "flypy" -> AppStrings.pick(
            lang,
            rawDisplayName.ifBlank { "小鹤音形" },
            "Flypy (小鹤音形)",
            "小鶴音形"
        )
        "wubi86" -> AppStrings.pick(
            lang,
            rawDisplayName.ifBlank { "五笔 86" },
            "Wubi 86",
            "五筆 86"
        )
        "tiger" -> AppStrings.pick(
            lang,
            rawDisplayName.ifBlank { "虎码官方单字" },
            "Tiger Code",
            "虎碼官方單字"
        )
        "tigress" -> AppStrings.pick(
            lang,
            rawDisplayName.ifBlank { "虎码官方字词" },
            "Tiger Phrases",
            "虎碼官方字詞"
        )
        "xkjd6" -> AppStrings.pick(
            lang,
            rawDisplayName.ifBlank { "星空键道 6" },
            "XKJD 6",
            "星空鍵道 6"
        )
        else -> rawDisplayName
    }
}

private fun formatCustomSchemaBadgeLabel(
    schemaId: String,
    rawName: String?,
    lang: AppLang
): String {
    val clean = rawName?.trim().orEmpty()
    return when {
        schemaId == "flypy" || clean.contains("小鹤音形") ->
            AppStrings.pick(lang, "小鹤音形", "Flypy · 小鹤音形", "小鶴音形")
        schemaId == "wubi86" || clean == "五笔 86" ->
            AppStrings.pick(lang, clean.ifBlank { "五笔 86" }, "Wubi 86", "五筆 86")
        schemaId == "tiger" || clean.contains("虎码官方单字") ->
            AppStrings.pick(lang, clean.ifBlank { "虎码官方单字" }, "Tiger Code", "虎碼官方單字")
        schemaId == "tigress" || clean.contains("虎码官方字词") ->
            AppStrings.pick(lang, clean.ifBlank { "虎码官方字词" }, "Tiger Phrases", "虎碼官方字詞")
        schemaId == "xkjd6" || clean.contains("星空键道") ->
            AppStrings.pick(lang, clean.ifBlank { "星空键道 6" }, "XKJD 6", "星空鍵道 6")
        clean.isNotBlank() -> clean
        else -> AppStrings.pick(lang, "自定义方案", "Custom Rime", "自訂方案")
    }
}

internal object KeyboardStudioV391Helper {
    val BOTTOM_LIFT_STEP_OPTIONS_DP: List<Int> = listOf(0, 12, 24, 36, 48, 56)

    fun applyKeyHeightLevel(current: AppSettings, level: Int): AppSettings {
        val clampedLevel = level.coerceIn(KeyboardMetrics.MIN_LEVEL, KeyboardMetrics.MAX_LEVEL)
        val preservedLiftDp = current.resolvedBottomLiftDp()
        val syncedLegacyLiftLevel = (preservedLiftDp / 8).coerceIn(
            KeyboardMetrics.MIN_LIFT_LEVEL,
            KeyboardMetrics.MAX_LIFT_LEVEL
        )
        return current.copy(
            keyboardHeightLevel = clampedLevel,
            keyboardHeightScale = -1f,
            keyboardHeightMode = if (clampedLevel == KeyboardMetrics.DEFAULT_LEVEL) {
                KeyboardHeightMode.LIFT
            } else {
                KeyboardHeightMode.STRETCH
            },
            keyboardBottomLiftDp = preservedLiftDp,
            keyboardLiftLevel = syncedLegacyLiftLevel
        )
    }

    fun applyBottomLiftDp(current: AppSettings, bottomLiftDp: Int): AppSettings {
        val clampedDp = bottomLiftDp.coerceIn(
            KeyboardMetrics.MIN_BOTTOM_LIFT_DP,
            KeyboardMetrics.MAX_BOTTOM_LIFT_DP
        )
        val syncedLegacyLiftLevel = (clampedDp / 8).coerceIn(
            KeyboardMetrics.MIN_LIFT_LEVEL,
            KeyboardMetrics.MAX_LIFT_LEVEL
        )
        return current.copy(
            keyboardBottomLiftDp = clampedDp,
            keyboardLiftLevel = syncedLegacyLiftLevel,
            keyboardHeightMode = if (current.keyboardHeightLevel == KeyboardMetrics.DEFAULT_LEVEL) {
                KeyboardHeightMode.LIFT
            } else {
                KeyboardHeightMode.STRETCH
            }
        )
    }

    fun resetHeightAndBottomLift(current: AppSettings): AppSettings {
        return current.copy(
            keyboardHeightLevel = KeyboardMetrics.DEFAULT_LEVEL,
            keyboardHeightScale = -1f,
            keyboardHeightMode = KeyboardHeightMode.LIFT,
            keyboardLiftLevel = KeyboardMetrics.DEFAULT_LIFT_LEVEL,
            keyboardBottomLiftDp = KeyboardMetrics.DEFAULT_BOTTOM_LIFT_DP
        )
    }

    fun isHeightOrBottomLiftCustomized(settings: AppSettings): Boolean {
        return kotlin.math.abs(settings.resolvedHeightScale() - KeyboardMetrics.DEFAULT_HEIGHT_SCALE) > 0.005f ||
            settings.resolvedBottomLiftDp() != KeyboardMetrics.DEFAULT_BOTTOM_LIFT_DP
    }

    fun keyHeightOptionLabel(level: Int, lang: AppLang): String {
        return when (level.coerceIn(KeyboardMetrics.MIN_LEVEL, KeyboardMetrics.MAX_LEVEL)) {
            -2 -> AppStrings.pick(lang, "紧凑 88%", "Compact 88%", "緊湊 88%")
            -1 -> AppStrings.pick(lang, "偏低 94%", "Low 94%", "偏低 94%")
            0 -> AppStrings.pick(lang, "标准 100%", "Standard 100%", "標準 100%")
            1 -> AppStrings.pick(lang, "偏高 108%", "Tall 108%", "偏高 108%")
            2 -> AppStrings.pick(lang, "舒适 114%", "Comfort 114%", "舒適 114%")
            else -> AppStrings.pick(lang, "标准 100%", "Standard 100%", "標準 100%")
        }
    }

    fun bottomLiftOptionLabel(dp: Int): String =
        "${dp.coerceIn(KeyboardMetrics.MIN_BOTTOM_LIFT_DP, KeyboardMetrics.MAX_BOTTOM_LIFT_DP)}dp"

    fun candidateFontScaleOptionLabel(scale: CandidateFontScale, lang: AppLang): String {
        return when (scale) {
            CandidateFontScale.STANDARD -> AppStrings.pick(lang, "标准 (18sp)", "Standard (18sp)", "標準 (18sp)")
            CandidateFontScale.LARGE -> AppStrings.pick(lang, "偏大 (20sp)", "Large (20sp)", "偏大 (20sp)")
            CandidateFontScale.EXTRA_LARGE -> AppStrings.pick(lang, "超大 (22sp)", "Extra Large (22sp)", "超大 (22sp)")
        }
    }

    fun spaceLongPressOptionLabel(action: SpaceLongPressAction, lang: AppLang): String {
        return when (action) {
            SpaceLongPressAction.VOICE_HOLD -> AppStrings.pick(
                lang,
                "按住说话（松手上屏）",
                "Hold to Speak",
                "按住說話（放開上屏）"
            )
            SpaceLongPressAction.TOGGLE_LANGUAGE -> AppStrings.pick(
                lang,
                "切换中英文",
                "Switch Language",
                "切換中英文"
            )
        }
    }

    fun fiveKeyBottomRowSubtitle(spaceLongPressAction: SpaceLongPressAction, lang: AppLang): String {
        return when (spaceLongPressAction) {
            SpaceLongPressAction.VOICE_HOLD -> AppStrings.pick(
                lang,
                "开启后隐藏独立「中/EN」键，底排变为「123 · ，次选 · 空格 · 。三选 · 回车」；可通过上滑空格键 ↑ 切换中英文",
                "Hides the standalone '中/EN' key ('123 · , 2nd · Space · . 3rd · Enter'); swipe up ↑ on Space to switch Chinese/English",
                "開啟後隱藏獨立「中/EN」鍵，底排變為「123 · ，次選 · 空白鍵 · 。三選 · 換行」；可透過上滑空白鍵 ↑ 切換中英文"
            )
            SpaceLongPressAction.TOGGLE_LANGUAGE -> AppStrings.pick(
                lang,
                "开启后隐藏独立「中/EN」键，底排变为「123 · ，次选 · 空格 · 。三选 · 回车」；可通过上滑空格键 ↑ 或长按空格键切换中英文",
                "Hides the standalone '中/EN' key ('123 · , 2nd · Space · . 3rd · Enter'); swipe up ↑ on Space or hold Space to switch Chinese/English",
                "開啟後隱藏獨立「中/EN」鍵，底排變為「123 · ，次選 · 空白鍵 · 。三選 · 換行」；可透過上滑空白鍵 ↑ 或長按空白鍵切換中英文"
            )
        }
    }

    fun formatLiveHeightSummary(metrics: KeyboardMetrics, lang: AppLang): String {
        val totalDp = metrics.frameHeight.value.toInt()
        val chromeDp = metrics.fixedChromeDp
        val keyAreaDp = metrics.keyAreaHeight.value.toInt()
        val liftDp = metrics.liftHeight.value.toInt()
        return AppStrings.pick(
            lang,
            "实时总高度 ${totalDp}dp（顶栏 ${chromeDp}dp + 按键区 ${keyAreaDp}dp + 底部垫高 ${liftDp}dp）",
            "Total Height ${totalDp}dp (Top Bar ${chromeDp}dp + Keys ${keyAreaDp}dp + Bottom Lift ${liftDp}dp)",
            "即時總高度 ${totalDp}dp（頂欄 ${chromeDp}dp + 按鍵區 ${keyAreaDp}dp + 底部墊高 ${liftDp}dp）"
        )
    }
}

@Composable
fun KeyboardStudioScreen(
    repository: AppRepository,
    initialSubTab: Int = AppDestinations.SUBTAB_KB_SCHEME,
    onSubTabChanged: ((Int) -> Unit)? = null
) {
    val appLang = LocalAppLanguage.current
    val scope = rememberCoroutineScope()
    val settings by repository.settings.collectAsState()
    val rimeDataManager = remember { TypeFreeApp.instance.rimeDataManager }
    val rimeDeployState by rimeDataManager.deploymentState.collectAsState()
    val metadataVersion by rimeDataManager.metadataVersion.collectAsState()

    val hasCustomImported = remember(rimeDeployState, metadataVersion) {
        rimeDataManager.hasCustomSchemaImported()
    }
    val installedCustomSchemas = remember(rimeDeployState, metadataVersion) {
        rimeDataManager.listInstalledCustomSchemas()
    }
    val activeCustomSchemaId = remember(rimeDeployState, metadataVersion) {
        rimeDataManager.resolveCustomSchemaId()
    }
    val customSchemaName = remember(rimeDeployState, metadataVersion) {
        rimeDataManager.readCustomSchemaName()
    }
    val activeProfile = remember(rimeDeployState, settings.inputScheme, metadataVersion) {
        rimeDataManager.activeSchemaProfile
    }

    val effectiveArchetype = remember(settings.inputScheme, activeProfile, hasCustomImported) {
        when (settings.inputScheme) {
            InputScheme.FLYPY_TABLE -> SchemaArchetype.FIXED_YINXING
            InputScheme.RIME_PINYIN,
            InputScheme.RIME_T9_PINYIN,
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY -> SchemaArchetype.SENTENCE_PINYIN
            InputScheme.RIME_CUSTOM -> {
                if (activeProfile.schemaId != "rime_ice" &&
                    activeProfile.schemaId != "t9" &&
                    activeProfile.schemaId !in com.typefree.ime.data.DoublePinyinLayout.ALL_SCHEMA_IDS
                ) {
                    activeProfile.archetype
                } else if (hasCustomImported) {
                    SchemaArchetype.FIXED_SHAPECODE
                } else {
                    SchemaArchetype.FIXED_SHAPECODE
                }
            }
        }
    }

    val isolationKind = remember(settings.inputScheme, effectiveArchetype, hasCustomImported) {
        resolveSchemeIsolationKind(
            inputScheme = settings.inputScheme,
            archetype = effectiveArchetype,
            hasCustomSchema = hasCustomImported
        )
    }

    var activeSubTab by rememberSaveable {
        mutableIntStateOf(
            initialSubTab.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        )
    }
    var gestureInitialModeTab by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(initialSubTab) {
        val coerced = initialSubTab.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        if (activeSubTab != coerced) activeSubTab = coerced
    }
    LaunchedEffect(Unit) {
        rimeDataManager.syncDeploymentStateIfOperational()
        if (!rimeDataManager.isReady) {
            TypeFreeApp.instance.ensureRimeDeployed()
        }
    }

    fun selectSubTab(idx: Int) {
        val coerced = idx.coerceIn(AppDestinations.SUBTAB_KB_SCHEME, AppDestinations.SUBTAB_KB_DICT)
        if (coerced != AppDestinations.SUBTAB_KB_GESTURE) {
            gestureInitialModeTab = 0
        }
        activeSubTab = coerced
        onSubTabChanged?.invoke(coerced)
    }

    val schemeDisplayBadge = remember(
        settings.inputScheme,
        settings.doublePinyinLayout,
        customSchemaName,
        activeProfile,
        activeCustomSchemaId,
        appLang,
        settings.lastQwertyIsChinese,
        settings.flypyEnabled,
        activeSubTab
    ) {
        val activeChineseLabel = when (settings.inputScheme) {
            InputScheme.RIME_CUSTOM -> formatCustomSchemaBadgeLabel(
                schemaId = activeCustomSchemaId,
                rawName = customSchemaName?.takeIf { it.isNotBlank() }
                    ?: activeProfile.displayName.takeIf { it.isNotBlank() },
                lang = appLang
            )
            else -> AppStrings.inputSchemeLabel(settings.inputScheme, appLang, settings.doublePinyinLayout)
        }
        if (!settings.lastQwertyIsChinese) {
            if (activeSubTab == AppDestinations.SUBTAB_KB_DICT) {
                "$activeChineseLabel · ${AppStrings.pick(appLang, "英文态", "EN", "英文態")}"
            } else {
                AppStrings.pick(appLang, "英文键盘", "English QWERTY", "英文鍵盤")
            }
        } else {
            activeChineseLabel
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Pinned Header + 3-Segment Switcher
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = tr("键盘", "Keyboard", "鍵盤"),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold
                )
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = schemeDisplayBadge,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    SettingsSearchIconButton()
                }
            }

            SpringSegmentedControl(
                options = listOf(
                    tr("方案", "Schemes", "方案"),
                    tr("按键", "Keys", "按鍵"),
                    tr("词库", "Dicts", "詞庫")
                ),
                selectedIndex = activeSubTab,
                onSelect = { idx ->
                    gestureInitialModeTab = 0
                    selectSubTab(idx)
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .tabContentMotion(activeSubTab)
        ) {
            when (activeSubTab) {
                AppDestinations.SUBTAB_KB_SCHEME -> {
                    KeyboardSchemeAndLayoutPane(
                        repository = repository,
                        settings = settings,
                        isolationKind = isolationKind,
                        hasCustomImported = hasCustomImported,
                        customSchemaName = customSchemaName,
                        installedCustomSchemas = installedCustomSchemas,
                        activeCustomSchemaId = activeCustomSchemaId,
                        activeProfile = activeProfile,
                        onToggleEnglishQwerty = {
                            repository.updateSettings { it.copy(lastQwertyIsChinese = !it.lastQwertyIsChinese) }
                        },
                        onSwitchScheme = { nextScheme ->
                            repository.updateSettings {
                                it.copy(
                                    inputScheme = nextScheme,
                                    lastQwertyIsChinese = true
                                )
                            }
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    if (rimeDataManager.isSchemeHandledByEnhancedEngine(nextScheme)) {
                                        rimeDataManager.activateEnhancedSchemeSync(nextScheme)
                                    }
                                    TypeFreeApp.instance.rimeInputEngine.setInputScheme(nextScheme, settings.doublePinyinLayout)
                                }
                            }
                        },
                        onSelectCustomSchema = { targetSchemaId ->
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    rimeDataManager.selectCustomSchemaSync(targetSchemaId)
                                    TypeFreeApp.instance.rimeInputEngine.setInputScheme(InputScheme.RIME_CUSTOM)
                                }
                            }
                            repository.updateSettings {
                                it.copy(
                                    inputScheme = InputScheme.RIME_CUSTOM,
                                    lastQwertyIsChinese = true
                                )
                            }
                        },
                        onGoToDictTab = { selectSubTab(AppDestinations.SUBTAB_KB_DICT) },
                        onEditKeys = { t9 ->
                            gestureInitialModeTab = if (t9) 1 else 0
                            selectSubTab(AppDestinations.SUBTAB_KB_GESTURE)
                        }
                    )
                }

                AppDestinations.SUBTAB_KB_GESTURE -> {
                    KeyboardGestureAndSnippetsPane(
                        repository = repository,
                        settings = settings,
                        activeSchemaId = activeProfile.schemaId.ifBlank { "flypy" },
                        initialModeTab = gestureInitialModeTab
                    )
                }

                AppDestinations.SUBTAB_KB_DICT -> {
                    KeyboardDictionaryPane(
                        repository = repository,
                        settings = settings,
                        isolationKind = isolationKind,
                        activeProfile = activeProfile,
                        rimeDeployState = rimeDeployState,
                        onGoToQuickSymbols = {
                            gestureInitialModeTab = 2
                            selectSubTab(AppDestinations.SUBTAB_KB_GESTURE)
                        }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyboardSchemeAndLayoutPane(
    repository: AppRepository,
    settings: AppSettings,
    isolationKind: SchemeIsolationKind,
    hasCustomImported: Boolean,
    customSchemaName: String?,
    installedCustomSchemas: List<RimeDataManager.InstalledCustomSchema>,
    activeCustomSchemaId: String,
    activeProfile: SchemaProfile,
    onToggleEnglishQwerty: () -> Unit,
    onSwitchScheme: (InputScheme) -> Unit,
    onSelectCustomSchema: (String) -> Unit,
    onGoToDictTab: () -> Unit,
    onEditKeys: (Boolean) -> Unit
) {
    val appLang = LocalAppLanguage.current
    val dpScope = rememberCoroutineScope()
    var showCheatSheetDialog by remember { mutableStateOf(false) }
    var showDoublePinyinSheet by remember { mutableStateOf(false) }
    var showCodetableSchemaSheet by remember { mutableStateOf(false) }
    var showPinyinTypoRulesSheet by remember { mutableStateOf(false) }
    val isEnglishQwertyActive = !settings.lastQwertyIsChinese

    // 模糊音与全拼纠错共享防抖状态
    var draftFuzzyCfg by remember { mutableStateOf(settings.fuzzyPinyinConfig) }
    var lastPersistedFuzzyCfg by remember { mutableStateOf(settings.fuzzyPinyinConfig) }
    var lastDeployedFuzzyCfg by remember { mutableStateOf(settings.fuzzyPinyinConfig) }
    var draftTypoCorrection by remember { mutableStateOf(settings.pinyinTypoCorrectionEnabled) }
    var lastPersistedTypoCorrection by remember { mutableStateOf(settings.pinyinTypoCorrectionEnabled) }
    var lastDeployedTypoCorrection by remember { mutableStateOf(settings.pinyinTypoCorrectionEnabled) }
    val settingsTypoDisabledRuleIds = settings.safePinyinTypoDisabledRuleIds()
    var draftTypoDisabledRuleIds by remember { mutableStateOf(settingsTypoDisabledRuleIds) }
    var lastPersistedTypoDisabledRuleIds by remember { mutableStateOf(settingsTypoDisabledRuleIds) }
    var lastDeployedTypoDisabledRuleIds by remember { mutableStateOf(settingsTypoDisabledRuleIds) }
    val fuzzyCfg = draftFuzzyCfg

    LaunchedEffect(
        settings.fuzzyPinyinConfig,
        settings.pinyinTypoCorrectionEnabled,
        settingsTypoDisabledRuleIds
    ) {
        if (settings.fuzzyPinyinConfig != lastPersistedFuzzyCfg) {
            draftFuzzyCfg = settings.fuzzyPinyinConfig
            lastPersistedFuzzyCfg = settings.fuzzyPinyinConfig
        }
        if (settings.pinyinTypoCorrectionEnabled != lastPersistedTypoCorrection) {
            draftTypoCorrection = settings.pinyinTypoCorrectionEnabled
            lastPersistedTypoCorrection = settings.pinyinTypoCorrectionEnabled
        }
        if (settingsTypoDisabledRuleIds != lastPersistedTypoDisabledRuleIds) {
            draftTypoDisabledRuleIds = settingsTypoDisabledRuleIds
            lastPersistedTypoDisabledRuleIds = settingsTypoDisabledRuleIds
        }
    }

    LaunchedEffect(draftFuzzyCfg, draftTypoCorrection, draftTypoDisabledRuleIds) {
        if (draftFuzzyCfg != lastPersistedFuzzyCfg ||
            draftTypoCorrection != lastPersistedTypoCorrection ||
            draftTypoDisabledRuleIds != lastPersistedTypoDisabledRuleIds
        ) {
            kotlinx.coroutines.delay(250L)
            val toSave = draftFuzzyCfg
            val toSaveTypo = draftTypoCorrection
            val toSaveDisabled = PinyinTypoCorrectionCatalog.normalizeRuleIds(draftTypoDisabledRuleIds)
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                repository.updateSettings {
                    it.copy(
                        fuzzyPinyinConfig = toSave,
                        pinyinTypoCorrectionEnabled = toSaveTypo,
                        pinyinTypoDisabledRuleIds = toSaveDisabled.takeIf { ids -> ids.isNotEmpty() }
                    )
                }
            }
            lastPersistedFuzzyCfg = toSave
            lastPersistedTypoCorrection = toSaveTypo
            lastPersistedTypoDisabledRuleIds = toSaveDisabled
        }
        if (draftFuzzyCfg != lastDeployedFuzzyCfg ||
            draftTypoCorrection != lastDeployedTypoCorrection ||
            draftTypoDisabledRuleIds != lastDeployedTypoDisabledRuleIds
        ) {
            kotlinx.coroutines.delay(1500L)
            val toDeploy = draftFuzzyCfg
            val toDeployTypo = draftTypoCorrection
            val toDeployDisabled = PinyinTypoCorrectionCatalog.normalizeRuleIds(draftTypoDisabledRuleIds)
            lastDeployedFuzzyCfg = toDeploy
            lastDeployedTypoCorrection = toDeployTypo
            lastDeployedTypoDisabledRuleIds = toDeployDisabled
            TypeFreeApp.instance.scheduleFuzzyPinyinRebuild(toDeploy, toDeployTypo, toDeployDisabled)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val finalCfg = draftFuzzyCfg
            val finalTypo = draftTypoCorrection
            val finalDisabled = PinyinTypoCorrectionCatalog.normalizeRuleIds(draftTypoDisabledRuleIds)
            if (finalCfg != lastPersistedFuzzyCfg ||
                finalTypo != lastPersistedTypoCorrection ||
                finalDisabled != lastPersistedTypoDisabledRuleIds
            ) {
                repository.updateSettings {
                    it.copy(
                        fuzzyPinyinConfig = finalCfg,
                        pinyinTypoCorrectionEnabled = finalTypo,
                        pinyinTypoDisabledRuleIds = finalDisabled.takeIf { ids -> ids.isNotEmpty() }
                    )
                }
            }
            if (finalCfg != lastDeployedFuzzyCfg ||
                finalTypo != lastDeployedTypoCorrection ||
                finalDisabled != lastDeployedTypoDisabledRuleIds
            ) {
                TypeFreeApp.instance.scheduleFuzzyPinyinRebuild(finalCfg, finalTypo, finalDisabled)
            }
        }
    }

    fun applyNextFuzzyConfig(nextCfg: com.typefree.ime.data.FuzzyPinyinConfig) {
        draftFuzzyCfg = nextCfg
    }

    val hideBuiltinFlypyTable = !BuildConfig.USE_PRIVATE_DICT &&
        (installedCustomSchemas.any { it.schemaId == "flypy" } || settings.inputScheme != InputScheme.FLYPY_TABLE)
    val dpShort = AppStrings.doublePinyinLayoutShortLabel(settings.doublePinyinLayout, appLang)
    val isPinyinSelected = !isEnglishQwertyActive && settings.inputScheme == InputScheme.RIME_PINYIN
    val isT9Selected = !isEnglishQwertyActive && settings.inputScheme == InputScheme.RIME_T9_PINYIN
    val isDoublePinyinSelected = !isEnglishQwertyActive && settings.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY
    val isCodetableSelected = !isEnglishQwertyActive &&
        (settings.inputScheme == InputScheme.FLYPY_TABLE || settings.inputScheme == InputScheme.RIME_CUSTOM)
    val jumpScope = rememberCoroutineScope()
    val sizeTarget = remember { BringIntoViewRequester() }
    val habitsTarget = remember { BringIntoViewRequester() }
    val cloudTarget = remember { BringIntoViewRequester() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            listOf(
                tr("外观布局", "Layout", "外觀配置") to sizeTarget,
                tr("输入习惯", "Typing", "輸入習慣") to habitsTarget,
                tr("云候选", "Cloud", "雲候選") to cloudTarget
            ).forEach { (label, target) ->
                TextButton(onClick = { jumpScope.launch { target.bringIntoView() } }, contentPadding = PaddingValues(4.dp)) {
                    Text(label, maxLines = 1)
                }
            }

        }
        // 卡片 1：打字方案（2×2 单选网格 + 纯英文切换胶囊 + 手势速查）
        MochiGroupedCard(
            modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_INPUT_SCHEME, cornerRadius = 20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = tr("打字方案", "Typing Scheme", "打字方案"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        modifier = Modifier
                            .height(30.dp)
                            .clip(MaterialTheme.shapes.small)
                            .clickable(onClick = onToggleEnglishQwerty),
                        shape = MaterialTheme.shapes.small,
                        color = if (isEnglishQwertyActive) {
                            TypeFreeEmerald
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                        },
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isEnglishQwertyActive) {
                                TypeFreeEmerald
                            } else {
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.32f)
                            }
                        )
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tr("纯英文", "EN Only", "純英文"),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isEnglishQwertyActive) FontWeight.Bold else FontWeight.Medium,
                                color = if (isEnglishQwertyActive) {
                                    Color.White
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    Surface(
                        modifier = Modifier
                            .height(30.dp)
                            .clip(MaterialTheme.shapes.small)
                            .clickable { showCheatSheetDialog = true },
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                        border = BorderStroke(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.32f)
                        )
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tr("手势速查", "Cheat Sheet", "手勢速查"),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            // 2×2 核心中文方案单选网格
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SchemeGridOptionTile(
                        title = tr("全拼输入", "Full Pinyin", "全拼輸入"),
                        subtitle = tr("26 键雾凇整句", "26-key Rime-Ice", "26 鍵霧凇整句"),
                        selected = isPinyinSelected,
                        onClick = { onSwitchScheme(InputScheme.RIME_PINYIN) },
                        modifier = Modifier.weight(1f)
                    )
                    SchemeGridOptionTile(
                        title = tr("九键拼音", "9-Key T9", "九鍵拼音"),
                        subtitle = tr("单手 T9 滑窗整句", "One-hand T9", "單手 T9 滑窗整句"),
                        selected = isT9Selected,
                        onClick = { onSwitchScheme(InputScheme.RIME_T9_PINYIN) },
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SchemeGridOptionTile(
                        title = tr("双拼输入", "Shuangpin", "雙拼輸入"),
                        subtitle = if (isDoublePinyinSelected) {
                            tr("当前：$dpShort · 6 种键位", "Active: $dpShort · 6 layouts", "目前：$dpShort · 6 種鍵位")
                        } else {
                            tr("6 种主流双拼键位", "6 Shuangpin layouts", "6 種主流雙拼鍵位")
                        },
                        selected = isDoublePinyinSelected,
                        onClick = { onSwitchScheme(InputScheme.RIME_DOUBLE_PINYIN_FLYPY) },
                        modifier = Modifier.weight(1f)
                    )
                    SchemeGridOptionTile(
                        title = tr("形码 · 音形", "Shape · Flypy", "形碼 · 音形"),
                        subtitle = tr("小鹤音形与开源码表", "Flypy & open tables", "小鶴音形與開源碼表"),
                        selected = isCodetableSelected,
                        onClick = {
                            val preferredCustomId = installedCustomSchemas
                                .firstOrNull { it.schemaId == activeCustomSchemaId }
                                ?.schemaId
                                ?: installedCustomSchemas.firstOrNull()?.schemaId
                            when {
                                settings.inputScheme == InputScheme.FLYPY_TABLE && !hideBuiltinFlypyTable ->
                                    onSwitchScheme(InputScheme.FLYPY_TABLE)
                                preferredCustomId != null ->
                                    onSelectCustomSchema(preferredCustomId)
                                !hideBuiltinFlypyTable ->
                                    onSwitchScheme(InputScheme.FLYPY_TABLE)
                                else ->
                                    onSwitchScheme(InputScheme.RIME_CUSTOM)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (isEnglishQwertyActive) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ContinuousRoundedCornerShape(12.dp),
                    color = TypeFreeEmerald.copy(alpha = 0.10f),
                    border = BorderStroke(1.dp, TypeFreeEmerald.copy(alpha = 0.32f))
                ) {
                    Text(
                        text = tr(
                            "当前处于纯英文输入模式 · 点击上方任意中文方案可切回中文",
                            "Pure English mode active · Tap any Chinese scheme above to switch back",
                            "目前處於純英文輸入模式 · 點擊上方任意中文方案可切回中文"
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            } else if (isDoublePinyinSelected) {
                val activeDpLabel = AppStrings.doublePinyinLayoutLabel(settings.doublePinyinLayout, appLang).let { base ->
                    if (settings.doublePinyinLayout.usesSemicolonKey) "$base (;)" else base
                }
                SubSchemeSummaryRow(
                    eyebrow = tr("当前双拼键位方案", "Shuangpin Layout", "目前雙拼鍵位方案"),
                    activeTitle = activeDpLabel,
                    subtitle = if (settings.doublePinyinLayout.usesSemicolonKey) {
                        tr("自动补 L 右侧「;」键（27 键）", "Auto ';' key on Row 2 (27-key)", "自動補 L 右側「;」鍵（27 鍵）")
                    } else {
                        tr("标准 26 键 · 共用雾凇词库", "Standard 26-key · Shared lexicon", "標準 26 鍵 · 共用霧凇詞庫")
                    },
                    subtitleHighlight = settings.doublePinyinLayout.usesSemicolonKey,
                    actionLabel = tr("切换 ›", "Switch ›", "切換 ›"),
                    onClick = { showDoublePinyinSheet = true }
                )
            } else if (isCodetableSelected) {
                if (hideBuiltinFlypyTable && installedCustomSchemas.isEmpty() && !hasCustomImported) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = ContinuousRoundedCornerShape(12.dp),
                        color = TypeFreeAmber.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, TypeFreeAmber.copy(alpha = 0.4f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = tr(
                                    "尚未安装五笔 / 虎码等码表方案包",
                                    "No Wubi / Tiger / custom Rime schema installed",
                                    "尚未安裝五筆 / 虎碼等碼表方案包"
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = onGoToDictTab,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(tr("去词库安装 ›", "Install ›", "去詞庫安裝 ›"), fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                } else {
                    val activeCodetableLabel = when {
                        settings.inputScheme == InputScheme.FLYPY_TABLE && !hideBuiltinFlypyTable ->
                            tr("小鹤音形", "Flypy 4-Code", "小鶴音形")
                        else -> {
                            val activeItem = installedCustomSchemas.firstOrNull {
                                (settings.inputScheme == InputScheme.RIME_CUSTOM &&
                                    activeCustomSchemaId == it.schemaId) ||
                                    (it.schemaId == "flypy" && settings.inputScheme == InputScheme.FLYPY_TABLE)
                            }
                            if (activeItem != null) {
                                formatCustomSchemaChipLabel(
                                    schemaId = activeItem.schemaId,
                                    rawDisplayName = activeItem.displayName,
                                    lang = appLang
                                )
                            } else {
                                formatCustomSchemaBadgeLabel(
                                    schemaId = activeCustomSchemaId,
                                    rawName = customSchemaName,
                                    lang = appLang
                                )
                            }
                        }
                    }
                    val totalCodetableCount = (if (!hideBuiltinFlypyTable) 1 else 0) + installedCustomSchemas.size
                    SubSchemeSummaryRow(
                        eyebrow = tr("当前形码 / 音形方案", "Shape / Flypy Schema", "目前形碼 / 音形方案"),
                        activeTitle = activeCodetableLabel,
                        subtitle = tr(
                            "共 $totalCodetableCount 个可用方案 · 点击切换或前往词库扩展",
                            "$totalCodetableCount schema(s) available · Tap to switch or install more",
                            "共 $totalCodetableCount 個可用方案 · 點擊切換或前往詞庫擴充"
                        ),
                        subtitleHighlight = false,
                        actionLabel = tr("切换 ›", "Switch ›", "切換 ›"),
                        onClick = { showCodetableSchemaSheet = true }
                    )
                }
            }
        }

        val cardLang = LocalAppLanguage.current
        val searchController = LocalSettingsSearchController.current
        var advancedTuningExpanded by rememberSaveable { mutableStateOf(false) }
        var keyDetailsExpanded by rememberSaveable { mutableStateOf(false) }
        var assistanceExpanded by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(searchController?.expandRequestToken) {
            if (searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_ADVANCED_TUNING) == true) {
                advancedTuningExpanded = true
            } else if (searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_KEY_DETAILS) == true) {
                keyDetailsExpanded = true
            } else if (searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_ASSISTANCE) == true) {
                assistanceExpanded = true
            }
        }

        val currentKeyHeightLevel = settings.keyboardHeightLevel.coerceIn(
            KeyboardMetrics.MIN_LEVEL,
            KeyboardMetrics.MAX_LEVEL
        )
        val effectiveBottomLiftDp = settings.resolvedBottomLiftDp()
        val livePortraitMetrics = remember(settings) {
            KeyboardMetrics.fromSettings(settings, isLandscape = false)
        }
        val isHeightOrLiftCustomized = KeyboardStudioV391Helper.isHeightOrBottomLiftCustomized(settings)

        // 卡片 2：尺寸与候选字号
        MochiGroupedCard(modifier = Modifier.bringIntoViewRequester(sizeTarget)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = tr("尺寸与候选字号", "Size & Candidate Font", "尺寸與候選字號"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (isHeightOrLiftCustomized) {
                    TextButton(
                        onClick = {
                            repository.updateSettings { curr ->
                                KeyboardStudioV391Helper.resetHeightAndBottomLift(curr)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(tr("恢复默认", "Reset", "恢復預設"), fontSize = 12.sp)
                    }
                }
            }

            KeyboardSample(settings, livePortraitMetrics, isT9Selected, onEditKeys)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .settingSearchAnchor(SettingAnchorId.KB_CANDIDATE_FONT, cornerRadius = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = tr("候选栏字号", "Candidate Bar Font", "候選欄字號"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = KeyboardStudioV391Helper.candidateFontScaleOptionLabel(settings.candidateFontScale, cardLang),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                Text(
                    text = tr(
                        "顶栏与候选词高度联动，切面板无跳变",
                        "Top bar scales smoothly with candidate font size",
                        "頂欄與候選詞高度聯動，切面板無跳變"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val fontScaleOptions = CandidateFontScale.entries
                SpringSegmentedControl(
                    options = fontScaleOptions.map { scale ->
                        KeyboardStudioV391Helper.candidateFontScaleOptionLabel(scale, cardLang)
                    },
                    selectedIndex = fontScaleOptions.indexOf(settings.candidateFontScale).coerceAtLeast(0),
                    onSelect = { idx ->
                        val picked = fontScaleOptions.getOrElse(idx) { CandidateFontScale.STANDARD }
                        repository.updateSettings { it.copy(candidateFontScale = picked) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    compact = true
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .settingSearchAnchor(SettingAnchorId.KB_HEIGHT_SCALE, cornerRadius = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val heightLevels = KeyboardMetrics.ALL_LEVELS
                val heightIndex = heightLevels.indexOf(currentKeyHeightLevel).coerceAtLeast(0)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = tr("按键高度缩放", "Key Height Scale", "按鍵高度縮放"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = KeyboardStudioV391Helper.keyHeightOptionLabel(currentKeyHeightLevel, cardLang),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                Text(
                    text = tr(
                        "独立缩放按键纵向比例，可与垫高叠加",
                        "Scale vertical key height (88%–114%) independently",
                        "獨立縮放按鍵縱向比例，可與墊高疊加"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = heightIndex.toFloat(),
                    onValueChange = { raw ->
                        val idx = raw.roundToInt().coerceIn(0, heightLevels.lastIndex)
                        val targetLevel = heightLevels[idx]
                        if (targetLevel != currentKeyHeightLevel) {
                            repository.updateSettings { curr ->
                                KeyboardStudioV391Helper.applyKeyHeightLevel(curr, targetLevel)
                            }
                        }
                    },
                    valueRange = 0f..heightLevels.lastIndex.toFloat(),
                    steps = (heightLevels.size - 2).coerceAtLeast(0),
                    colors = SliderDefaults.colors(
                        thumbColor = TypeFreeEmerald,
                        activeTrackColor = TypeFreeEmerald,
                        activeTickColor = Color.White.copy(alpha = 0.7f),
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        inactiveTickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = KeyboardStudioV391Helper.keyHeightOptionLabel(heightLevels.first(), cardLang),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = KeyboardStudioV391Helper.keyHeightOptionLabel(KeyboardMetrics.DEFAULT_LEVEL, cardLang),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = KeyboardStudioV391Helper.keyHeightOptionLabel(heightLevels.last(), cardLang),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .settingSearchAnchor(SettingAnchorId.KB_BOTTOM_LIFT, cornerRadius = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val liftSteps = KeyboardStudioV391Helper.BOTTOM_LIFT_STEP_OPTIONS_DP
                val liftIndex = liftSteps.indexOf(effectiveBottomLiftDp).let { exactIdx ->
                    if (exactIdx >= 0) exactIdx
                    else liftSteps.indices.minByOrNull { abs(liftSteps[it] - effectiveBottomLiftDp) } ?: 0
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = tr("底部防低头垫高", "Bottom Cushion Lift", "底部防低頭墊高"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = KeyboardStudioV391Helper.bottomLiftOptionLabel(effectiveBottomLiftDp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                Text(
                    text = tr(
                        "竖屏底部留白托起按键，横屏自动归零",
                        "Add 0–56dp portrait lift; auto-zeroes in landscape",
                        "直向底部留白托起按鍵，橫向自動歸零"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = liftIndex.toFloat(),
                    onValueChange = { raw ->
                        val idx = raw.roundToInt().coerceIn(0, liftSteps.lastIndex)
                        val targetDp = liftSteps[idx]
                        if (targetDp != effectiveBottomLiftDp) {
                            repository.updateSettings { curr ->
                                KeyboardStudioV391Helper.applyBottomLiftDp(curr, targetDp)
                            }
                        }
                    },
                    valueRange = 0f..liftSteps.lastIndex.toFloat(),
                    steps = (liftSteps.size - 2).coerceAtLeast(0),
                    colors = SliderDefaults.colors(
                        thumbColor = TypeFreeEmerald,
                        activeTrackColor = TypeFreeEmerald,
                        activeTickColor = Color.White.copy(alpha = 0.7f),
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        inactiveTickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = KeyboardStudioV391Helper.bottomLiftOptionLabel(liftSteps.first()),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = tr("默认 ${KeyboardMetrics.DEFAULT_BOTTOM_LIFT_DP}dp", "Default ${KeyboardMetrics.DEFAULT_BOTTOM_LIFT_DP}dp", "預設 ${KeyboardMetrics.DEFAULT_BOTTOM_LIFT_DP}dp"),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = KeyboardStudioV391Helper.bottomLiftOptionLabel(liftSteps.last()),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = KeyboardStudioV391Helper.formatLiveHeightSummary(livePortraitMetrics, cardLang),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 卡片 3：常用习惯（模糊音 + 长按空格 + 中/英键位置 + 默认开启中文）
        MochiGroupedCard(modifier = Modifier.bringIntoViewRequester(habitsTarget)) {
            Text(
                text = tr("常用习惯", "Typing Habits", "常用習慣"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            if (!isEnglishQwertyActive && isolationKind == SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN) {
                var showFuzzyMatrix by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(searchController?.expandRequestToken) {
                    if (searchController?.isExpandRequestActive(SettingsExpandSectionIds.KB_FUZZY_MATRIX) == true) {
                        showFuzzyMatrix = true
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .settingSearchAnchor(SettingAnchorId.KB_FUZZY_PINYIN, cornerRadius = 12.dp)
                ) {
                    PreferenceSwitchRow(
                        title = tr("模糊音", "Fuzzy Pinyin", "模糊音"),
                        subtitle = if (fuzzyCfg.enabled) {
                            tr(
                                "已开启 ${fuzzyCfg.activePairCount} 组平翘舌与前后鼻音规则",
                                "${fuzzyCfg.activePairCount} fuzzy Pinyin pair(s) active",
                                "已開啟 ${fuzzyCfg.activePairCount} 組平翹舌與前後鼻音規則"
                            )
                        } else {
                            tr(
                                "支持 z/zh、an/ang、n/l 等 11 组声韵母",
                                "Configurable z/zh, an/ang, n/l & 11 syllable pairs",
                                "支援 z/zh、an/ang、n/l 等 11 組聲韻母"
                            )
                        },
                        checked = fuzzyCfg.enabled,
                        onCheckedChange = { enabled ->
                            applyNextFuzzyConfig(fuzzyCfg.copy(enabled = enabled))
                        }
                    )

                    SmoothDisclosure(expanded = fuzzyCfg.enabled) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(ContinuousRoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                                    .clickable { showFuzzyMatrix = !showFuzzyMatrix }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = tr("声韵母模糊规则细项", "Fuzzy Syllable Pairs", "聲韻母模糊規則細項"),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = tr(
                                        "已开启 ${fuzzyCfg.activePairCount} 组 ${if (showFuzzyMatrix) "▴" else "▸"}",
                                        "${fuzzyCfg.activePairCount} active ${if (showFuzzyMatrix) "▴" else "▸"}",
                                        "已開啟 ${fuzzyCfg.activePairCount} 組 ${if (showFuzzyMatrix) "▴" else "▸"}"
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TypeFreeEmerald
                                )
                            }

                            SmoothDisclosure(expanded = showFuzzyMatrix) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp)
                                        .clip(ContinuousRoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val allRetroChecked = fuzzyCfg.zhZ && fuzzyCfg.chC && fuzzyCfg.shS
                                    val allNasalChecked = fuzzyCfg.anAng && fuzzyCfg.enEng && fuzzyCfg.inIng && fuzzyCfg.ianIang && fuzzyCfg.uanUang
                                    AlignedSelectionGrid(
                                        items = listOf(
                                            Triple(
                                                tr("一键平翘舌", "All Retroflex", "一鍵平翹舌"),
                                                allRetroChecked
                                            ) {
                                                val target = !allRetroChecked
                                                applyNextFuzzyConfig(fuzzyCfg.copy(zhZ = target, chC = target, shS = target))
                                            },
                                            Triple(
                                                tr("一键前后鼻音", "All Nasal Finals", "一鍵前後鼻音"),
                                                allNasalChecked
                                            ) {
                                                val target = !allNasalChecked
                                                applyNextFuzzyConfig(
                                                    fuzzyCfg.copy(
                                                        anAng = target,
                                                        enEng = target,
                                                        inIng = target,
                                                        ianIang = target,
                                                        uanUang = target
                                                    )
                                                )
                                            }
                                        ),
                                        columns = 2,
                                        horizontalSpacing = 6.dp,
                                        verticalSpacing = 6.dp
                                    ) { (presetLabel, presetChecked, onTogglePreset), itemModifier ->
                                        AlignedOptionTile(
                                            label = presetLabel,
                                            selected = presetChecked,
                                            onClick = onTogglePreset,
                                            modifier = itemModifier,
                                            minHeight = 36.dp
                                        )
                                    }

                                    Text(
                                        text = tr("声母模糊", "Initials", "聲母模糊"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Bold
                                    )
                                    val initialPairs = listOf(
                                        Triple("z ⇄ zh", fuzzyCfg.zhZ) { v: Boolean -> fuzzyCfg.copy(zhZ = v) },
                                        Triple("c ⇄ ch", fuzzyCfg.chC) { v: Boolean -> fuzzyCfg.copy(chC = v) },
                                        Triple("s ⇄ sh", fuzzyCfg.shS) { v: Boolean -> fuzzyCfg.copy(shS = v) },
                                        Triple("n ⇄ l", fuzzyCfg.nL) { v: Boolean -> fuzzyCfg.copy(nL = v) },
                                        Triple("f ⇄ h", fuzzyCfg.fH) { v: Boolean -> fuzzyCfg.copy(fH = v) },
                                        Triple("r ⇄ l", fuzzyCfg.rL) { v: Boolean -> fuzzyCfg.copy(rL = v) }
                                    )
                                    AlignedSelectionGrid(
                                        items = initialPairs,
                                        columns = 3,
                                        horizontalSpacing = 6.dp,
                                        verticalSpacing = 6.dp
                                    ) { (label, checked, updater), itemModifier ->
                                        AlignedOptionTile(
                                            label = label,
                                            selected = checked,
                                            onClick = { applyNextFuzzyConfig(updater(!checked)) },
                                            modifier = itemModifier,
                                            minHeight = 36.dp
                                        )
                                    }

                                    Text(
                                        text = tr("韵母模糊", "Finals", "韻母模糊"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Bold
                                    )
                                    val finalPairs = listOf(
                                        Triple("an ⇄ ang", fuzzyCfg.anAng) { v: Boolean -> fuzzyCfg.copy(anAng = v) },
                                        Triple("en ⇄ eng", fuzzyCfg.enEng) { v: Boolean -> fuzzyCfg.copy(enEng = v) },
                                        Triple("in ⇄ ing", fuzzyCfg.inIng) { v: Boolean -> fuzzyCfg.copy(inIng = v) },
                                        Triple("ian ⇄ iang", fuzzyCfg.ianIang) { v: Boolean -> fuzzyCfg.copy(ianIang = v) },
                                        Triple("uan ⇄ uang", fuzzyCfg.uanUang) { v: Boolean -> fuzzyCfg.copy(uanUang = v) }
                                    )
                                    AlignedSelectionGrid(
                                        items = finalPairs,
                                        columns = 3,
                                        horizontalSpacing = 6.dp,
                                        verticalSpacing = 6.dp
                                    ) { (label, checked, updater), itemModifier ->
                                        AlignedOptionTile(
                                            label = label,
                                            selected = checked,
                                            onClick = { applyNextFuzzyConfig(updater(!checked)) },
                                            modifier = itemModifier,
                                            minHeight = 36.dp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .settingSearchAnchor(SettingAnchorId.KB_SPACE_LONG_PRESS, cornerRadius = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "${tr("长按空格键动作", "Spacebar Long-Press", "長按空白鍵動作")} · ${KeyboardStudioV391Helper.spaceLongPressOptionLabel(settings.spaceLongPressAction, cardLang)}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = tr(
                        "上滑空格或空闲点 Shift 随时切中英",
                        "Swipe up Space or tap Shift anytime for CN/EN",
                        "上滑空白鍵或空閒點 Shift 隨時切中英"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val spaceLongPressOptions = listOf(
                    SpaceLongPressAction.VOICE_HOLD,
                    SpaceLongPressAction.TOGGLE_LANGUAGE
                )
                SpringSegmentedControl(
                    options = spaceLongPressOptions.map { action ->
                        KeyboardStudioV391Helper.spaceLongPressOptionLabel(action, cardLang)
                    },
                    selectedIndex = spaceLongPressOptions.indexOf(settings.spaceLongPressAction).coerceAtLeast(0),
                    onSelect = { idx ->
                        val picked = spaceLongPressOptions.getOrElse(idx) { SpaceLongPressAction.VOICE_HOLD }
                        repository.updateSettings { it.copy(spaceLongPressAction = picked) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    compact = true
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .settingSearchAnchor(SettingAnchorId.KB_LANGUAGE_KEY_ALIGNMENT, cornerRadius = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val isLeftAligned = settings.languageKeyAlignment == com.typefree.ime.ime.LanguageKeyAlignment.LEFT_ALIGNED
                Text(
                    text = tr("中 / 英切换键位置", "CN / EN Toggle Key Position", "中 / 英切換鍵位置"),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = tr(
                        "统一 9 键与 26 键底排的物理同位",
                        "Keep CN/EN key in the same bottom-row slot",
                        "統一 9 鍵與 26 鍵底排的實體同位"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val langKeyOptions = listOf(
                    com.typefree.ime.ime.LanguageKeyAlignment.LEFT_ALIGNED to tr(
                        "左二格 · 默认",
                        "Slot 2 Left · Default",
                        "左二格 · 預設"
                    ),
                    com.typefree.ime.ime.LanguageKeyAlignment.RIGHT_ALIGNED to tr(
                        "右侧 · 紧邻回车",
                        "Right · Next to Enter",
                        "右側 · 緊鄰換行"
                    )
                )
                SpringSegmentedControl(
                    options = langKeyOptions.map { it.second },
                    selectedIndex = langKeyOptions.indexOfFirst { it.first == settings.languageKeyAlignment }.coerceAtLeast(0),
                    onSelect = { idx ->
                        val picked = langKeyOptions.getOrElse(idx) { langKeyOptions.first() }.first
                        repository.updateSettings { it.copy(languageKeyAlignment = picked) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    compact = true
                )
                if (!isLeftAligned && settings.codetableFiveKeyBottomRow) {
                    Text(
                        text = tr(
                            "提示：四码 5 键底排隐藏独立中/英键，可上滑空格切换",
                            "Note: 5-Key Bottom Row hides CN/EN key; swipe up Space",
                            "提示：四碼 5 鍵底排隱藏獨立中/英鍵，可上滑空白鍵切換"
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("智能半角标点", "Contextual punctuation", "智慧半形標點"),
                subtitle = tr("网址、邮箱使用半角标点，数字后句号输入小数点。仅在本机判断。", "Use ASCII in URLs and email, and decimal points after digits. On device only.", "網址、信箱使用半形標點，數字後句號輸入小數點。僅在本機判斷。"),
                checked = !settings.disableContextPunctuation,
                onCheckedChange = { enabled -> repository.updateSettings { it.copy(disableContextPunctuation = !enabled) } },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_CONTEXT_PUNCT)
            )

            PreferenceSwitchRow(
                title = tr("打字面板默认开启中文", "Default QWERTY to Chinese", "打字面板預設開啟中文"),
                subtitle = tr(
                    "未记忆上次模式时，默认进入中文输入态",
                    "Start QWERTY in Chinese when mode memory is off",
                    "未記憶上次模式時，預設進入中文輸入態"
                ),
                checked = settings.flypyEnabled,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(flypyEnabled = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DEFAULT_CHINESE)
            )
        }

        MochiGroupedCard(modifier = Modifier.bringIntoViewRequester(cloudTarget)) {
            Text(tr("云候选", "Cloud suggestions", "雲候選"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            PreferenceSwitchRow(
                title = tr("Google 云拼音（实验性）", "Google cloud Pinyin (beta)", "Google 雲拼音（實驗性）"),
                subtitle = tr(
                    "仅 26 键全拼。停顿时将当前拼音发送给 Google，☁ 表示云候选。无痕或纯离线时停用。",
                    "Full Pinyin only. Pausing sends the current Pinyin to Google for ☁ suggestions. Off in private or offline-only mode.",
                    "僅 26 鍵全拼。停頓時將目前拼音傳送給 Google，☁ 表示雲候選。無痕或純離線時停用。"
                ),
                checked = settings.googlePinyinEnabled,
                onCheckedChange = { enabled -> repository.updateSettings { it.copy(googlePinyinEnabled = enabled) } },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_CLOUD_FULL)
            )
            PreferenceSwitchRow(
                title = tr("小鹤双拼云候选", "Cloud suggestions for Flypy", "小鶴雙拼雲候選"),
                subtitle = tr(
                    "完整双拼在本机转成全拼，停顿后发送给 Google。无痕或纯离线时停用。",
                    "Converts complete Flypy pairs locally and sends Pinyin to Google after a pause. Off in private or offline-only mode.",
                    "完整雙拼在本機轉成全拼，停頓後傳送給 Google。無痕或純離線時停用。"
                ),
                checked = settings.googleFlypyEnabled,
                onCheckedChange = { enabled -> repository.updateSettings { it.copy(googleFlypyEnabled = enabled) } },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_CLOUD_FLYPY)
            )
        }

        SummaryCollapsibleCard(
            title = tr("高级调优", "Advanced Tuning", "進階調校"),
            leadingBadge = null,
            summary = tr("词库、置顶与屏蔽、候选排序", "Dictionaries, pinned words & ranking", "詞庫、置頂與封鎖、候選排序"),
            expanded = advancedTuningExpanded,
            onToggle = { advancedTuningExpanded = !advancedTuningExpanded }
        ) {
            // 1. 分类子词库、生僻字分层与固定排第一的词 / 屏蔽词入口
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ContinuousRoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f))
                    .clickable { onGoToDictTab() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = tr(
                            "分类子词库、生僻字分层与置顶/屏蔽词",
                            "Sub-Dicts, Rare-Char Layers & Pin/Block",
                            "分類子詞庫、生僻字分層與置頂/封鎖詞"
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = tr(
                            "管理分库、生僻字分层与固定排第一的词 / 屏蔽词",
                            "Manage sub-dicts, rare layers & Pin-to-1st / Block",
                            "管理分庫、生僻字分層與固定排第一的詞 / 封鎖詞"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = tr("去管理 ›", "Manage ›", "去管理 ›"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            // 2. 当前方案的专业调优开关
            when (isolationKind) {
                SchemeIsolationKind.XIAOHE_YINXING -> {
                    PreferenceSwitchRow(
                        title = tr(
                            "四码 5 键底排（宽次选 ,）",
                            "5-Key Bottom Row (Wide ',' 2nd Choice)",
                            "四碼 5 鍵底排（寬次選 ,）"
                        ),
                        subtitle = KeyboardStudioV391Helper.fiveKeyBottomRowSubtitle(
                            spaceLongPressAction = settings.spaceLongPressAction,
                            lang = appLang
                        ),
                        checked = settings.codetableFiveKeyBottomRow,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(codetableFiveKeyBottomRow = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_FIVE_KEY_BOTTOM_ROW)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "长按句号进入 ' 临时双拼",
                            "Hold Period for Temporary Shuangpin (')",
                            "長按句號進入 ' 臨時雙拼"
                        ),
                        subtitle = tr(
                            "空闲长按句号临时小鹤双拼，上屏自动还原",
                            "Hold period when idle for one-turn Shuangpin",
                            "空閒長按句號臨時小鶴雙拼，上屏自動還原"
                        ),
                        checked = settings.flypyPeriodHoldTempShuangpin,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(flypyPeriodHoldTempShuangpin = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_PERIOD_HOLD_TEMP_SHUANGPIN)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "候选态「, / .」选次选 / 三选",
                            "Select 2nd / 3rd Candidate with ',' / '.'",
                            "候選態「, / .」選次選 / 三選"
                        ),
                        subtitle = tr(
                            "重码时逗号选次选、句号选三选",
                            "',' commits 2nd and '.' commits 3rd on collisions",
                            "重碼時逗號選次選、句號選三選"
                        ),
                        checked = settings.flypyCommaPeriodQuickSelect,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(flypyCommaPeriodQuickSelect = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_COMMA_PERIOD_QUICK_SELECT)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "/ 快捷菜单与小鹤 o* 指令",
                            "/ Quick Menu & Flypy 'o*' Commands",
                            "/ 快捷選單與小鶴 o* 指令"
                        ),
                        subtitle = tr(
                            "支持 /rq、/ai 及小鹤 orq、ofi 等快捷指令",
                            "Enable /rq, /ai & Flypy orq, ofi quick commands",
                            "支援 /rq、/ai 及小鶴 orq、ofi 等快捷指令"
                        ),
                        checked = settings.xiaoheDirectCommandsEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(xiaoheDirectCommandsEnabled = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_XIAOHE_DIRECT_COMMANDS)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "空码二简逆切分",
                            "Empty-Code 2-Brief Fallback Split",
                            "空碼二簡逆切分"
                        ),
                        subtitle = tr(
                            "4 码空码自动按 2+(1~2) 切分加速连打",
                            "Split unmatched 4-code as 2+(1~2) brief words",
                            "4 碼空碼自動按 2+(1~2) 切分加速連打"
                        ),
                        checked = settings.xiaoheReverseSplitEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(xiaoheReverseSplitEnabled = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_XIAOHE_EMPTY_CODE_RULES)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    val currentNatLimit = settings.xiaoheNaturalContinuationLimit
                        .coerceIn(1, com.typefree.ime.data.MAX_NATURAL_CONTINUATION_LIMIT)
                    PreferenceSwitchRow(
                        title = tr(
                            "空码多条原序顺延",
                            "Empty-Code Prefix Continuation",
                            "空碼多條原序順延"
                        ),
                        subtitle = tr(
                            "空码时顺延展示最多 ${currentNatLimit} 条长编码词",
                            "Show up to $currentNatLimit prefix-matched words on empty codes",
                            "空碼時順延顯示最多 ${currentNatLimit} 條長編碼詞"
                        ),
                        checked = settings.xiaoheNaturalContinuationEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(xiaoheNaturalContinuationEnabled = enabled) }
                        }
                    )
                    if (settings.xiaoheNaturalContinuationEnabled) {
                        AlignedSelectionGrid(
                            items = com.typefree.ime.data.NATURAL_CONTINUATION_LIMIT_OPTIONS,
                            columns = 3,
                            horizontalSpacing = 6.dp,
                            verticalSpacing = 6.dp
                        ) { count, itemModifier ->
                            val selected = currentNatLimit == count
                            val label = if (count == com.typefree.ime.data.DEFAULT_NATURAL_CONTINUATION_LIMIT) {
                                tr("${count} 条 · 默认", "$count · Default", "${count} 條 · 預設")
                            } else {
                                tr("${count} 条", "$count items", "${count} 條")
                            }
                            AlignedOptionTile(
                                label = label,
                                selected = selected,
                                onClick = {
                                    repository.updateSettings {
                                        it.copy(xiaoheNaturalContinuationLimit = count)
                                    }
                                },
                                modifier = itemModifier,
                                minHeight = 36.dp
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "双层自动造词",
                            "2-Tier Auto Phrase Coining",
                            "雙層自動造詞"
                        ),
                        subtitle = tr(
                            "首次拆打新词进入临时候选，累计使用满 3 次自动收录至个人词库",
                            "Stage new phrases locally on 1st composition; auto-save after 3 uses",
                            "首次拆打新詞進入臨時候選，累計使用滿 3 次自動收錄至個人詞庫"
                        ),
                        checked = settings.codetableTwoTierAutoPhraseEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(codetableTwoTierAutoPhraseEnabled = enabled) }
                        }
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "形码 Shift 大写临时英文",
                            "Shift+Uppercase Temporary English",
                            "形碼 Shift 大寫臨時英文"
                        ),
                        subtitle = tr(
                            "空闲按 Shift+字母直接进入单次英文输入与补全（上屏保持中文）",
                            "Start single-shot English input & completion with Shift+Letter",
                            "空閒按 Shift+字母直接進入單次英文輸入與補全（上屏保持中文）"
                        ),
                        checked = settings.leadingUppercaseTempEnglishEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(leadingUppercaseTempEnglishEnabled = enabled) }
                        }
                    )
                }

                SchemeIsolationKind.CUSTOM_CODETABLE -> {
                    PreferenceSwitchRow(
                        title = tr(
                            "四码 5 键底排（宽次选 ,）",
                            "5-Key Bottom Row (Wide ',' 2nd Choice)",
                            "四碼 5 鍵底排（寬次選 ,）"
                        ),
                        subtitle = KeyboardStudioV391Helper.fiveKeyBottomRowSubtitle(
                            spaceLongPressAction = settings.spaceLongPressAction,
                            lang = appLang
                        ),
                        checked = settings.codetableFiveKeyBottomRow,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(codetableFiveKeyBottomRow = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_FIVE_KEY_BOTTOM_ROW)
                    )

                    if (activeProfile.schemaId == "flypy") {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                        PreferenceSwitchRow(
                            title = tr(
                                "长按句号进入 ' 临时双拼",
                                "Hold Period for Temporary Shuangpin (')",
                                "長按句號進入 ' 臨時雙拼"
                            ),
                            subtitle = tr(
                                "空闲长按句号临时小鹤双拼，上屏自动还原",
                                "Hold period when idle for one-turn Shuangpin",
                                "空閒長按句號臨時小鶴雙拼，上屏自動還原"
                            ),
                            checked = settings.flypyPeriodHoldTempShuangpin,
                            onCheckedChange = { enabled ->
                                repository.updateSettings { it.copy(flypyPeriodHoldTempShuangpin = enabled) }
                            },
                            modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_PERIOD_HOLD_TEMP_SHUANGPIN)
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "候选态「, / .」选次选 / 三选",
                            "Select 2nd / 3rd Candidate with ',' / '.'",
                            "候選態「, / .」選次選 / 三選"
                        ),
                        subtitle = tr(
                            "重码时逗号选次选、句号选三选",
                            "',' commits 2nd and '.' commits 3rd on collisions",
                            "重碼時逗號選次選、句號選三選"
                        ),
                        checked = settings.flypyCommaPeriodQuickSelect,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(flypyCommaPeriodQuickSelect = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_COMMA_PERIOD_QUICK_SELECT)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "锁死码表原序",
                            "Lock Original Codetable Order",
                            "鎖死碼表原序"
                        ),
                        subtitle = tr(
                            "关闭动态调频，保持定长候选顺序不变",
                            "Disable frequency tuning to protect muscle memory",
                            "關閉動態調頻，保持定長候選順序不變"
                        ),
                        checked = settings.fixedCandidateOrder ?: true,
                        onCheckedChange = { fixed ->
                            repository.updateSettings { it.copy(fixedCandidateOrder = fixed) }
                        }
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    val customNatLimit = settings.xiaoheNaturalContinuationLimit
                        .coerceIn(1, com.typefree.ime.data.MAX_NATURAL_CONTINUATION_LIMIT)
                    PreferenceSwitchRow(
                        title = tr(
                            "空码多条原序顺延",
                            "Empty-Code Prefix Continuation",
                            "空碼多條原序順延"
                        ),
                        subtitle = tr(
                            "空码时顺延展示最多 ${customNatLimit} 条长编码词",
                            "Show up to $customNatLimit prefix-matched words on empty codes",
                            "空碼時順延顯示最多 ${customNatLimit} 條長編碼詞"
                        ),
                        checked = settings.xiaoheNaturalContinuationEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(xiaoheNaturalContinuationEnabled = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_XIAOHE_EMPTY_CODE_RULES)
                    )
                    if (settings.xiaoheNaturalContinuationEnabled) {
                        AlignedSelectionGrid(
                            items = com.typefree.ime.data.NATURAL_CONTINUATION_LIMIT_OPTIONS,
                            columns = 3,
                            horizontalSpacing = 6.dp,
                            verticalSpacing = 6.dp
                        ) { count, itemModifier ->
                            val selected = customNatLimit == count
                            val label = if (count == com.typefree.ime.data.DEFAULT_NATURAL_CONTINUATION_LIMIT) {
                                tr("${count} 条 · 默认", "$count · Default", "${count} 條 · 預設")
                            } else {
                                tr("${count} 条", "$count items", "${count} 條")
                            }
                            AlignedOptionTile(
                                label = label,
                                selected = selected,
                                onClick = {
                                    repository.updateSettings {
                                        it.copy(xiaoheNaturalContinuationLimit = count)
                                    }
                                },
                                modifier = itemModifier,
                                minHeight = 36.dp
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "双层自动造词",
                            "2-Tier Auto Phrase Coining",
                            "雙層自動造詞"
                        ),
                        subtitle = tr(
                            "首次拆打新词进入临时候选，累计使用满 3 次自动收录至个人词库",
                            "Stage new phrases locally on 1st composition; auto-save after 3 uses",
                            "首次拆打新詞進入臨時候選，累計使用滿 3 次自動收錄至個人詞庫"
                        ),
                        checked = settings.codetableTwoTierAutoPhraseEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(codetableTwoTierAutoPhraseEnabled = enabled) }
                        }
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "形码 Shift 大写临时英文",
                            "Shift+Uppercase Temporary English",
                            "形碼 Shift 大寫臨時英文"
                        ),
                        subtitle = tr(
                            "空闲按 Shift+字母直接进入单次英文输入与补全（上屏保持中文）",
                            "Start single-shot English input & completion with Shift+Letter",
                            "空閒按 Shift+字母直接進入單次英文輸入與補全（上屏保持中文）"
                        ),
                        checked = settings.leadingUppercaseTempEnglishEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(leadingUppercaseTempEnglishEnabled = enabled) }
                        }
                    )
                }

                SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN -> {
                    PreferenceSwitchRow(
                        title = tr(
                            "智能词频动态调频",
                            "Dynamic Word Frequency Learning",
                            "智慧詞頻動態調頻"
                        ),
                        subtitle = tr(
                            "按日常选词习惯自动提升常用词句权重",
                            "Boost frequently selected words automatically",
                            "按日常選詞習慣自動提升常用詞句權重"
                        ),
                        checked = !(settings.fixedCandidateOrder ?: false),
                        onCheckedChange = { dynamicFreq ->
                            repository.updateSettings { it.copy(fixedCandidateOrder = !dynamicFreq) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_DYNAMIC_FREQUENCY)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    PreferenceSwitchRow(
                        title = tr(
                            "智能下一词联想预测",
                            "Smart Next-Word Prediction",
                            "智慧下一詞聯想預測"
                        ),
                        subtitle = tr(
                            "上屏后在候选条推荐高概率后续搭配",
                            "Suggest likely follow-up words after committing",
                            "上屏後在候選條推薦高機率後續搭配"
                        ),
                        checked = settings.predictionEnabled,
                        onCheckedChange = { enabled ->
                            repository.updateSettings { it.copy(predictionEnabled = enabled) }
                        },
                        modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_PREDICTION)
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    val totalTypoRules = PinyinTypoCorrectionCatalog.ALL_RULES.size
                    val typoDisabledSet = draftTypoDisabledRuleIds.toSet()
                    val enabledTypoRules = (totalTypoRules - typoDisabledSet.size).coerceIn(0, totalTypoRules)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .settingSearchAnchor(SettingAnchorId.KB_PINYIN_TYPO_CORRECTION, cornerRadius = 12.dp)
                    ) {
                        PreferenceSwitchRow(
                            title = tr(
                                "全拼高频音节纠错",
                                "Full-Pinyin Syllable Typo Correction",
                                "全拼高頻音節糾錯"
                            ),
                            subtitle = tr(
                                "容错 ng→gn、ao→oa 等 26 键全拼高频误拼",
                                "Tolerates common 26-key full-Pinyin slips",
                                "容錯 ng→gn、ao→oa 等 26 鍵全拼高頻誤拼"
                            ),
                            checked = draftTypoCorrection,
                            onCheckedChange = { enabled ->
                                draftTypoCorrection = enabled
                            }
                        )

                        SmoothDisclosure(expanded = draftTypoCorrection) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(ContinuousRoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                                        .clickable { showPinyinTypoRulesSheet = true }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = tr(
                                                "自定义音节纠偏规则",
                                                "Customize Typo-Correction Rules",
                                                "自訂音節糾偏規則"
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = tr(
                                                "已启用 $enabledTypoRules / $totalTypoRules 项 · 支持按单条勾选开关",
                                                "$enabledTypoRules / $totalTypoRules active · Toggle individual rules",
                                                "已啟用 $enabledTypoRules / $totalTypoRules 項 · 支援按單條勾選開關"
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = tr("选择规则 ›", "Rules ›", "選擇規則 ›"),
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
        SummaryCollapsibleCard(
            title = tr("键面与手势", "Keys & gestures", "鍵面與手勢"),
            leadingBadge = null,
            summary = tr("数字行、按键预览、退格与顶栏", "Number row, popups, backspace & toolbar", "數字列、按鍵預覽、退格與頂欄"),
            expanded = keyDetailsExpanded,
            onToggle = { keyDetailsExpanded = !keyDetailsExpanded }
        ) {
            PreferenceSwitchRow(
                title = tr("顶部独立数字行 (1–0)", "Dedicated Top Number Row (1–0)", "頂部獨立數字列 (1–0)"),
                subtitle = tr(
                    "在 26 键与九键顶部常驻独立 1–0 数字行",
                    "Show a dedicated 1–0 number row above keys",
                    "在 26 鍵與九鍵頂部常駐獨立 1–0 數字列"
                ),
                checked = settings.qwertyShowNumberRow,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(qwertyShowNumberRow = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_NUMBER_ROW)
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr(
                    "数字框自动弹九宫格数字盘",
                    "Auto-Open 9-Grid Number Pad",
                    "數字框自動彈九宮格數字盤"
                ),
                subtitle = tr(
                    "电话、金额框自动切九宫数字盘（跳过密码框）",
                    "Auto-open 3×4 number pad on numeric fields",
                    "電話、金額框自動切九宮數字盤（跳過密碼框）"
                ),
                checked = settings.autoPopNineGridOnNumericField,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(autoPopNineGridOnNumericField = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_AUTO_NINE_GRID_NUMERIC)
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("上滑回退键清空输入框", "Swipe Up Backspace to Clear", "上滑退格鍵清空輸入框"),
                subtitle = tr(
                    "上滑回退一键清空输入，下滑回退可撤销恢复",
                    "Swipe up Backspace to clear; swipe down to undo",
                    "上滑退格一鍵清空輸入，下滑退格可復原"
                ),
                checked = settings.backspaceSwipeUpClearEnabled,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(backspaceSwipeUpClearEnabled = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_BACKSPACE_SWIPE_CLEAR)
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("按键按下气泡放大预览", "Key-Press Magnifier Popup", "按鍵按下氣泡放大預覽"),
                subtitle = tr(
                    "按键放大显示。中文 26 键空闲时，按住逗号或句号预览，向空格滑选，滑回取消。",
                    "Magnify keys. On idle Chinese QWERTY, hold comma or period to preview, slide toward Space to pick, or back to cancel.",
                    "按鍵放大顯示。中文 26 鍵閒置時，按住逗號或句號預覽，向空白鍵滑選，滑回取消。"
                ),
                checked = settings.qwertyKeyPopupPreview,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(qwertyKeyPopupPreview = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_POPUP_PREVIEW)
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("始终显示键帽字符", "Always Show Keycap Legends", "始終顯示鍵帽字元"),
                subtitle = tr(
                    "无障碍兜底：使用无刻或盲打定位点皮肤时仍强制显示键面字母",
                    "Accessibility override: keep primary letters visible even on blank or homing-dots themes",
                    "無障礙兜底：使用無刻或盲打定位點皮膚時仍強制顯示鍵面字母"
                ),
                checked = settings.forceShowKeyLegends,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(forceShowKeyLegends = enabled) }
                }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr(
                    "输入框内嵌编码（隐藏悬浮编码条）",
                    "Inline Preedit in Input Box",
                    "輸入框內嵌編碼（隱藏懸浮編碼條）"
                ),
                subtitle = tr(
                    "打字编码直接嵌入输入框并隐藏键盘上方编码条；不兼容应用自动回退",
                    "Embed composing code inside the text box and hide the floating capsule; auto-falls back in incompatible apps",
                    "打字編碼直接嵌入輸入框並隱藏鍵盤上方編碼條；不相容應用自動回退"
                ),
                checked = settings.inlinePreeditEnabled,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(inlinePreeditEnabled = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_INLINE_PREEDIT)
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr(
                    "顶栏最右侧显示「收起键盘」按钮",
                    "Show Hide-Keyboard Button on Top Bar",
                    "頂欄最右側顯示「收起鍵盤」按鈕"
                ),
                subtitle = tr(
                    "在顶栏语音键右侧常驻一键收起键盘图标，避免全面屏侧滑误触发页面返回",
                    "Keep a 1-tap dismiss button to the right of Voice on the top bar",
                    "在頂欄語音鍵右側常駐一鍵收起鍵盤圖示，避免全螢幕側滑誤觸返回"
                ),
                checked = settings.topBarShowHideKeyboard,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(topBarShowHideKeyboard = enabled) }
                }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr(
                    "顶栏常驻显示 AI 按钮文字标签",
                    "Always Show AI Button Text Labels",
                    "頂欄常駐顯示 AI 按鈕文字標籤"
                ),
                subtitle = tr(
                    "关闭后只显示帮写图标，输入或选中文字时再显示「问 AI / 改写」",
                    "When off, Write shows a clean borderless icon and dynamically expands 'Ask AI / Edit' on context",
                    "關閉時幫寫僅顯示無邊框清爽大圖示，輸入或選中文字時自動展開「問AI / 改寫」短膠囊"
                ),
                checked = settings.topBarShowAiTextLabels,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(topBarShowAiTextLabels = enabled) }
                }
            )

        }
        SummaryCollapsibleCard(
            title = tr("输入辅助", "Typing assistance", "輸入輔助"),
            leadingBadge = null,
            summary = tr("英文纠错、自动大写与算式", "Spelling, capitalization & calculator", "英文糾錯、自動大寫與算式"),
            expanded = assistanceExpanded,
            onToggle = { assistanceExpanded = !assistanceExpanded }
        ) {
            PreferenceSwitchRow(
                title = tr("英文句首与 I 自动大写", "English Smart Auto-Cap", "英文句首與 I 自動大寫"),
                subtitle = tr(
                    "句首、换行及句末后自动大写（跳过密码网址）",
                    "Auto-capitalize sentence starts & 'I' (skips URLs)",
                    "句首、換行及句末後自動大寫（跳過密碼網址）"
                ),
                checked = settings.englishAutoCap,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(englishAutoCap = enabled) }
                }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("英文缩写与高频拼写纠错", "English Typo Autocorrect", "英文縮寫與高頻拼寫糾錯"),
                subtitle = tr(
                    "空格自动修正 im→I'm 等，紧按退格立即还原",
                    "Auto-fix im→I'm & typos on Space; Backspace undoes",
                    "空白鍵自動修正 im→I'm 等，緊按退格立即還原"
                ),
                checked = settings.englishAutoCorrect,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(englishAutoCorrect = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_ENGLISH_ASSIST)
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("英文模式词库联想", "English Word Suggestions", "英文模式詞庫聯想"),
                subtitle = tr(
                    "英文态输入 2 字母以上自动联想补全单词",
                    "Show instant English word completions as you type",
                    "英文態輸入 2 字母以上自動聯想補全單字"
                ),
                checked = settings.englishModeWordSuggestionEnabled,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(englishModeWordSuggestionEnabled = enabled) }
                }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("个人英文生词自动记忆", "Personal English Auto-Learn", "個人英文生詞自動記憶"),
                subtitle = tr(
                    "自动记住手打过的驼峰与专有英文词（如 WorkBuddy），在拼音与临时英文中补全",
                    "Silently learn repeated mixed-case & custom English words for Pinyin & temp-English recall",
                    "自動記住手打過的駝峰與專有英文詞（如 WorkBuddy），在拼音與臨時英文中補全"
                ),
                checked = settings.personalEnglishAutoLearnEnabled,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(personalEnglishAutoLearnEnabled = enabled) }
                }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("常用语免 / 内联展开", "Inline Common Phrases (No '/')", "常用語免 / 內聯展開"),
                subtitle = tr(
                    "直接输入短码即出常用语候选，大于 4 码短码自动豁免四码顶屏",
                    "Trigger common phrases without leading '/'; >4-char codes bypass 4-code auto-commit",
                    "直接輸入短碼即出常用語候選，大於 4 碼短碼自動豁免四碼頂屏"
                ),
                checked = settings.inlineSnippetCandidatesEnabled,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(inlineSnippetCandidatesEnabled = enabled) }
                }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            PreferenceSwitchRow(
                title = tr("输入框算式自动提示", "Inline Math Calculator", "輸入框算式自動提示"),
                subtitle = tr(
                    "输入 125*8= 等算式时预测栏直出计算结果",
                    "Show instant results for inline math like 125*8=",
                    "輸入 125*8= 等算式時預測欄直出計算結果"
                ),
                checked = settings.passiveCalculatorEnabled,
                onCheckedChange = { enabled ->
                    repository.updateSettings { it.copy(passiveCalculatorEnabled = enabled) }
                },
                modifier = Modifier.settingSearchAnchor(SettingAnchorId.KB_PASSIVE_CALCULATOR)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
    }

    if (showCheatSheetDialog) {
        val customDisplay = formatCustomSchemaChipLabel(
            schemaId = activeProfile.schemaId,
            rawDisplayName = customSchemaName ?: activeProfile.displayName,
            lang = appLang
        )
        val pinyinLabel = AppStrings.inputSchemeLabel(
            settings.inputScheme,
            appLang,
            settings.doublePinyinLayout
        )
        val (dialogTitle, tips) = when (isolationKind) {
            SchemeIsolationKind.XIAOHE_YINXING -> tr(
                "小鹤音形手势速查",
                "Flypy Gesture Cheat Sheet",
                "小鶴音形手勢速查"
            ) to listOf(
                tr(
                    "编码与顶字：四码唯一自动上屏；第 5 码顶首选上屏；Shift 有码时清码",
                    "4-Code Auto-Commit: Unique 4-code commits automatically; 5th key pushes 1st choice; Shift clears code",
                    "編碼與頂字：四碼唯一自動上屏；第 5 碼頂首選上屏；Shift 有碼時清碼"
                ),
                tr(
                    "o* 快捷指令：orq 日期星期、ouj 时间、ofi 反查、oqm 全码字、odz 单字",
                    "o* Quick Commands: orq (date), ouj (time), ofi (reverse lookup), oqm (full-code), odz (single char)",
                    "o* 快捷指令：orq 日期星期、ouj 時間、ofi 反查、oqm 全碼字、odz 單字"
                ),
                tr(
                    "通配反查：长按 Z 输入 ` 反查（如 ji` 知音查形、`bo 知形查音）",
                    "Wildcard Lookup: Hold Z to type ` (e.g. ji` to look up shape by sound, `bo for sound by shape)",
                    "萬用字元反查：長按 Z 輸入 ` 反查（如 ji` 知音查形、`bo 知形查音）"
                ),
                tr(
                    "短语与快符：空闲态上滑句号（.）出 / 触发编码短语；空闲态上滑或长按逗号输入分号 ;（长按 L 输入冒号 ：）",
                    "Snippets & Symbols: Swipe up on '.' when idle for '/' snippets; swipe/hold ',' for ';' (hold L for ':')",
                    "短語與快符：空閒態上滑句號（.）出 / 觸發編碼短語；空閒態上滑或長按逗號輸入分號 ;"
                ),
                tr(
                    "中英切换：长按空格或点击顶栏中/英切换；上滑字母键快速输出对应符号",
                    "EN/中文 Toggle: Hold Space or tap EN/中 on top bar; swipe up on letter keys for quick symbols",
                    "中英切換：長按空白鍵或點擊頂欄中/英切換；上滑字母鍵快速輸出對應符號"
                ),
                tr(
                    "编辑操作：长按 A/X/C/V 全选/剪切/复制/粘贴；上滑 I 撤回，上滑 F 重复",
                    "Editing Shortcuts: Hold A/X/C/V for Select All/Cut/Copy/Paste; swipe up I to Undo, F to Redo",
                    "編輯操作：長按 A/X/C/V 全選/剪下/複製/貼上；上滑 I 復原，上滑 F 重複"
                )
            )
            SchemeIsolationKind.CUSTOM_CODETABLE -> tr(
                "$customDisplay 手势速查",
                "$customDisplay Cheat Sheet",
                "$customDisplay 手勢速查"
            ) to listOf(
                tr(
                    "定长与顶字：按当前码表方案规则上屏或第 5 码顶字上屏；Shift 有码时清码",
                    "Auto-Commit & Push: Follows active codetable rules or 5th-key push commit; Shift clears active code",
                    "定長與頂字：按目前碼表方案規則上屏或第 5 碼頂字上屏；Shift 有碼時清碼"
                ),
                tr(
                    "重码选词：候选态点击底排 , / . 快速选第 2 / 第 3 候选",
                    "2nd / 3rd Candidate: Tap ',' or '.' on bottom row while candidates are open",
                    "重碼選詞：候選態點擊底排 , / . 快速選第 2 / 第 3 候選"
                ),
                tr(
                    "编码短语：空闲态上滑句号（.）出 / 触发自定义编码短语（如 /sd）",
                    "Slash Snippets: Swipe up on '.' when idle to trigger '/code' snippets (e.g. /sd)",
                    "編碼短語：空閒態上滑句號（.）出 / 觸發自訂編碼短語（如 /sd）"
                ),
                tr(
                    "中英切换：长按空格或点击顶栏中/英按钮随时切换",
                    "EN/中文 Toggle: Hold Space or tap the top-bar EN/中 pill anytime",
                    "中英切換：長按空白鍵或點擊頂欄中/英按鈕隨時切換"
                ),
                tr(
                    "直滑布局：上滑 Q–P 输入 1–0，其余字母输入符号；长按 A/X/C/V 编辑",
                    "Direct: flick Q–P for 1–0, other letters for symbols. Hold A/X/C/V for editing.",
                    "直滑配置：上滑 Q–P 輸入 1–0，其餘字母輸入符號；長按 A/X/C/V 編輯"
                )
            )
            SchemeIsolationKind.PINYIN_OR_DOUBLE_PINYIN -> tr(
                "$pinyinLabel 手势速查",
                "$pinyinLabel Cheat Sheet",
                "$pinyinLabel 手勢速查"
            ) to listOf(
                tr(
                    "整句连打：连续输入拼音或小鹤双拼，空格上屏首选，数字或点选候选词",
                    "Sentence Typing: Type full phrases in Pinyin or Shuangpin; Space commits 1st candidate",
                    "整句連打：連續輸入拼音或小鶴雙拼，空白鍵上屏首選，數字或點選候選詞"
                ),
                tr(
                    "空格滑移选词与中英：长按空格切中/英，左右滑动空格移动光标",
                    "Spacebar Trackpad: Hold Space to toggle EN/中; slide left/right on Space to move cursor",
                    "空白鍵滑移與中英：長按空白鍵切中/英，左右滑動空白鍵移動游標"
                ),
                tr(
                    "编码短语：空闲态上滑句号（.）出 / 触发自定义编码短语（如 /sd、/yx）",
                    "Slash Snippets: Swipe up on '.' when idle to expand '/code' snippets (e.g. /sd, /yx)",
                    "編碼短語：空閒態上滑句號（.）出 / 觸發自訂編碼短語（如 /sd、/yx）"
                ),
                tr(
                    "直滑布局：上滑 Q–P 输入 1–0，其余字母输入符号，滑回取消",
                    "Direct: flick Q–P for digits, other letters for symbols. Slide back to cancel.",
                    "直滑配置：上滑 Q–P 輸入 1–0，其餘字母輸入符號，滑回取消"
                ),
                tr(
                    "编辑与撤回：长按 A/X/C/V 全选/剪切/复制/粘贴；上滑 I 撤回上屏",
                    "Edit & Undo: Hold A/X/C/V for Select All/Cut/Copy/Paste; swipe up on I to undo commit",
                    "編輯與復原：長按 A/X/C/V 全選/剪下/複製/貼上；上滑 I 復原上屏"
                )
            )
        }
        AlertDialog(
            onDismissRequest = { showCheatSheetDialog = false },
            title = { Text(dialogTitle) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    tips.forEach { tip ->
                        Text(
                            text = "• $tip",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 18.sp
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCheatSheetDialog = false }) {
                    Text(tr("知道了", "Got it", "知道了"))
                }
            }
        )
    }

    if (showDoublePinyinSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showDoublePinyinSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = tr("双拼键位方案", "Shuangpin Layout", "雙拼鍵位方案"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = tr(
                            "6 种主流键位共用雾凇词库，点选后立即生效",
                            "All 6 layouts share the Rime-Ice lexicon and apply immediately",
                            "6 種主流鍵位共用霧凇詞庫，點選後立即生效"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ContinuousRoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        val layouts = com.typefree.ime.data.DoublePinyinLayout.entries
                        layouts.forEachIndexed { index, layout ->
                            val selectedDp = settings.doublePinyinLayout == layout
                            val baseLabel = AppStrings.doublePinyinLayoutLabel(layout, appLang)
                            val rowTitle = if (layout.usesSemicolonKey) "$baseLabel (;)" else baseLabel
                            val rowSubtitle = if (layout.usesSemicolonKey) {
                                tr("自动补 L 右侧「;」键（27 键）", "Auto ';' key on Row 2 (27-key)", "自動補 L 右側「;」鍵（27 鍵）")
                            } else {
                                tr("标准 26 键 · 共用雾凇词库", "Standard 26-key · Shared lexicon", "標準 26 鍵 · 共用霧凇詞庫")
                            }
                            SubSchemeSheetRadioRow(
                                title = rowTitle,
                                subtitle = rowSubtitle,
                                subtitleHighlight = layout.usesSemicolonKey,
                                selected = selectedDp,
                                onClick = {
                                    repository.updateSettings {
                                        it.copy(
                                            inputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY,
                                            doublePinyinLayout = layout,
                                            lastQwertyIsChinese = true
                                        )
                                    }
                                    dpScope.launch(Dispatchers.IO) {
                                        runCatching {
                                            TypeFreeApp.instance.rimeInputEngine.setInputScheme(
                                                InputScheme.RIME_DOUBLE_PINYIN_FLYPY,
                                                layout
                                            )
                                        }
                                    }
                                    showDoublePinyinSheet = false
                                }
                            )
                            if (index < layouts.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.14f)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (showCodetableSchemaSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showCodetableSchemaSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = tr("选择形码 / 音形方案", "Select Shape / Flypy Schema", "選擇形碼 / 音形方案"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = tr(
                            "点选即切换输入方案，支持内置小鹤与已安装的开源 Rime 码表",
                            "Tap to switch between built-in Flypy and installed open Rime schemas",
                            "點選即切換輸入方案，支援內建小鶴與已安裝的開源 Rime 碼表"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ContinuousRoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        var renderedAny = false
                        if (!hideBuiltinFlypyTable) {
                            renderedAny = true
                            SubSchemeSheetRadioRow(
                                title = tr("小鹤音形", "Flypy 4-Code", "小鶴音形"),
                                subtitle = tr("内置四码音形引擎", "Built-in 4-code Flypy engine", "內建四碼音形引擎"),
                                subtitleHighlight = false,
                                selected = settings.inputScheme == InputScheme.FLYPY_TABLE,
                                onClick = {
                                    onSwitchScheme(InputScheme.FLYPY_TABLE)
                                    showCodetableSchemaSheet = false
                                }
                            )
                        }
                        installedCustomSchemas.forEachIndexed { index, customItem ->
                            if (renderedAny || index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.14f)
                                )
                            }
                            renderedAny = true
                            val selected = (settings.inputScheme == InputScheme.RIME_CUSTOM &&
                                activeCustomSchemaId == customItem.schemaId) ||
                                (customItem.schemaId == "flypy" && settings.inputScheme == InputScheme.FLYPY_TABLE)
                            val rowTitle = formatCustomSchemaChipLabel(
                                schemaId = customItem.schemaId,
                                rawDisplayName = customItem.displayName,
                                lang = appLang
                            )
                            SubSchemeSheetRadioRow(
                                title = rowTitle,
                                subtitle = customItem.schemaId,
                                subtitleHighlight = false,
                                selected = selected,
                                onClick = {
                                    onSelectCustomSchema(customItem.schemaId)
                                    showCodetableSchemaSheet = false
                                }
                            )
                        }
                    }
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ContinuousRoundedCornerShape(14.dp))
                        .clickable {
                            showCodetableSchemaSheet = false
                            onGoToDictTab()
                        },
                    shape = ContinuousRoundedCornerShape(14.dp),
                    color = TypeFreeEmerald.copy(alpha = 0.08f),
                    border = BorderStroke(1.dp, TypeFreeEmerald.copy(alpha = 0.30f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = tr("前往词库安装更多方案", "Install more schemas in Dictionaries", "前往詞庫安裝更多方案"),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TypeFreeEmerald
                        )
                        Text(
                            text = tr("去词库安装 ›", "More in Dicts ›", "去詞庫安裝 ›"),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = TypeFreeEmerald,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (showPinyinTypoRulesSheet) {
        PinyinTypoRulesSheet(
            disabledRuleIds = draftTypoDisabledRuleIds,
            onUpdateDisabledRuleIds = { nextDisabled ->
                draftTypoDisabledRuleIds = PinyinTypoCorrectionCatalog.normalizeRuleIds(nextDisabled)
            },
            onDismiss = { showPinyinTypoRulesSheet = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PinyinTypoRulesSheet(
    disabledRuleIds: List<String>,
    onUpdateDisabledRuleIds: (List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val normalizedDisabled = remember(disabledRuleIds) {
        PinyinTypoCorrectionCatalog.normalizeRuleIds(disabledRuleIds)
    }
    val disabledSet = remember(normalizedDisabled) { normalizedDisabled.toHashSet() }
    val totalCount = PinyinTypoCorrectionCatalog.ALL_RULES.size
    val enabledCount = (totalCount - disabledSet.size).coerceIn(0, totalCount)
    val safeExtraRules = PinyinTypoCorrectionCatalog.SAFE_EXTRA_RULES
    val classicRules = PinyinTypoCorrectionCatalog.CLASSIC_RULES
    val safeEnabled = safeExtraRules.count { it.id !in disabledSet }
    val classicEnabled = classicRules.count { it.id !in disabledSet }
    val hasDisabled = disabledSet.isNotEmpty()

    fun toggleRule(ruleId: String) {
        val next = if (ruleId in disabledSet) {
            normalizedDisabled.filterNot { it == ruleId }
        } else {
            normalizedDisabled + ruleId
        }
        onUpdateDisabledRuleIds(PinyinTypoCorrectionCatalog.normalizeRuleIds(next))
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 10.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = tr(
                        "全拼安全音节纠偏 ($enabledCount/$totalCount)",
                        "Full-Pinyin Typo Rules ($enabledCount/$totalCount)",
                        "全拼安全音節糾偏 ($enabledCount/$totalCount)"
                    ),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Surface(
                    onClick = {
                        onUpdateDisabledRuleIds(
                            if (hasDisabled) emptyList() else PinyinTypoCorrectionCatalog.ALL_RULE_IDS
                        )
                    },
                    shape = CircleShape,
                    color = if (hasDisabled) {
                        TypeFreeEmerald.copy(alpha = 0.14f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                    },
                    border = BorderStroke(
                        1.dp,
                        if (hasDisabled) {
                            TypeFreeEmerald.copy(alpha = 0.35f)
                        } else {
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
                        }
                    )
                ) {
                    Text(
                        text = if (hasDisabled) {
                            tr("恢复全开", "Enable All", "恢復全開")
                        } else {
                            tr("全部取消", "Disable All", "全部取消")
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (hasDisabled) {
                            TypeFreeEmerald
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        softWrap = false
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = tr("关闭", "Close", "關閉"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = tr(
                    "仅作用于 26 键全拼（雾凇），勾选即启用，取消勾选即单独禁用；变更自动同步至其他设备",
                    "Applies to 26-key Full-Pinyin (Rime-Ice) only. Toggle individual rules; synced across devices.",
                    "僅作用於 26 鍵全拼（霧凇），勾選即啟用，取消勾選即單獨停用；變更自動同步至其他裝置"
                ),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.16f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = tr(
                        "高频零冲突扩展 ($safeEnabled/${safeExtraRules.size})",
                        "High-Frequency Safe Extra ($safeEnabled/${safeExtraRules.size})",
                        "高頻零衝突擴充 ($safeEnabled/${safeExtraRules.size})"
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                AlignedSelectionGrid(
                    items = safeExtraRules,
                    columns = 2,
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 8.dp
                ) { rule, itemModifier ->
                    AlignedOptionTile(
                        label = rule.label,
                        subtitle = rule.example,
                        selected = rule.id !in disabledSet,
                        onClick = { toggleRule(rule.id) },
                        modifier = itemModifier,
                        minHeight = 52.dp
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = tr(
                        "经典音节换位 ($classicEnabled/${classicRules.size})",
                        "Classic Syllable Transpositions ($classicEnabled/${classicRules.size})",
                        "經典音節換位 ($classicEnabled/${classicRules.size})"
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                AlignedSelectionGrid(
                    items = classicRules,
                    columns = 2,
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 8.dp
                ) { rule, itemModifier ->
                    AlignedOptionTile(
                        label = rule.label,
                        subtitle = rule.example,
                        selected = rule.id !in disabledSet,
                        onClick = { toggleRule(rule.id) },
                        modifier = itemModifier,
                        minHeight = 52.dp
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun SubSchemeSummaryRow(
    eyebrow: String,
    activeTitle: String,
    subtitle: String,
    subtitleHighlight: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ContinuousRoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        shape = ContinuousRoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = eyebrow,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(TypeFreeEmerald)
                    )
                    Text(
                        text = activeTitle,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (subtitleHighlight) TypeFreeEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = TypeFreeEmerald,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun SubSchemeSheetRadioRow(
    title: String,
    subtitle: String,
    subtitleHighlight: Boolean,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) TypeFreeEmerald.copy(alpha = 0.08f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) TypeFreeEmerald else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (subtitleHighlight) TypeFreeEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (selected) TypeFreeEmerald else Color.Transparent)
                .border(
                    width = 1.5.dp,
                    color = if (selected) TypeFreeEmerald else MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }
}

@Composable
private fun SchemeGridOptionTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(ContinuousRoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = ContinuousRoundedCornerShape(14.dp),
        color = if (selected) {
            TypeFreeEmerald.copy(alpha = 0.11f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
        },
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) {
                TypeFreeEmerald
            } else {
                MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (selected) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(TypeFreeEmerald)
                    )
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun KeyboardGestureAndSnippetsPane(
    repository: AppRepository,
    settings: AppSettings,
    activeSchemaId: String,
    initialModeTab: Int = 0
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 区块 1：26 键 / 9 键按键与手势、; 快符可视化编辑器
        KeyGestureCustomizerCard(
            repository = repository,
            settings = settings,
            initialModeTab = initialModeTab,
            schemaId = activeSchemaId
        )

        // 区块 2：常用语与 / 快捷码
        LocalizedSlashSnippetsManagementSection(
            repository = repository,
            snippets = settings.snippets
        )

        Spacer(modifier = Modifier.height(10.dp))
    }
}

@Composable
private fun LocalizedSlashSnippetsManagementSection(
    @Suppress("UNUSED_PARAMETER") repository: AppRepository,
    snippets: List<SnippetEntry>
) {
    val context = LocalContext.current
    val enabledCount = snippets.count { it.enabled }
    val codedCount = snippets.count { SnippetMatcher.normalizeFlypyCode(it.flypyCode).isNotEmpty() }

    MochiGroupedCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(ContinuousRoundedCornerShape(10.dp))
                .clickable { ClipboardAndPhrasesNavigator.openInHostApp(context) }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = tr(
                        "常用语与 / 快捷码 ($enabledCount/${snippets.size})",
                        "Common Phrases & / Codes ($enabledCount/${snippets.size})",
                        "常用語與 / 快捷碼 ($enabledCount/${snippets.size})"
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = tr(
                        "已绑码 $codedCount 条 · 支持 26 键与九键 / 引导",
                        "$codedCount coded · Works on 26-key & 9-key /",
                        "已綁碼 $codedCount 條 · 支援 26 鍵與九鍵 / 引導"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = tr("前往管理 ›", "Manage ›", "前往管理 ›"),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

package com.typefree.ime

import android.app.Application
import android.util.Log
import com.typefree.ime.bubble.TypeFreeBubbleController
import com.typefree.ime.data.AppRepository
import com.typefree.ime.diagnostics.ImeDiagnosticLogger
import com.typefree.core.ime.enhancer.UserDirectCommandRegistry
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.flypy.FlypyDictionary
import com.typefree.ime.localai.LocalAiProcessInit
import com.typefree.ime.localai.LocalAiServiceClient
import com.typefree.ime.localai.LocalInferenceEngineBootstrap
import com.typefree.ime.localai.LocalModelRegistry
import com.typefree.ime.localai.ProcessUtil
import com.typefree.ime.network.AiPipelineEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class TypeFreeApp : Application() {

    lateinit var repository: AppRepository
        private set

    // Model registry recovery scans disk. Share one synchronized instance between
    // background warm-up and any early voice request, never the isolated AI service.
    val aiEngine: AiPipelineEngine by lazy {
        AiPipelineEngine(localAiClient = localAiClient, localModelRegistry = localModelRegistry)
    }

    lateinit var rimeDataManager: RimeDataManager
        private set

    lateinit var userDirectCommandRegistry: UserDirectCommandRegistry
        private set

    lateinit var rimeInputEngine: RimeInputEngine
        private set

    val localAiClient: LocalAiServiceClient by lazy {
        check(!ProcessUtil.isLocalAiProcess(this))
        LocalAiServiceClient(this)
    }
    val localModelRegistry: LocalModelRegistry by lazy {
        LocalModelRegistry(context = this, localAiClient = localAiClient)
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flypyLoading = AtomicBoolean(false)
    private val rimeDeploying = AtomicBoolean(false)
    @Volatile
    private var lastScheduledFuzzyConfig: com.typefree.ime.data.FuzzyPinyinConfig? = null

    @Volatile
    private var lastScheduledPinyinTypoCorrectionEnabled: Boolean? = null

    @Volatile
    private var lastScheduledPinyinTypoDisabledRuleIds: List<String>? = null

    fun scheduleFuzzyPinyinRebuild(
        config: com.typefree.ime.data.FuzzyPinyinConfig,
        pinyinTypoCorrectionEnabled: Boolean = repository.settings.value.pinyinTypoCorrectionEnabled,
        pinyinTypoDisabledRuleIds: List<String> = repository.settings.value.safePinyinTypoDisabledRuleIds()
    ) {
        val normalizedDisabled = com.typefree.core.ime.enhancer.PinyinTypoCorrectionCatalog.normalizeRuleIds(
            pinyinTypoDisabledRuleIds
        )
        if (lastScheduledFuzzyConfig == config &&
            lastScheduledPinyinTypoCorrectionEnabled == pinyinTypoCorrectionEnabled &&
            lastScheduledPinyinTypoDisabledRuleIds == normalizedDisabled
        ) return
        lastScheduledFuzzyConfig = config
        lastScheduledPinyinTypoCorrectionEnabled = pinyinTypoCorrectionEnabled
        lastScheduledPinyinTypoDisabledRuleIds = normalizedDisabled
        appScope.launch {
            runCatching {
                val s = repository.settings.value
                rimeDataManager.applyFuzzyPinyinConfig(
                    config = config,
                    activeScheme = s.inputScheme,
                    doublePinyinLayout = s.doublePinyinLayout,
                    pinyinTypoCorrectionEnabled = pinyinTypoCorrectionEnabled,
                    pinyinTypoDisabledRuleIds = normalizedDisabled
                )
                rimeInputEngine.setInputScheme(s.inputScheme, s.doublePinyinLayout)
            }
        }
    }
    private val _flypyDictionary = MutableStateFlow(FlypyDictionary.empty())
    val flypyDictionary: StateFlow<FlypyDictionary> = _flypyDictionary.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        instance = this
        ImeDiagnosticLogger.installCrashSnapshotHandler(this)
        if (ProcessUtil.isLocalAiProcess(this)) {
            LocalAiProcessInit.init(this)
            return
        }
        LocalInferenceEngineBootstrap.initialize(this)
        repository = AppRepository(this)

        rimeDataManager = RimeDataManager(this)
        userDirectCommandRegistry = UserDirectCommandRegistry(rimeDataManager.sharedDir)
        rimeDataManager.setFuzzyPinyinConfigOnly(repository.settings.value.fuzzyPinyinConfig)
        rimeDataManager.setPinyinTypoCorrectionEnabledOnly(
            enabled = repository.settings.value.pinyinTypoCorrectionEnabled,
            disabledRuleIds = repository.settings.value.safePinyinTypoDisabledRuleIds()
        )
        rimeInputEngine = RimeInputEngine(
            rimeBridge = rimeDataManager.rimeBridge,
            initialScheme = repository.settings.value.inputScheme,
            externalEnhancedSchemePredicate = { rimeDataManager.isSchemeHandledByEnhancedEngine(it) },
            customSchemaIdProvider = { rimeDataManager.resolveCustomSchemaId() },
            customSchemaArchetypeProvider = { rimeDataManager.activeSchemaProfile.archetype },
            initialDoublePinyinLayout = repository.settings.value.doublePinyinLayout,
            onEnsureSchemaDeployed = { rimeDataManager.ensureBuiltInSchemaDeployedSync(it) },
            userDirectCommandRegistry = userDirectCommandRegistry
        )
        rimeInputEngine.setFixedCandidateOrder(repository.settings.value.fixedCandidateOrder)
        TypeFreeBubbleController.syncBubbleService(this)
        ensureRimeDeployed()
        ensureFlypyDictionaryLoaded()
        appScope.launch {
            runCatching { aiEngine }.onFailure { Log.w("TypeFreeApp", "AI warm-up deferred", it) }
        }
    }

    fun ensureRimeDeployed() {
        if (rimeDataManager.isReady) return
        if (!rimeDeploying.compareAndSet(false, true)) return
        appScope.launch {
            try {
                val initialSettings = repository.settings.value
                val state = rimeDataManager.deployDefaultSync(
                    initialScheme = initialSettings.inputScheme,
                    doublePinyinLayout = initialSettings.doublePinyinLayout
                )
                val latestSettings = repository.settings.value
                val latestScheme = latestSettings.inputScheme
                if (rimeDataManager.isSchemeHandledByEnhancedEngine(latestScheme)) {
                    rimeDataManager.activateEnhancedSchemeSync(latestScheme)
                }
                rimeInputEngine.setInputScheme(latestScheme, latestSettings.doublePinyinLayout)
                rimeInputEngine.setFixedCandidateOrder(latestSettings.fixedCandidateOrder)
                if (state is RimeDeploymentState.Ready) {
                    Log.i(
                        "TypeFreeRime",
                        "librime(${rimeDataManager.rimeBridge.getVersion()}) deployed in background: words=${state.wordCount}, schema=${state.activeSchemaId}, full=${state.hasFullRimeIce}, durationMs=${state.deployDurationMs}"
                    )
                }
            } catch (e: Exception) {
                Log.e("TypeFreeRime", "Failed to deploy Rime in background", e)
            } finally {
                rimeDeploying.set(false)
            }
        }
    }

    fun ensureFlypyDictionaryLoaded() {
        if (_flypyDictionary.value.isLoaded) return
        if (!flypyLoading.compareAndSet(false, true)) return
        appScope.launch {
            try {
                val loaded = FlypyDictionary.load(this@TypeFreeApp)
                _flypyDictionary.value = loaded
                Log.i(
                    "TypeFreeFlypy",
                    "Loaded Flypy dictionary: codes=${loaded.codeCount}, dz=${loaded.reverseCharCount}, isCustom=${FlypyDictionary.isCustomDictionaryActive(this@TypeFreeApp)}"
                )
            } catch (e: Exception) {
                Log.e("TypeFreeFlypy", "Failed to load Flypy dictionary", e)
            } finally {
                flypyLoading.set(false)
            }
        }
    }

    fun reloadFlypyDictionary() {
        appScope.launch {
            try {
                val loaded = FlypyDictionary.load(this@TypeFreeApp)
                _flypyDictionary.value = loaded
                Log.i(
                    "TypeFreeFlypy",
                    "Reloaded Flypy dictionary: codes=${loaded.codeCount}, isCustom=${FlypyDictionary.isCustomDictionaryActive(this@TypeFreeApp)}"
                )
            } catch (e: Exception) {
                Log.e("TypeFreeFlypy", "Failed to reload Flypy dictionary", e)
            }
        }
    }

    companion object {
        lateinit var instance: TypeFreeApp
            private set
    }
}

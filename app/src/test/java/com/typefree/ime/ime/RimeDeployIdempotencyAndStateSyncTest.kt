package com.typefree.ime.ime

import com.typefree.ime.data.DoublePinyinLayout
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RimeDeployIdempotencyAndStateSyncTest {

    private fun withMigrationDirs(test: (File, File) -> Unit) {
        val root = Files.createTempDirectory("rime-migration").toFile()
        try {
            test(root.resolve("shared").apply { mkdirs() }, root.resolve("user").apply { mkdirs() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deletedAndEmptyGeneratedPatchesStayUserOwned() = withMigrationDirs { shared, user ->
        val t9 = shared.resolve("t9.custom.yaml")
        val default = shared.resolve("default.custom.yaml")
        shared.resolve("extra.gram").writeText("synthetic")
        fun deploy() = RimeDataManager(shared, user, TrackingStubRimeClient()).also {
            assertTrue(it.deployDefaultSync(InputScheme.RIME_T9_PINYIN) is RimeDeploymentState.Ready)
        }
        deploy()
        val receipts = listOf(t9, default).associate { file ->
            assertTrue(file.length() > 0L)
            val receipt = user.resolve(".r6-patches/${file.name}.sha256")
            receipt to RimeDataManager.computeFileSha256(file)
        }
        receipts.forEach { (file, digest) -> assertEquals(digest, file.readText()) }
        assertTrue(t9.delete())
        default.writeText("")
        repeat(2) {
            val dm = deploy()
            assertFalse(t9.exists())
            assertTrue(default.isFile)
            assertEquals(0L, default.length())
            dm.syncGrammarPatches(null)
            dm.syncGrammarPatches("extra")
            assertFalse(t9.exists())
            receipts.forEach { (file, digest) -> assertEquals(digest, file.readText()) }
        }
    }

    @Test
    fun explicitResetRegeneratesPreviouslyDeletedBuiltInPatches() = withMigrationDirs { shared, user ->
        val default = shared.resolve("default.custom.yaml")
        val t9 = shared.resolve("t9.custom.yaml")
        val flypy = shared.resolve("double_pinyin_flypy.custom.yaml")
        fun receipt(file: File) = user.resolve(".r6-patches/${file.name}.sha256")
        fun start() = RimeDataManager(shared, user, TrackingStubRimeClient()).also {
            assertTrue(it.deployDefaultSync(InputScheme.RIME_T9_PINYIN) is RimeDeploymentState.Ready)
        }
        shared.resolve("extra.gram").writeText("synthetic")
        start()
        val unrelated = receipt(shared.resolve("local.custom.yaml")).apply { writeText("keep") }
        val userPatch = user.resolve("local.custom.yaml").apply { writeText("mine") }
        assertTrue(default.delete())
        assertTrue(flypy.delete())
        t9.writeText("")
        val dm = start()
        assertFalse(default.exists())
        assertFalse(flypy.exists())
        assertTrue(receipt(default).isFile && receipt(flypy).isFile)
        assertEquals("", t9.readText())
        assertTrue(dm.restoreDefaultRimeDataSync() is RimeDeploymentState.Ready)
        assertEquals("rime_ice", dm.rimeBridge.activeSchemaId)
        assertTrue(default.readText().contains("- schema: rime_ice"))
        assertEquals(RimeDataManager.computeFileSha256(default), receipt(default).readText())
        assertFalse(receipt(flypy).exists())
        assertFalse(receipt(t9).exists())
        assertEquals("keep", unrelated.readText())
        assertEquals("mine", userPatch.readText())
        shared.resolve("extra.gram").writeText("synthetic")
        start()
        assertTrue(flypy.readText().contains("language: extra"))
        assertTrue(t9.readText().contains("language: extra"))
    }

    @Test
    fun managerRemovalAllowsRegenerationAndSchemeChanges() = withMigrationDirs { shared, user ->
        val dm = RimeDataManager(shared, user, TrackingStubRimeClient())
        val t9 = shared.resolve("t9.custom.yaml")
        val receipt = user.resolve(".r6-patches/t9.custom.yaml.sha256")
        val default = shared.resolve("default.custom.yaml")
        shared.resolve("extra.gram").writeText("synthetic")
        assertTrue(dm.deployDefaultSync(InputScheme.RIME_T9_PINYIN) is RimeDeploymentState.Ready)
        assertTrue(t9.readText().contains("language: extra"))
        assertTrue(dm.syncGrammarPatches(null))
        assertFalse(t9.exists())
        assertFalse(receipt.exists())
        shared.resolve("other.gram").writeText("synthetic")
        assertTrue(dm.syncGrammarPatches("other"))
        assertTrue(t9.readText().contains("language: other"))
        assertEquals(RimeDataManager.computeFileSha256(t9), receipt.readText())
        for (scheme in listOf(InputScheme.RIME_PINYIN, InputScheme.RIME_T9_PINYIN)) {
            assertTrue(dm.deployDefaultSync(scheme) is RimeDeploymentState.Ready)
            assertEquals(scheme.rimeSchemaId, default.readLines().first { "- schema:" in it }.substringAfter("schema: "))
        }
        assertTrue(dm.restoreDefaultRimeDataSync() is RimeDeploymentState.Ready)
        assertTrue(default.length() > 0L)
        assertFalse(receipt.exists())
    }

    @Test
    fun cleanT9DeployAndRepairKeepBuiltInGrammarSeparate() = withMigrationDirs { shared, user ->
        val dm = RimeDataManager(shared, user, TrackingStubRimeClient())
        val source = checkNotNull(resolveMainRimeAssetsDir())
        val gram = shared.resolve("typefree-zh-hans-lt.gram")
        val marker = shared.resolve(RimeDataManager.BUILTIN_ASSETS_VERSION_FILENAME)
        val table = shared.resolve("cn_dicts/t9_base.dict.yaml")
        fun deploy() {
            assertTrue(dm.deployDefaultSync(InputScheme.RIME_T9_PINYIN) is RimeDeploymentState.Ready)
            assertEquals("4.1.1-t9-ice1", marker.readText())
            for (name in listOf("t9.schema.yaml", "t9_ice.dict.yaml", "cn_dicts/t9_base.dict.yaml", gram.name)) {
                assertEquals(name, RimeDataManager.computeFileSha256(source.resolve(name)),
                    RimeDataManager.computeFileSha256(shared.resolve(name)))
            }
            assertEquals(null, dm.installedGrammarModelId())
        }
        deploy()
        val stamp = 1_600_000_000_000L
        listOf(marker, table, gram).forEach { assertTrue(it.setLastModified(stamp)) }
        deploy()
        listOf(marker, table, gram).forEach { assertEquals(stamp, it.lastModified()) }
        table.writeText("")
        assertTrue(gram.delete())
        deploy()
        shared.resolve("personal.gram").writeText("synthetic")
        assertEquals("personal", dm.installedGrammarModelId())
        dm.removeGrammarModelSync()
        assertTrue(gram.isFile)
        deploy()
    }

    @Test
    fun r6UpgradePreservesOverridesImportsAndUserDb() = withMigrationDirs { shared, user ->
        val marker = shared.resolve(RimeDataManager.BUILTIN_ASSETS_VERSION_FILENAME)
        marker.writeText("4.0.9-prism5")
        val files = listOf("cn_dicts/base.dict.yaml", "cn_dicts/user_test.dict.yaml", "t9.schema.yaml",
            "local.schema.yaml", "default.custom.yaml", "rime_ice.custom.yaml", "personal.gram",
            "cn_dicts/8105.dict.yaml", "build/local.table.bin").map { shared.resolve(it) } +
            listOf("t9.custom.yaml", "rime_ice.userdb/CURRENT", "build/local.prism.bin").map { user.resolve(it) }
        files.forEach { it.parentFile.mkdirs(); it.writeText("synthetic") }
        java.io.RandomAccessFile(files.first(), "rw").use { it.setLength(3_000_000L) }
        val before = files.associateWith { RimeDataManager.computeFileSha256(it) }
        val cache = user.resolve("build/t9.prism.bin").apply { writeText("stale") }
        repeat(2) {
            val dm = RimeDataManager(shared, user, TrackingStubRimeClient())
            assertTrue(dm.deployDefaultSync() is RimeDeploymentState.Ready)
            assertEquals("personal", dm.installedGrammarModelId())
            assertTrue(shared.resolve("rime_ice.dict.yaml").readText().contains("cn_dicts/user_test"))
            assertFalse(cache.exists())
            assertEquals(before, files.associateWith { RimeDataManager.computeFileSha256(it) })
            assertEquals(RimeDataManager.BUILTIN_ASSETS_VERSION, marker.readText())
        }
    }

    @Test
    fun requiredAssetFailureDoesNotPublishOrAdvanceAndRetryWorks() = withMigrationDirs { shared, user ->
        val marker = shared.resolve(RimeDataManager.BUILTIN_ASSETS_VERSION_FILENAME)
        marker.writeText("4.0.9-prism5")
        val blocker = shared.resolve("typefree-zh-hans-lt.gram").apply { mkdir() }
        val base = shared.resolve("cn_dicts/base.dict.yaml").apply { parentFile.mkdirs(); writeText("mine") }
        shared.resolve(RimeDataManager.FULL_DICT_MARKER_FILENAME).writeText("synthetic")
        val client = TrackingStubRimeClient()
        val dm = RimeDataManager(shared, user, client)
        assertTrue(dm.deployDefaultSync() is RimeDeploymentState.Error)
        assertEquals(0, client.deployCalls)
        assertEquals("4.0.9-prism5", marker.readText())
        assertFalse(shared.resolve("t9_ice.dict.yaml").exists())
        assertFalse(shared.walk().any { it.name.endsWith(".tmp") })
        assertTrue(blocker.delete())
        assertTrue(dm.deployDefaultSync() is RimeDeploymentState.Ready)
        assertEquals("mine", base.readText())
        assertTrue(dm.hasFullRimeIceDictionary())
        assertTrue(blocker.length() > 0L)
        assertEquals(RimeDataManager.BUILTIN_ASSETS_VERSION, marker.readText())
    }

    @Test
    fun t9FastSelectRequiresItsOwnTableAndRetriesRejectedDeploy() = withMigrationDirs { shared, user ->
        val client = TrackingStubRimeClient(isNativeLoaded = true)
        val dm = RimeDataManager(shared, user, client)
        fun deploy() = dm.deployDefaultSync(InputScheme.RIME_T9_PINYIN)
        assertTrue(deploy() is RimeDeploymentState.Ready)
        val build = user.resolve("build").apply { mkdirs() }
        for (file in listOf("default.yaml", "t9.schema.yaml", "t9.prism.bin", "rime_ice.table.bin")) {
            build.resolve(file).writeText("compiled")
        }
        client.rejectNext = true
        assertTrue(deploy() is RimeDeploymentState.Error)
        assertTrue(deploy() is RimeDeploymentState.Ready)
        assertEquals(3, client.deployCalls)
        build.resolve("t9_ice.table.bin").writeText("compiled")
        assertTrue(deploy() is RimeDeploymentState.Ready)
        assertEquals(3, client.deployCalls)
        assertEquals(1, client.selectCalls)
    }

    @Test
    fun migrationNeverClaimsEditedGeneratedPatchesByHeader() {
        val root = Files.createTempDirectory("r6-yaml").toFile()
        try {
            val shared = root.resolve("shared").apply { mkdirs() }
            val user = root.resolve("user")
            shared.resolve("extra.gram").writeText("synthetic")
            fun deploy() = RimeDataManager(shared, user, TrackingStubRimeClient()).also {
                assertTrue(it.deployDefaultSync(InputScheme.RIME_T9_PINYIN) is RimeDeploymentState.Ready)
            }
            deploy()
            val grammar = shared.resolve("t9.custom.yaml")
            val default = shared.resolve("default.custom.yaml")
            val edited = grammar.readText().replace("collocation_penalty: -12", "collocation_penalty: -9")
            assertTrue(edited.contains("collocation_penalty: -9"))
            val extra = default.readText() + "    - schema: manual_test\n"
            grammar.writeText(edited)
            default.writeText(extra)
            // First with stale ownership receipts; then simulate pre-migration data without receipts.
            repeat(2) { pass ->
                if (pass == 1) assertTrue(user.resolve(".r6-patches").deleteRecursively())
                val dm = deploy()
                assertEquals(edited, grammar.readText())
                assertEquals(extra, default.readText())
                dm.syncGrammarPatches(null)
                assertEquals(edited, grammar.readText())
                assertFalse(shared.resolve("rime_ice.custom.yaml").exists())
            }
        } finally { root.deleteRecursively() }
    }

    private class TrackingStubRimeClient(
        override val isNativeLoaded: Boolean = false
    ) : RimeSessionClient {
        override var isDeployed: Boolean = false
        override var activeSchemaId: String = "rime_ice"
            private set
        override var wordCount: Int = 26_000
        override var pageSize: Int = 9

        var deployCalls: Int = 0
        var selectCalls: Int = 0
        val deployedHistory = mutableListOf<String>()
        val selectedHistory = mutableListOf<String>()

        override fun initialize(sharedDataDir: String, userDataDir: String): Boolean = true

        var rejectNext = false
        override fun deploy(primarySchemaId: String): Boolean {
            deployCalls++
            if (rejectNext) { rejectNext = false; return false }
            if (primarySchemaId.isNotBlank()) {
                activeSchemaId = primarySchemaId
                deployedHistory.add(primarySchemaId)
            }
            isDeployed = true
            return true
        }

        override fun selectSchema(schemaId: String): Boolean {
            selectCalls++
            activeSchemaId = schemaId
            selectedHistory.add(schemaId)
            isDeployed = true
            return true
        }

        override fun processKey(keyCode: Int, mask: Int): Boolean = false
        override fun processKeyText(keys: String): RimeContextSnapshot = RimeContextSnapshot()
        override fun getContext(maxCandidates: Int): RimeContextSnapshot = RimeContextSnapshot()
        override fun selectCandidate(index: Int): String? = null
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() {}
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "1.17.0-stub"
    }

    private fun resolveMainRimeAssetsDir(): File? {
        return listOf(
            File("src/main/assets/rime"),
            File("app/src/main/assets/rime")
        ).firstOrNull { File(it, "default.yaml").exists() }
    }

    private fun loadNativeBridgeOrSkip(): RimeBridge? {
        val nativeDylibPresent = listOf(
            File("rime/build/host-macos/librime_jni.dylib"),
            File("../rime/build/host-macos/librime_jni.dylib")
        ).any { it.isFile }
        val bridge = RimeBridge()
        if (!bridge.isNativeLoaded) {
            if (nativeDylibPresent) {
                throw AssertionError("Host librime_jni.dylib exists but failed to load in RimeBridge")
            }
            return null
        }
        return bridge
    }

    private fun createMinimalCustomZip(schemaId: String, displayName: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("$schemaId.schema.yaml"))
            zos.write(
                """
                schema:
                  schema_id: $schemaId
                  name: $displayName
                  version: "1.0"
                engine:
                  processors:
                    - speller
                    - selector
                  segmentors:
                    - abc_segmentor
                  translators:
                    - table_translator
                speller:
                  alphabet: abcdefghijklmnopqrstuvwxyz
                translator:
                  dictionary: $schemaId
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("$schemaId.dict.yaml"))
            zos.write(
                """
                ---
                name: $schemaId
                version: "1.0"
                sort: by_weight
                ...
                测	ce	100
                试	si	100
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun `Cold start deployDefaultSync is idempotent and uses fast selectSchema on real native librime`() {
        val mainDir = resolveMainRimeAssetsDir() ?: return
        val bridge = loadNativeBridgeOrSkip() ?: return

        val tempRoot = Files.createTempDirectory("rime_cold_start_idempotent_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            mainDir.copyRecursively(sharedDir, overwrite = true)

            val firstDm = RimeDataManager(sharedDir, userDir, bridge)
            val firstState = firstDm.deployDefaultSync(InputScheme.RIME_PINYIN)
            assertTrue("First deploy must succeed: $firstState", firstState is RimeDeploymentState.Ready)

            val dictYaml = File(sharedDir, "rime_ice.dict.yaml")
            val defaultCustom = File(sharedDir, "default.custom.yaml")
            val builtDefault = File(userDir, "build/default.yaml")
            val builtTable = File(userDir, "build/rime_ice.table.bin")
            assertTrue(dictYaml.isFile)
            assertTrue(defaultCustom.isFile)
            assertTrue(builtDefault.isFile)
            assertTrue(builtTable.isFile)

            // Backdate sources (-10s) and compiled artifacts (-5s) preserving real-world order
            // (compiled newer than sources), so any accidental rewrite or rebuild changes mtime unambiguously.
            val sourceOldTime = System.currentTimeMillis() - 10_000L
            val buildOldTime = sourceOldTime + 5_000L
            sharedDir.walkTopDown().filter { it.isFile }.forEach { it.setLastModified(sourceOldTime) }
            File(userDir, "build").walkTopDown().filter { it.isFile }.forEach { it.setLastModified(buildOldTime) }
            val dictMtimeBefore = dictYaml.lastModified()
            val defaultCustomMtimeBefore = defaultCustom.lastModified()
            val builtDefaultMtimeBefore = builtDefault.lastModified()
            val builtTableMtimeBefore = builtTable.lastModified()

            // Simulate a fresh cold start on the same directories
            val secondBridge = RimeBridge()
            assertTrue(secondBridge.isNativeLoaded)
            val secondDm = RimeDataManager(sharedDir, userDir, secondBridge)
            val secondState = secondDm.deployDefaultSync(InputScheme.RIME_PINYIN)
            assertTrue("Cold-start fast path must reach Ready: $secondState", secondState is RimeDeploymentState.Ready)
            val ready = secondState as RimeDeploymentState.Ready
            assertEquals("rime_ice", ready.activeSchemaId)
            assertTrue("wordCount must be populated on fast selectSchema path", ready.wordCount > 0)

            assertEquals("rime_ice.dict.yaml must not be rewritten on cold start", dictMtimeBefore, dictYaml.lastModified())
            assertEquals("default.custom.yaml must not be rewritten on cold start", defaultCustomMtimeBefore, defaultCustom.lastModified())
            assertEquals("build/default.yaml must not be deleted/rebuilt on cold start", builtDefaultMtimeBefore, builtDefault.lastModified())
            assertEquals("build/rime_ice.table.bin must not be rebuilt on cold start", builtTableMtimeBefore, builtTable.lastModified())

            // Verify actual librime decoding works after fast-select cold start
            val snap = secondBridge.processKeyText("nihao")
            val candidateTexts = snap.candidates.map { it.text }
            assertTrue("Expected 你好 in candidates after fast-select cold start, got $candidateTexts", candidateTexts.contains("你好"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `Alternative deploy paths and syncDeploymentStateIfOperational clear Idle state`() {
        val tempRoot = Files.createTempDirectory("rime_state_sync_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            File(sharedDir, "default.yaml").writeText("schema_list:\n  - schema: rime_ice\n")
            File(sharedDir, "double_pinyin.schema.yaml").writeText("schema:\n  schema_id: double_pinyin\n  name: 自然码\n")

            val stub = TrackingStubRimeClient()
            val dm = RimeDataManager(sharedDir, userDir, stub)
            assertTrue(dm.deploymentState.value is RimeDeploymentState.Idle)

            // ensureBuiltInSchemaDeployedSync must promote Idle -> Ready
            assertTrue(dm.ensureBuiltInSchemaDeployedSync("double_pinyin"))
            val afterEnsure = dm.deploymentState.value
            assertTrue("ensureBuiltInSchemaDeployedSync must leave Ready state, got $afterEnsure", afterEnsure is RimeDeploymentState.Ready)
            assertEquals("double_pinyin", (afterEnsure as RimeDeploymentState.Ready).activeSchemaId)

            // Fresh manager sharing an already-deployed bridge must reconcile via syncDeploymentStateIfOperational()
            val dm2 = RimeDataManager(sharedDir, userDir, stub)
            assertTrue(dm2.deploymentState.value is RimeDeploymentState.Idle)
            dm2.syncDeploymentStateIfOperational()
            val afterSync = dm2.deploymentState.value
            assertTrue("syncDeploymentStateIfOperational must reconcile Idle -> Ready, got $afterSync", afterSync is RimeDeploymentState.Ready)
            assertEquals("double_pinyin", (afterSync as RimeDeploymentState.Ready).activeSchemaId)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `Custom schema import and reload preserve ext, tencent, and grammar model flags in Ready state`() {
        val tempRoot = Files.createTempDirectory("rime_ready_flags_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            File(sharedDir, "default.yaml").writeText("schema_list:\n  - schema: rime_ice\n")
            val cnDicts = File(sharedDir, "cn_dicts").apply { mkdirs() }
            File(sharedDir, RimeDataManager.FULL_DICT_MARKER_FILENAME).writeText("test-full-rime-ice-sha256")
            File(cnDicts, "base.dict.yaml").writeBytes(ByteArray(2_100_000) { 'a'.code.toByte() })
            File(cnDicts, "ext.dict.yaml").writeBytes(ByteArray(600_000) { 'b'.code.toByte() })
            File(cnDicts, "tencent.dict.yaml").writeBytes(ByteArray(1_100_000) { 'c'.code.toByte() })
            File(sharedDir, "wanxiang-lts-zh-hans.gram").writeBytes(ByteArray(64) { 1 })

            val stub = TrackingStubRimeClient()
            val dm = RimeDataManager(sharedDir, userDir, stub)

            val zipBytes = createMinimalCustomZip("demo_table", "演示码表")
            dm.importEnhancedSchemaPackageSync(ByteArrayInputStream(zipBytes))
            val afterImport = dm.deploymentState.value as? RimeDeploymentState.Ready
            assertTrue("importEnhancedSchemaPackageSync must emit Ready", afterImport != null)
            assertTrue("hasFullRimeIce must be preserved", afterImport!!.hasFullRimeIce)
            assertTrue("hasExtRimeIce must be preserved", afterImport.hasExtRimeIce)
            assertTrue("hasTencentRimeIce must be preserved", afterImport.hasTencentRimeIce)
            assertEquals("wanxiang-lts-zh-hans", afterImport.activeGrammarModelId)

            val afterReload = dm.reloadActiveEnhancedSchemaSync("demo_table") as? RimeDeploymentState.Ready
            assertTrue("reloadActiveEnhancedSchemaSync must emit Ready", afterReload != null)
            assertTrue("hasExtRimeIce must be preserved after reload", afterReload!!.hasExtRimeIce)
            assertTrue("hasTencentRimeIce must be preserved after reload", afterReload.hasTencentRimeIce)
            assertEquals("wanxiang-lts-zh-hans", afterReload.activeGrammarModelId)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test fun sogouPacksAreIndependentAndFailedDeploymentRollsBack() = runBlocking {
        val root = Files.createTempDirectory("sogou_packs_").toFile()
        try {
            val bridge = TrackingStubRimeClient(isNativeLoaded = true)
            val dm = RimeDataManager(File(root, "shared"), File(root, "user"), bridge)
            val scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY
            val layout = DoublePinyinLayout.FLYPY
            val packs = com.typefree.ime.ime.engine.SogouPack.entries
            val custom = File(dm.sharedDir, "cn_dicts/user_personal.dict.yaml")
            custom.parentFile!!.mkdirs()
            custom.writeText("---\nname: cn_dicts/user_personal\n...\n自选\tzi xuan\t2\n")
            for (pack in packs) {
                assertEquals("pinyin.sogou.com", pack.url.host)
                assertTrue(pack.url.isHttps)
                assertEquals(pack.title, pack.url.queryParameter("name"))
                val yaml = "---\nname: "+pack.table+"\n...\n键盘\tjian pan\t10\n"
                val state = dm.changeSogouPack(pack, yaml, scheme, layout)
                assertEquals("double_pinyin_flypy", state.activeSchemaId)
                assertTrue(dm.hasSogouPack(pack))
                assertTrue(File(dm.sharedDir, "rime_ice.dict.yaml").readText().contains(pack.table))
            }
            val first = packs.first()
            bridge.rejectNext = true
            assertTrue(runCatching { dm.changeSogouPack(first, null, scheme, layout) }.isFailure)
            assertTrue(dm.hasSogouPack(first))
            dm.changeSogouPack(first, null, scheme, layout)
            assertFalse(dm.hasSogouPack(first))
            assertTrue(packs.drop(1).all(dm::hasSogouPack))
            assertEquals(listOf("personal"), dm.listPinyinUserDicts())
            assertTrue(custom.readText().contains("自选"))
            assertTrue(runCatching { first.fetch(com.typefree.core.offline.OfflineMode.OFFLINE_ONLY) }.exceptionOrNull() is IllegalStateException)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `Pinyin dict import, removal, and restore preserve selected DoublePinyinLayout`() = runBlocking {
        val tempRoot = Files.createTempDirectory("rime_shuangpin_preserve_").toFile()
        try {
            val sharedDir = File(tempRoot, "shared").apply { mkdirs() }
            val userDir = File(tempRoot, "user").apply { mkdirs() }
            File(sharedDir, "default.yaml").writeText("schema_list:\n  - schema: rime_ice\n")
            File(sharedDir, "cn_dicts").mkdirs()

            val stub = TrackingStubRimeClient()
            val dm = RimeDataManager(sharedDir, userDir, stub)

            val sampleTsv = "自然码词条\tzi ran ma ci tiao\t1000\n"
            val (stem, importedState) = dm.importPinyinUserDict(
                sourceFileName = "my_zrm.tsv",
                inputStream = ByteArrayInputStream(sampleTsv.toByteArray(StandardCharsets.UTF_8)),
                currentScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY,
                doublePinyinLayout = DoublePinyinLayout.NATURAL
            )
            assertEquals("my_zrm", stem)
            assertTrue(importedState is RimeDeploymentState.Ready)
            assertEquals("double_pinyin", (importedState as RimeDeploymentState.Ready).activeSchemaId)

            val removedState = dm.removePinyinUserDict(
                stem = stem,
                currentScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY,
                doublePinyinLayout = DoublePinyinLayout.NATURAL
            )
            assertTrue(removedState is RimeDeploymentState.Ready)
            assertEquals("double_pinyin", (removedState as RimeDeploymentState.Ready).activeSchemaId)

            val restoredState = dm.restoreDefaultRimeDataSync(
                scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY,
                doublePinyinLayout = DoublePinyinLayout.NATURAL
            )
            assertTrue(restoredState is RimeDeploymentState.Ready)
            assertEquals("double_pinyin", (restoredState as RimeDeploymentState.Ready).activeSchemaId)
            assertFalse(
                "Must never revert Natural double-pinyin layout back to double_pinyin_flypy",
                stub.deployedHistory.contains("double_pinyin_flypy")
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `ComposeInputMethodService prevents zombie Recomposer and paused frame clock`() {
        val candidates = listOf(
            File("src/main/java/com/typefree/ime/ime/ComposeInputMethodService.kt"),
            File("app/src/main/java/com/typefree/ime/ime/ComposeInputMethodService.kt")
        )
        val composeImsSrc = candidates.first { it.isFile }.readText()
        assertTrue(
            "ComposeView must align disposal with WindowRecomposer detach cancellation",
            composeImsSrc.contains("ViewCompositionStrategy.DisposeOnDetachedFromWindow")
        )
        assertFalse(
            "ComposeView must not use DisposeOnViewTreeLifecycleDestroyed",
            composeImsSrc.contains("ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed")
        )
        assertTrue(
            "ComposeInputMethodService must inspect and recover cancelled WindowRecomposers",
            composeImsSrc.contains("ensureComposeRecomposerHealthy(") &&
                composeImsSrc.contains("Recomposer.State.ShuttingDown") &&
                composeImsSrc.contains("clearDeadWindowRecomposerLinks(")
        )
        assertTrue(
            "IME host container must self-heal lifecycle and recomposer on window visibility and touch",
            composeImsSrc.contains("override fun onWindowVisibilityChanged(visibility: Int)") &&
                composeImsSrc.contains("override fun dispatchTouchEvent(ev: MotionEvent?): Boolean")
        )
        val onWindowHiddenBody = composeImsSrc
            .substringAfter("override fun onWindowHidden() {")
            .substringBefore("override fun onDestroy()")
            .lineSequence()
            .filterNot { it.trim().startsWith("//") }
            .joinToString("\n")
        assertFalse(
            "onWindowHidden must NOT emit ON_STOP / downgrade to CREATED",
            onWindowHiddenBody.contains("Lifecycle.Event.ON_STOP") ||
                onWindowHiddenBody.contains("Lifecycle.State.CREATED")
        )
    }
}

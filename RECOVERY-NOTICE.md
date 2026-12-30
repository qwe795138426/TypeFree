# TypeFree — unofficial personal R6 recovery source (2026-12-30)

This is a modified Standard-only recovery candidate, not an upstream release or the 4.1.1 product. Based on personal R6 6582550e5571c0a9c8343a0473f91c851ff2a043 (4.1.0/145). Original credits, GPL v3 license, contributor terms and third-party notices remain in the source. See LICENSE, README.md, CLA.md and the applicable asset notices. No rights to proprietary tables or signing material are granted or required for the Standard source build.

Changes for this variant:

- gradle.properties identifies 4.1.0-r6-recovery/183. RimeDataManager.kt guards migration of packaged resources, grammar selection and user overrides; RimeDeployIdempotencyAndStateSyncTest.kt exercises synthetic recovery and retry.
- Removed the two withdrawn proprietary Xiaohe tables. FlypyEngineTest, V26GeminiLiveVaultAndSnippetsTest and InputEngineContractAndRimeTest carry the public missing-table handling from the integrated source e0373b90 (upstream 2cfb671), retaining R6 test cases. No proprietary assets should be supplied.

Build Standard only with JDK 17, the project Android SDK/NDK and Gradle wrapper: `:app:assembleStandardRelease -PusePrivateDict=false -PTYPEFREE_APP_ID_SUFFIX=`. A build is not install authorization. The build script may default to debug signing; never use that as a recovery signature. For distribution preserve corresponding source, modification notices and license terms.

183 is intended only for an independently verified same-package, same-signing-identity update from 182. Do not uninstall, clear data or force a downgrade. After installing 183 the next forward update must be rebuilt with a higher unused versionCode (at least 184). Native data compatibility and device upgrade require separate verification.

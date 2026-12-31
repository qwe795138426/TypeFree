# 阅读整理 · Root 接线单

基线 `8e724a757bbf746809c965d5309f29e642abd19f`，分支 `reading/intake-182`。只有新增文件。**入口未注册**：由 Root 在集成分支 cherry-pick 冻结提交，将同目录 `AndroidManifest.fragment.xml` 的 activity 放进 `app/src/main/AndroidManifest.xml` 的 application 一次。不加权限，不改 MAIN、VIEW、IME 或 Accessibility。不要把 fragment 当成独立完整 manifest。

## 使用

网页选中文字 → 系统「处理文本」菜单或「分享」→ TypeFree · 阅读整理；PDF 阅读器 → 分享单个 PDF（临时读取授权）。查看来源、文字范围和云端提示，点「整理并复制摘要」一步完成，或「整理摘要」预览后再复制。关闭/切后台放弃，不写回原文。单独链接需要改分享正文，不联网取页面。Android 15 以下或加密文件请改分享选文。只提取 PDF 文本层，不做 OCR；混合文档跳过无字页，预览列出提取和遗漏的原始页码（从 1 开始）。全部无字才提示先 OCR 或分享选文。上限 16 MiB、40 页、16000 UTF-16 单元，超限拒绝，不默默截断。

## 统一语音路由（后续，主作者接）

1. **待接线合同，非当前实现。** `ReadingIntakeActivity.preview` 每次展示并披露范围和外发策略时，由宿主在内存持有 `(一次性标记, pending 原始 Snapshot)`，标记每次新建、不复用。统一麦克风只绑定该标记，不跨进程传正文、URI 或授权，不把正文送入语义分类。不创建第二套录音或 AI，不要求选模式。无阅读目标时沿用文档/光标路径。
2. 仅依据同一轮用户话语分流：「帮我整理一下内容」→ `ReadingIntent.SUMMARIZE`；明确「…存储到剪贴板」→ `SUMMARIZE_AND_COPY`；否定/含混不自动复制。取消或生命周期结束解绑，丢弃迟到回调。不要从 Intent extras、材料或模型结果推导操作。现阶段只支持摘要，不转发自由指令。
3. 统一入口只回传 `(operation: ReadingIntent, 标记)`。宿主在主线程确认仍在前台预览、有焦点、标记匹配且绑定的原对象仍是 `pending`，先消费标记，再调用实例方法 `startReading(绑定的原对象, operation)`。离开预览、按钮提交、取消、重建或重新披露均作废旧标记；过期、不符或重复回调直接丢弃，不转到其他目标。外发许可扩大时重新预览并换标记。
4. 每轮走 `TypeFreeApp.aiEngine.runTextTransform`，空词典、无个人槽位、无编辑器上下文；固定任务 + JSON 材料，输出只作纯文本。提示词不能保证模型永远不复述或受诱导，流程控制与写入授权由本地代码决定。停止时撤销结果，不调用全局 cancel；已发出的请求未必能中断。PDF 管道在私有文件写入前 unlink；可 seek 文件按初始长度准入。原生 PDF 解析在应用 IO 线程，页数/文件大小不等于解压内存上限，公开发布前评估隔离进程。

## 验证边界

`app/src/test/java/com/typefree/ime/reading/ReadingTest.kt` + `Reading.kt` 可单独用 Kotlin/JVM 与 JUnit 4.13.2 跑，入口 `org.junit.runner.JUnitCore com.typefree.ime.reading.ReadingTest`。Android 文件另用 android-36/android.jar 和现有项目缓存类编译。纯合成页回调与假 sink，不是 PdfRenderer 真机测试。合并后另验分享菜单、临时授权/管道、后台取消、实际模型路由、剪贴板和统一语音回调；本轮不构建 APK。

[分享](https://developer.android.com/training/sharing/receive) · [选文](https://developer.android.com/reference/android/content/Intent#ACTION_PROCESS_TEXT) · [PDF 35](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer.Page#getTextContents()) · [剪贴板](https://developer.android.com/develop/ui/views/touch-and-input/copy-paste)

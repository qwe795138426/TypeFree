# 阅读整理 · 一体候选 185

入口已在 app/src/main/AndroidManifest.xml 注册，AndroidManifest.fragment.xml 仅供比对，不要重复添加。基于 4417429（统一语音）和 75e92de（授权分享与 PDF 页码披露）合并；没有新增权限、抓屏或第二个录音器。

## 使用

选中正文 → 处理文本或分享纯文本；或从阅读器分享单个带临时读取授权的 PDF → TypeFree · 阅读整理。核对预览范围和外发说明，在预览的输入框使用 TypeFree 原麦克风说「总结」「帮我整理一下内容」「总结并复制」或「整理并存储到剪贴板」。也可按整理按钮。普通话语仍写入输入框、可继续修改，笔记不并入分享材料；PROCESS_TEXT 不回写源选区。只有明确复制的摘要请求或手动复制按钮才能写剪贴板。关闭、切后台放弃；仅分享链接不会联网抓取页面。

PDF 需 Android 15+，最多 16 MiB、40 页、16000 UTF-16 单元，不截断；空白/扫描页跳过并列出原始页码，全部无字建议 OCR。旧版系统、加密或无法读取时请改分享选文。PDF 在应用 IO 线程使用原生 PdfRenderer，输入大小不是解压内存上限。

## 边界与交接

- 预览与 IME 同一默认进程。正文只在宿主，EditText.privateImeOptions 仅带随机字段提示，不是授权。IME 同包检查后在录音开始取得对象标记，最终识别时核对录音代次、输入连接、会话和焦点。ReadingPreview 在主线程校验标记和原始 Snapshot 身份，先消费再同步分发。每次预览重建、焦点变化、手动操作、取消和新录音撤销旧标记；过期阅读命令不转成编辑文字。
- 预览使用原录音、预览和转写，避免流式命令提前写入或被快捷口令/润色改写。只对本轮最终原话做本地整句匹配，材料、Intent、模型和笔记不参与操作选择。无阅读授权时走原文档路由。
- 同一个 ReadingRequest.generate 调用现有 runTextTransform；固定任务、JSON 材料、空词典、无个人槽位。许可扩大须重新预览。模型不能决定复制；失焦取消请求，已发出的请求不保证能撤回。前台有效结果才可写敏感纯文本剪贴板。
- 输入文档的候选追问直接使用已匹配范围，不重构礼貌前缀。局部只编号可见候选，整篇段落位置仍须完整原文。原文、偏移、选区或焦点变化后不能沿用上轮答案。

## 验收

阅读纯逻辑 ReadingTest，统一管线合成回放 ReadingVoiceTest，文档追问 SpokenChoiceTest 与 ContinuousStartTest。模型传输在 DNS 前拦截，剪贴板为内存 sink。定向 Kotlin/Compose 编译和源 Manifest 核对不代替设备验证。云端经独审许可后再运行 :core:test、:app:testStandardDebugUnitTest、:app:assembleStandardDebug，核对合并 Manifest、版本及制品。另获授权后才做系统分享菜单、真实临时 URI/管道、PDF 渲染、焦点、无障碍、重录和前台复制验收。

# 角色 C 交接（阶段 1）

- 分支：v024/c-perf    最后代码提交：3a49aa8（本文件随其后一个提交入库）
- 提交明细：
  - `1fbb523` T4.1+T3.2+T3.3 行模型（TranscriptModel.kt + 两个测试文件）
  - `d8f5db6` T3.1+T3.5+T3.8（Transcript.kt + ChatScreen.kt）
  - `89a5a09` T3.4+T3.9（WorkLog.kt + HighlightCodeBlock.kt）
  - `3a49aa8` T3.3 create-then-edit 合并 bug 修复 + 钉测

## 完成

- **T4.1 活动状态判定**：`internal fun ChatItem.isActiveTool()`（pending 或 in_progress 的 Tool）新增于 TranscriptModel.kt；三个调用点统一改用它（Transcript.kt WorkRow 的 lastTool、WorkLog.kt ToolLogRow 的 running、ToolGroupRow 的 running）。`runningDetail` 改为只看**最后一轮**的 body：最新活动工具的标题优先，否则最后一条非 transport 条目是 Thought → "思考中"、是 Agent → "回复中"；transport 横幅不参与判定（重连横幅不再把标签打空）。WorkRow 的 currentStep 同步跳过 transport 横幅。测试：TranscriptModelTest 的 6 个新用例，含钉住的"上轮残留 in_progress + 本轮只有 pending → 显示本轮 pending 标题"。
- **T3.2 diff 统计预计算**：`Turn.diffStats`/`Turn.filesChanged` 改为构造属性，在 `buildTurns`（Default 线程）算好，删除 `by lazy` 与 `diffStatsOf`。新增全局 `DiffStatsCache`（键 = 两侧文本 hashCode + 长度，**不持有文本引用**，LRU 512 条）；`buildTurns` 里顺带预热每个原始 diff 的统计，DiffCard 在主线程只读缓存/字段，不再数行。测试：TranscriptPerfCTest 的 lineStats 三个用例 + TranscriptModelTest 的 3 个 turn 级用例。
- **T3.3 会话级 diff 缓存复用**：`buildSessionDiffs` 的每文件合并统计全部走 `DiffStatsCache`，内容未变的 diff 不再重扫行。测试：TranscriptPerfCTest `rebuild with only the last diff changed rescans one entry` —— 200 个 diff 只改最后一个，断言只重算 1 个（计数桩）。**偏差说明**：spec 还写了"合并结果按 turn 缓存"——未做，理由见下"契约变化/偏差"。
- **T3.4 DiffBody 缓存键**：`produceState` 的键从 (memoKey, path, 两侧长度) 改为 (memoKey, diff) —— diff 是 data class，相等性覆盖 path + 两侧全文，同长度不同内容必然重算（比内容哈希更强，无碰撞）。`computeDiffRows`/`DiffRow`/`DiffKind` 改 internal 供测试。测试：TranscriptPerfCTest `computeDiffRows reflects same-length content changes`（"line2"→"lineX" 同长度替换，断言出现对应 DEL/ADD 行）。
- **T3.1 tail 不下传重组整页**：ChatScreen 改为 `val tailState = vm.streamingTail.collectAsState()`（不再 `by` 解包——那本身就是根部的一次读取）；Transcript 签名改收 `tail: State<ChatItem?>`。行内读取规则：只有 `row.itemId == model.lastItemId` 的 User/Body 行才读 `tail.value`；WorkRow 只在 `turn.work.lastOrNull()?.id == tailItemId` 时读（tail 按构造必为模型最后一条；是工作条目时必属末轮末尾）。其余行完全不碰这个 state。`detectPreviewPort` 改为点击时读 `tailState.value`（事件处理器，不订阅）。验收依赖 Layout Inspector，手测步骤见下。
- **T3.5 计时叶子组件**：新增 `internal fun LiveElapsedText(startedAtMs, style, color)`，`elapsed` state 只在它内部读取，`fontFeatureSettings = "tnum"`；WorkRow 删掉自己作用域里的 elapsed/LaunchedEffect。 shim 视觉不变（"工作中 · " 与计时在同一 steppedShimmer Row 内）。
- **T3.8 回放不拉回底部 + 展开稳定键**：ChatScreen 自动滚动加门 `model.itemById[id]?.isReplay != true`——只有非回放的新 User 条目才滚到底（SessionStore 回放条目确实带 isReplay=true，已核实 3444/3751 行）。`expandedWork` 改键为 `Turn.stableKey`：`"u<userText.hashCode()>#<同文本出现序号>"`（ChatItem 无协议级消息 id，按 spec 用回退方案；无 user 条目的轮次回退 `"k<key>"`——系统横幅轮次几乎不携带可展开工作）。测试：TranscriptModelTest 3 个用例（重放后键相同、同文本按序号区分、无 user 回退）。注意：滚动位置本身靠 LazyColumn 的 index 钳制近似保持（回放后所有 LazyColumn key 都变，key 查找必然失败），spec 修法两项均已落地。
- **T3.9 流式代码块不做高度动画**：`CodeBlockDefault` 的 `animateContentSize()` 改为条件挂载 + `LocalMotion.current.spatial()` 规格。判定用增长检测而非 completeCodeBlock：上一帧的 `code` 放在**非快照**的 `PrevCodeRef` 里（快照 state 的追赶写入会让每个 chunk 多重组一次），`code` 变了的帧不挂动画；用户切自动换行/展开收起时 `code` 没变，照常弹性动画。验收依赖手测，步骤见下。

## 跳过 / 未复现

- 无。T3.4 标的是【疑似】，但长度键的代码路径确凿存在（`diff.oldText?.length`/`diff.newText.length` 作 produceState 键），按修复处理并用测试钉住。

## 契约变化

- **C4 偏差**：`ToolDiff` 在 SessionModels.kt（B 的文件），不能直接加字段。三个字段以 `internal fun ToolDiff.lineStats(): ToolDiffStats`（TranscriptModel.kt）形式提供——`ToolDiffStats(added, removed, oldLines, newLines)`，缓存支撑、buildTurns 预热，消费者读到的必是热缓存。E/F 请用 `diff.lineStats()` 而不是找 ToolDiff 的字段。阶段 3 如需要可把字段挪进 ToolDiff 本体（改 SessionModels.kt 时无冲突窗口）。
- **Turn.diffStats 语义变化（需主代理裁决）**：修复前是**所有原始 diff 的多集计数直接累加**（毛量，同一文件反复编辑会重复计数）；现在是**按文件合并后的净量**（首个 oldText → 最新 newText），与 review sheet 同一套数字。净量与"它打开的审查 sheet"一致、和 filesChanged 语义自洽，我认为是对的；若要回退成毛量，改 `mergedDiffStats` 一处即可（TranscriptModelTest 有两个用例钉着净量）。
- **顺带修掉的存量 bug（create-then-edit 合并）**：`mergeByPath` 原来的 `(prev?.first ?: d.oldText)` 在"文件本轮新建（first=null）又被再次编辑"时会把第二次编辑的 oldText 错误采纳进合并结果——净创建变成幻影编辑，review sheet 与 turn pill 都会少算新增行。已修（`if (prev != null) prev.first else d.oldText`）并用 `create then edit in one turn merges as net creation` 钉住。影响面：review sheet 对此类文件现在显示全文件新增——这才是正确的净语义。
- **T3.3 偏差**：未做"按 turn 缓存合并结果"。理由：重算的昂贵部分是逐行扫描（O(内容)），已全量缓存；剩下的合并是 O(diff 数) 的引用拷贝与小对象分配，在后台线程每次重建约几十微秒，且缓存合并结果会把文件文本钉在缓存里（spec 自己要求键不得钉文本）。spec 钉住的测试（200 diff 改 1 个 → 只重算 1 个）按计数桩通过。如主代理评审认为必须做，建议以 turn diff 列表的内容哈希为键、LRU≤16。
- C5 完全符合：`isActiveTool()` 与末轮 `runningDetail` 均已落地，E/F 可直接消费。

## 需要主代理处理

1. **手测验收（模拟器，子代理无权使用）**：
   - T3.1：长会话流式输出时用 Layout Inspector 看重组计数——应只有正在流式的那一行在重组，ChatScreen 根部与其他行为 0。
   - T3.5：Layout Inspector 应只看到 LiveElapsedText 每秒重组一次，WorkRow 整体不动。
   - T3.8：往上翻到历史中段，拔网/断线触发 needLoad 重放 → 列表不应拉回底部，展开过的 WorkRow 仍展开。
   - T3.9：让 agent 输出一段 200 行代码，流式期间条目不应橡皮筋/裁切；每个 chunk 只测量一次。
   - T3.2：主线程 trace 里应搜不到 diffStats/diffStatsOf 的计算。
2. **C4 字段归位（可选，阶段 3）**：如评审要求 ToolDiff 本体带 `added/removed/oldLines`，需在无冲突窗口改 SessionModels.kt；目前 lineStats() 完全够用。
3. **E 的依赖提醒**：E 做 T4.2 行模型时会重写 RowKind/buildTranscriptModel——注意保留 `Turn.diffStats`/`filesChanged`/`stableKey` 三个构造属性与 `buildTurns` 里的缓存预热行；`runningDetail` 的末轮语义（C5）不要回退。
4. **T3.3 偏差裁决**：见上"契约变化"，若认定必须按 turn 缓存合并结果，需要在合并后补做。

## 验证

- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest` —— BUILD SUCCESSFUL（最终一轮 20s）。
- 测试计数：TranscriptModelTest 16/16 通过（含原有 3 个），TranscriptPerfCTest 7/7 通过；全量 testDebugUnitTest 无失败。
- Gradle 槽位：先后用 gradle-2、gradle-1，均已释放。

# 角色 E 交接（批 4：T4.2–T4.4）
- 分支：v024/e-activity    最后提交：见下方"验证"（提交哈希以分支头为准）

## 完成

- **T4.2 行模型——运行中轮次展开成逐步的行**（`TranscriptModel.kt`）：新增 `RowKind.WorkHeader(turnKey)` / `WorkStep(turnKey, entryKey, newest)` / `WorkOlder(turnKey, hidden)`；`LIVE_STEP_CAP = 40`；`TranscriptModel.workEntryByKey` 装载已发射的步骤条目（行只带标量 key）。`buildTranscriptModel` 新增参数 `collapsedLiveTurns: Set<Long>`、`showAllLiveSteps: Set<Long>`（默认空，已有调用方零改动）。`emitLiveTurnRows` 按 `turn.body` 原始时间序分段：连续工作项段逐段 `groupWorkEntries`、Agent 正文等非工作项照常 `Body`、transport 横幅仍钉在轮次底缘；反序 add（rows 是反向列表），WorkHeader 最后 add 落在段顶。`newest=true` 只给时间序最后一条工作条目（正文在其后不受影响）。条目数 >40 且未 showAll 时，折叠线 WorkOlder(hidden=K) 插在最旧可见步的正上方；`WorkStep.entryKey`：Step=`"s<item.id>"`、ToolGroup=组自带 key。**已结束轮次保持单个 `RowKind.Work`**，collapsedLiveTurns 命中的 live 轮次也回落成 `Work(live=true)` 紧凑行。
- **LiveTurnViewOptions**（新文件 `ui/LiveTurnViewOptions.kt`）：按 sessionId 隔离的 `MutableStateFlow<Options(collapsedLiveTurns, showAllLiveSteps)>`。ChatScreen 直接写（头部点按折叠/展开、"更早 K 步"解封），SessionStore 的模型 combine 读——不经 VM 往返。`release(sessionId)` 挂在 `SessionStore.drop()`（turn key 是 item id，回放后再生成，旧选项本就失效，顺带防 map 泄漏）。
- **SessionStore**（仅限 combine/调用处 + drop）：combine 第 5 流 = `LiveTurnViewOptions.flow(sessionId)`（含 distinctUntilChanged——Options 是 data class）；`rebuildModel` 透传两个 set 进 `buildTranscriptModel`；tail 快速路径不受影响（Options 相等比较先于它）。
- **T4.3 渲染**（`Transcript.kt` + `WorkLog.kt`）：
  - LazyColumn key：`WorkHeader` 与已结束 `Work` 共用 `"w${turnKey}"`（contentType 同为 `"work"`）——回合结束头部原地变折叠行；`WorkStep`=`"ws${turnKey}:${entryKey}"`，contentType 按类 thought/edit/exec/tool/group；`WorkOlder`=`"wo${turnKey}"`。
  - WorkStep/WorkOlder 的 `animateItem`：`placementSpec = motion.spatial()`、`fadeOutSpec = motion.exit()`（其余行维持 B5 不位移规则）。
  - **WorkStepRow 抽出**（`WorkLog.kt`，internal）：`WorkStepRow(entry, live, newest, …)` 同时供 live 单步行与已结束 `WorkLogColumn` 使用，两处方渲染完全一致。`expandedDetails` 提升为参数——live 行用 `rememberSaveable(entryKey)` 的独立 map（滚出再回状态保留），WorkLogColumn 传列级 map（驱动 relaxed 高度）。
  - **思考行**：标题固定"思考"+单行预览（原来预览内联"思考 · <40字>"）；live 仅 `newest` 显预览并带 steppedShimmer，已结束每步都显。预览↔展开体都用 `motion.expandIn()/collapseOut()` 成对切换，去掉了 animateContentSize 嵌套（M2）。
  - **工具行**：`isActiveTool()` 标题加 steppedShimmer；chevron 统一为右指基形 + 0→90° + `motion.fast()`（原 KeyboardArrowDown 0→180，D/M23 的统一规约在本文件补齐）；详情展开改 `motion.expandIn()/collapseOut()`。
  - **ToolGroupRow**：`expanded` 改 `rememberSaveable`（live 组滚出再回不丢折叠态）；chevron 同步统一。
  - **DiffCard**：头部可整体折叠（`rememberSaveable(memoKey, diff.path)`，chevron 0→90 + fast，内容 expandIn/collapseOut）；DiffBody 的"展开 · N 行"改 rememberSaveable；`onBodyExpand`/`onDetailExpanded` 链路打通（见下 settle 保持）。
  - **头部行**：`⌄ 工作中 <LiveElapsedText(T3.5)> · 第 <RollingNumber> 步 · <TurnDiffStatPill>`；收起态（compact live 行）仍是单 WorkRow 外观；label 用 `AnimatedContent(motion.swap())` 在"工作中 …"↔"工作了 X · N 步"间原地切换。
  - 新 live 轮次尚无步骤时，ThinkingShimmerRow 挂在头部下方；`awaitingFirst` 判据含 subagents（有子代理卡时不算空等）。
  - **stickToEnd 初值改 `live`**：已结束日志仍停顶部（阅读序），live 日志钉尾跟新步。
  - **自动跟随**：未加任何 scrollTo——reverseLayout 底部锚定，新步骤自然出现在底部。
- **T4.3 settle 保持**（`ChatScreen.kt`）：`liveDetailExpanded: MutableMap<Long, Boolean>`（按 sessionId remember）；任何 live 行详情被展开（思考/工具详情/组展开/DiffCard 头折叠或"展开 N 行"）经 `onLiveDetailExpanded(turnKey)` 记录；`LaunchedEffect(ui.running)` 在 running→false 时把命中的轮次写入 `expandedWork[stableKey]`——结束后该轮保持展开（T3.8 的 replay-stable key 语义不变）。
- **T4.4 性能**：
  - 每步独立 Lazy item（模型行即独立条目，天然满足）。
  - **tail 只影响本行**：WorkStep 行仅当 `base.hasItem(lastItemId)` 才读 `tail.value`（`hasItem`/`withItem` 私有扩展覆盖 Step 与 ToolGroup 两种形态）；liveSteps 模式下头部行只需要步数，彻底不订阅 tail（收紧了 `!liveSteps` 的读门）；新增 chunk 只重组持有 tail 的那一行。
  - **DiffLines 去 IntrinsicSize**：行高固定 `codeStyle.lineHeight`、2dp 类型条改 `drawBehind` 画在行左缘（不再 `fillMaxHeight`）；Column 去掉 `IntrinsicSize.Max` 预测量；分隔符"⋯"改固定高 Row + 数字列宽 Spacer。
  - diff 计算/统计在后台线程（批 3 既有，未动）。
- **TranscriptModelTest**（+~195 行）：cap 折叠（45 步→1 个 WorkOlder(hidden=5)+40 个 WorkStep）、showAll 解封、collapsedLiveTurns 回落成单 Work(live=true)、步骤/正文时间交错序、transport 钉底缘、settle 后行型回到 Work(live=false)、`workEntryByKey` 装载/newest 唯一性、跨重建 key 稳定。**24 tests, 0 failures**。

## 跳过 / 未复现

- **200 步 P90 ≤ 8ms**（T4.4 验收）、**视觉对照截图 activity-\*.png**（4.5 验收）：需 120Hz 设备/模拟器，子代理不可实测——手测步骤列入下方"需要主代理处理"。
- **M23 的 WorkLog 小项余项**：`entries.forEach` 加 `key(entryKey)`+FreshEntry、Step→Group 瞬切换 AnimatedContent【疑似】——属 D 批次清单；本文件已顺 M23 完成了"chevron 统一"与动效 token 化（tween(200) 与裸 expandVertically/fadeIn 已全部换 `fast()`/`expandIn()/collapseOut()`），其余未动。
- **已结束轮次思考行外观微调**：预览从内联"思考 · <40字>"改为独立一行（与 WorkStepRow 视觉一致所要求）——有意为之，如验收嫌密度下降可回退 `showPreview` 参数。

## 契约变化

- **`buildTranscriptModel` 签名扩展**：`subagentTurnIds` 之后追加 `collapsedLiveTurns`、`showAllLiveSteps`（均默认 `emptySet()`）——**目前仅 SessionStore 调用；F 若有调用需知会**。
- **`TranscriptModel.workEntryByKey`**：新字段，默认空 map。
- **`WorkStepRow`**（WorkLog.kt，internal）：新增共享组件；`WorkLogColumn` 行为变化点 = stickToEnd 初值 live + 每步改走 WorkStepRow + chevron/展开 token 统一。
- **`DiffCard` 新增可选参** `onBodyExpand`、**`ToolGroupRow`** 新增 `onDetailExpanded`、**`ThoughtLogRow`** 新增 `showPreview`/`active`、**`ToolLogRow`** 新增 `onDetailExpanded`——全部有默认值，外部调用方零改动。
- **`LiveTurnViewOptions`**：新对象，`flow(sessionId)`/`toggleCollapsed`/`showAll`/`release`；store 的 drop 已接 release。
- **SessionStore.drop()** 末尾多一行 `LiveTurnViewOptions.release(sessionId)`——回归注意：已删除/重建的会话其 live 视图选项随之清空（合理：turn key 不稳定）。

## 需要主代理处理

1. **4.5 验收（需设备/模拟器）**：
   - 运行中轮次视觉对照 4.1 示意，截图存 `docs/v0.2.4/screenshots/activity-*.png`：头部"⌄ 工作中 m:ss · 第 N 步 · +A −R"、思考行仅最新带单行预览、活动工具行 shimmer+转圈、正文按时间穿插在步骤间、transport 横幅钉在轮次底缘。
   - 200 步回合在 120Hz 设备滚动，P90 帧耗时 ≤ 8ms（附录 A 方法）；同时观察 >40 步出现"更早 K 步 ›"，点击后全部展开。
   - 结束瞬间无跳动：头部原地变"工作了 X · N 步"，步骤行淡出归位；点头部可在"逐步 ↔ 紧凑"间往返。
   - session/load 回放的历史轮次全部为折叠已结束样式。
   - pending→completed 直跳的工具能看到步骤行（T4.1 已由 C 修，此处回归）。
   - **settle 保持**：运行中展开某步思考详情/DiffCard，回合结束后该轮应自动处于展开态。
2. **PreviewSheet 端口探测**（D 文件，未动）：`detectPreviewPort` 只扫 Body/User 行；live 模式下工具输出里的端口不可达（WorkStep 需查 `workEntryByKey`）。settled 时代本也不扫工作项，无回归；如需增强可顺手加。
3. **F 知会**：`buildTranscriptModel` 签名已扩展（默认参数兼容）；`TranscriptModel.workEntryByKey` 可用。
4. 无新增依赖、无 Gradle 改动、无签名文件接触；MotionScheme 未改（C6 遵守）。

## 验证

- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest`——BUILD SUCCESSFUL（多轮）。
- `TranscriptModelTest`：24 tests, 0 failures（`TEST-com.devingo.app.TranscriptModelTest.xml`）。
- 其余既有测试（SessionStoreBaseline/Replay/Queue/Cancel/PromptSize/Motion_D/TranscriptPerfC/TranscriptSteerLabel 等）同轮全绿，无新增 warning（仅 Transcript.kt:1718 存量 KeyboardArrowRight 弃用告警，非本次改动行）。
- 纯 UI/动效与帧耗时无法单测，手测步骤已全部列入上方"需要主代理处理"。

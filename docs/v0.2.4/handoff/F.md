# 角色 F 交接（批 6 · 实时活动/通知卡）
- 分支：v024/f-live    基线：v024/stage1 (29eecdc)

## 完成

- **T6.2 turnStartedAt 计时链（C1）**：`AcpEvent.TurnRunning` 新增 `startedAt: Long?`（wire `startedAt` 缺省 null → 旧 bridge 兼容）；`AttachResult.turnStartedAt: Long?`；`SessionUi`/`UiState` 新增 `turnStartedAtMs`。SessionStore 新增 `@Volatile hubTurnStartedAtMs`：`onTurnRunningSignal(true)` 记录、`markAttached`/`finishLoad` 在 `!turnSignalSinceAttach` 时播种、`onDisconnected` 与 cancel watchdog 清零；`refreshRunning` 上升沿 `activeTurnStartMs` 优先取 hub 值，`_ui.turnStartedAtMs` 镜像（running 时为 hub 值、否则 0）。**`markAttached`/`finishLoad` 的 `attached = true` 移到 `refreshRunning()` 之后**——让 `_ui` 的"attach 落定"事件先于/同于 running 恢复到达观察者。`ConnectionManager.loadInto` 透传 `r.turnStartedAt`；`onSocketDropped` 把 `_conn` 状态（reconnecting）的翻转**移到 `stores.onDisconnected` 之前**，保证断线引起的 running 下降沿在 combine 里必看到 reconnecting=true。
- **watchStore 边沿逻辑**：上升沿 `turnStart = u.turnStartedAtMs ?: (droppedMidTurn ? 保留 : now)`；下降沿 `reconnecting==true` 时不标 finished、记 `droppedMidTurn`（旧 bridge 沿用本地起点的唯一窗口）；`u.attached && !reconnecting` 时清 `droppedMidTurn`（attach 落定未恢复 = turn 真的结束了，防陈旧起点漏进下一条 turn）。
- **T6.3 LiveSummary（C7）**：新文件 `LiveSummary.kt`——`LiveSummary` 数据类 + `liveSummaryOf(model, queued)` 纯函数（action=最后一个 active tool 标题/思考中/回复中；steps=live turn work 数；filesChanged/added/removed 直接取 Turn 预算字段；plan 进度取最后 Kind.Plan 的 planEntries，完成判定与 PlanCard 同规则；errorSummary=最后 Kind.Error 首行 ≤80 字符）。`LiveStatus` 新增全部字段（均有默认值）；`deriveLiveStatus` 改签名：加 `summary: LiveSummary`（插在 runningDetail 后），Working.detail=action、Done detail="已完成 · 用时 m:ss · N 个文件 +A −R"、Failed detail="失败：err"；NeedsPermission/NeedsInput 也带 steps/queued。函数改 `internal`（LiveSummary 是 internal）。watchStore combine 扩为 5 路（ui×queuedPrompts 预并），`liveSummaryOf` 在 combine lambda 里算、`.flowOn(Default)` 移入该链。
- **T6.4 分层卡**：Working — 标题=会话名（原"Devin 正在工作"改 sessionTitle）、正文=action、`setSubText("第 N 步 · +A −R · 排队 Q" 按需拼装)`、`shortCriticalText`="D/T"（有计划）或"工作中"；androidx.core=**1.18.0 ≥1.16 支持 `ProgressStyle.Segment`**，有计划 → `List(planTotal){Segment(1)}`+`setProgress(done*100/total)`，无计划 → indeterminate（无回退分支必要）。Failed 加 `setSubText("用时 m:ss")`。extras 全量往返：ACTION_UPDATE 读写新增 EXTRA_ACTION/STEPS/FILES_CHANGED/ADDED/REMOVED/PLAN_DONE/PLAN_TOTAL/PLAN_CURRENT/QUEUED/ERROR_SUMMARY/FINISHED_ELAPSED，START_STICKY 重启还原同一卡片。
- **T6.5 按钮**：删除重复"打开" action（REQ_OPEN 一并删）。Working 加"停止"→ `PermissionActionReceiver.ACTION_STOP_TURN`（复用已注册 receiver，**无需 manifest 变更**；requestCode=REQ_STOP_BASE+sessionId.hashCode()）→ `store.cancelTurn()` + goAsync 等 running 落边后重建聚合卡；store 不存在时退回开 App。Done && filesChanged>0 加"查看改动"→ MainActivity intent 带 `SessionService.EXTRA_OPEN_REVIEW`（公开常量）+EXTRA_SESSION_ID；MainActivity 新增 `pendingNotifReviewSession`/`notifReviewHandler`（onCreate/onNewIntent/onDestroy 三处对称）；`ChatViewModel` 新增 `reviewOpenRequests: SharedFlow<Unit>` + `requestReviewOpen()`。
- **T6.6 聚合行元数据**：`activity_line_N` 格式扩为 `"status\ttitle\tproject\tmeta"`（第 4 段）；`rowMeta`：Working="action · 第 N 步 · D/T"、Done="N 个文件 +A −R"、其他空；`ActivityRow.meta`、`activityRows` split limit 3→4（3 字段旧行兼容 meta=""）；行渲染 meta 与 project 同 dim 尾缀。extras 是字符串 → START_STICKY 可还原。
- **T6.7 节流**：保持 distinctUntilChanged+debounce(300)；watchStore 每条 SessionStatus 链新增 `throttleVolatileEmissions(1s)`（ConnectionManager.kt 文件尾，internal 供测试）——仅 volatile 字段（action/steps/added/removed/filesChanged + Working 态的 detail）变化的更新每秒最多 1 次、latest wins 带 trailing；非 volatile（state/permission/plan/queue/title）立即通过。

## 契约变化

- `deriveLiveStatus` 签名新增 `summary` 参数（runningDetail 保留、当前未用——胶囊侧仍可读它）；改 internal。
- `activity_line_N` 多一段（向后兼容：3 段旧行照解析）。
- `SessionService.EXTRA_OPEN_REVIEW` 公开常量；`ChatViewModel.reviewOpenRequests` 是 F 与 ui 的接缝。
- UiState/SessionUi 新增 `turnStartedAtMs`（0=无 hub 值）。

## 需要主代理处理

1. **ChatScreen 打开 review sheet**：`vm.reviewOpenRequests.collect { reviewRequest = ReviewRequest.Session() }`（ui/ChatScreen.kt ~144 的 `reviewRequest` state；`ReviewRequest` 在 ui/diff/ReviewSheet.kt）。通知"查看改动"已把会话路由到目标 session 后再发信号。
2. **通知 UI 无法单测，手测清单**：
   - Working 卡：标题=会话名、正文=当前动作、第三行"第 N 步 · +A −R · 排队 Q"、胶囊 chip="3/7"（有计划）/"工作中"、有计划时分段进度条（API 36 原生，低版本 compat 行为）、chronometer 从 hub startedAt 起算。
   - "停止"按钮：后台取消该会话 turn，卡片转 Done 不打开 App（锁屏可操作）。
   - Done 卡："已完成 · 用时 m:ss · N 个文件 +A −R"，有 diff 时"查看改动"→ 进会话直接弹 review sheet。
   - Failed 卡：正文"失败：首行原因"、第三行"用时 m:ss"。
   - 断网重连：Working 卡转 Reconnecting，重连后计时**不重置**（新 bridge）；旧 bridge 无 startedAt 字段时计时沿用本地起点。
   - 聚合卡：每行 dim 尾缀含 action/第 N 步/D/T；hero 为 Working 时"停止"作用于 hero 会话。
   - 进程杀后 START_STICKY：卡片各字段还原（extras 往返已全量覆盖）。
3. **隐患提示**：`throttleVolatileEmissions` 用 `System.currentTimeMillis()` 墙钟 + transformLatest delay——虚拟时间测试只验证了"合并/latest/trailing"语义，真实 1s 节奏需真机观察。

## 验证

- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest` — BUILD SUCCESSFUL，92 tests 全绿。
- 新增 `TurnStart_FTest`（7 例：marker startedAt→UiState、false 清零、断连→attach 连续计时、attach 窗口内 marker 优先、finishLoad 播种、旧 bridge 无字段本地兜底×2）。
- 新增 `LiveSummary_FTest`（11 例：action/steps/queue、思考中/回复中、plan 进度、errorSummary 首行、deriveLiveStatus Working/Done/Failed 分层、聚合行 4 段 meta、3 段旧行兼容、throttle 合并/立即/trailing、空模型）。
- 无 Gradle/manifest/ui/bridge 改动；新增 receiver action 复用已注册的 PermissionActionReceiver。

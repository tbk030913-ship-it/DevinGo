# DevinGo v0.2.4 实施文档

> 交给编码代理执行。**按第 2 节的并行方案**：主代理先做批 0，然后按"文件归属"把任务分给多个子代理，在各自的 git worktree 里并行开发，由主代理合并、验收、提交。
> 不能开子代理时，同样按第 2 节的阶段顺序串行执行即可。
> 来源：2026-11-25 只读代码审查（bridge + app + 动效 + 活动行/计划/实时活动）。
> 本文档自包含：执行者不需要看审查对话，按本文即可开工。

---

## 目录

- [0. 背景与范围](#0-背景与范围)
- [1. 执行约定（每批都适用）](#1-执行约定每批都适用)
- [2. 并行执行方案](#2-并行执行方案)
- [批 0　基线核对](#批-0基线核对)
- [批 1　App 正确性](#批-1app-正确性)
- [批 2　Bridge 健壮性](#批-2bridge-健壮性)
- [批 3　转录性能地基](#批-3转录性能地基)
- [批 4　活动行可见化](#批-4活动行可见化)
- [批 5　计划卡片（输入框上方）](#批-5计划卡片输入框上方)
- [批 6　实时活动（通知）](#批-6实时活动通知)
- [批 7　动效统一](#批-7动效统一)
- [批 8　收尾：小问题、注释、文档、版本](#批-8收尾小问题注释文档版本)
- [批 9　（可选，不进 v0.2.4）大文件拆分](#批-9可选不进-v024大文件拆分)
- [附录 A　性能测量方案](#附录-a性能测量方案)
- [附录 B　t3code 参考位置](#附录-bt3code-参考位置)
- [附录 C　总验收清单](#附录-c总验收清单)

---

## 0. 背景与范围

**项目**：DevinGo，Android 上遥控 `devin acp` 的聊天应用。仓库 `E:\project\my\DevinGo`。

- `bridge/`（Go）：`hub.go` 托管 `devin acp` 进程，提供 WS 服务、会话 journal（环形缓冲，attach/`session/load` 回放），用 `s.running` 计数在途回合，并以 `_devingo/turn_running` 纯 live 标记（不入 journal、无 `_seq`）广播回合状态。
- `app/`（Kotlin/Compose，包名 `com.devingo.app`）：`SessionStore.kt` 负责帧处理、running 推导、排队和取消看门狗；`acp/AcpClient.kt` 负责 ACP 协议；`TranscriptModel.kt` 是行模型；`ui/Transcript.kt`、`ui/WorkLog.kt` 负责转录渲染；`ui/Composer.kt` 是输入框；`ConnectionManager.kt` 管连接；`SessionService.kt` 是前台服务和实时活动卡片；`ui/Motion.kt` 是动效体系。
- 数据流：App ⇄ WS ⇄ bridge ⇄ stdio JSON-RPC ⇄ `devin acp`。
- 参考实现：`.research/t3code-20261123/`（MIT，很多 UI 和协议处理从这里移植，代码注释有标注）。

**v0.2.4 目标**
1. 修掉审查确认的正确性和健壮性缺陷（批 1、批 2）。
2. 长转录保持满帧（批 3）。
3. 三项新体验：活动行可见化、计划卡片固定在输入框上方、实时活动信息更丰富（批 4–6）。
4. 动效统一成一套语言，尊重"减少动态效果"（批 7）。

**明确不做**
- **模型切换（swe-2.1 max / 电脑上继续会话变成 swe-2 high）不在本版本范围内。** 工作区里已有的 `applyConfigChange` 改动保留，不要再扩展，也不要回退。
- 不改 `~/.claude.json`、devin 的 `credentials.toml`、签名文件和 Secrets。需要改时只提建议，等用户确认。
- 不打 tag、不发 Release、不推送远端，除非用户明确要求。
- 不做大文件拆分（批 9 只写方案，单独 PR）。

---

## 1. 执行约定（每批都适用）

### 1.1 开工前
1. **先看工作区状态**：执行 `git status` 和 `git diff --stat`。审查期间有人改过代码，截至 2026-11-25 10:52，以下文件处于未提交或进行中状态：
   - `app/.../SessionStore.kt`：wedge 修复、LAZY 启动、`turnSignalSinceAttach`、`applyConfigChange`
   - `app/.../acp/AcpClient.kt`：`setConfigOption` 返回 `List<ConfigOption>`，错误信息带上 `data`
   - `app/.../ui/Motion.kt`：新建的 `MotionScheme` / `LocalMotion` / `pressScale` / `IconSwap` / `RollingText` / `RollingNumber`
   - `app/.../ui/theme/Theme.kt`：用 `LocalMotion` 提供 `MotionScheme`

   **不要回退这些改动。** 批 0 会先把它们验证并提交。
2. **行号只是线索**：文中 `文件:行` 来自 2026-11-25 10:50 的快照。动手前用函数名或符号搜索确认位置（例如 `rg -n "fun refreshRunning" app`），以实际代码为准。
3. **"疑似"项先验证再修**：标了【疑似】的任务都写了验证方法。先按方法复现，确认后再修；复现不出来就在 `progress.txt` 里记"未复现"并跳过，不要硬改。

### 1.2 编译与测试
| 位置 | 命令 | 要求 |
|---|---|---|
| `bridge/` | `go build ./... && go vet ./... && go test .` | 全绿 |
| `bridge/` | `go test -race .` | 本机有 cgo/gcc 就必须跑；没有就在 progress.txt 注明 |
| `app/` | `./gradlew :app:compileReleaseKotlin :app:testDebugUnitTest` | 全绿 |
| `app/` | `./gradlew :app:assembleDebug :app:assembleProfile` | 全绿 |

- 每个修复都要有单元测试钉住行为（bridge 写进 `hub_test.go`，app 写进 `app/app/src/test/...`）。实在没法单测的 UI 项，在验收里写清楚手测步骤和结果。
- 在 MuMu x86_64 模拟器上装 profile 包实测。涉及断网、息屏、通知的项，再用真机测一遍。

### 1.3 提交与记录
- 子代理在自己的分支上提交，message 格式：`v0.2.4 <角色>: <任务编号> <摘要>`（例如 `v0.2.4 B: T1.1 断线不再清空排队`）。主代理合并时用 `git merge --no-ff`，合并提交写 `v0.2.4 阶段N 合并: <角色列表>`。
- **只有主代理**写 `progress.txt`、`README.md`、`docs/v0.2.4/CHANGELOG.md`。子代理把结果写进自己的交接文件 `docs/v0.2.4/handoff/<角色>.md`（模板见 2.8），由主代理汇总。
- 主代理每次合并后在仓库根目录 `progress.txt` 末尾追加一行，格式与现有记录一致：
  `2026-11-xx HH:MM | v0.2.4 阶段N（角色…）：<做了什么>；<验证结果>；<跳过或未复现的项及原因>`
- 删文件：先移到 `bridge/_old/`（app 侧移到 `app/_old/`），验证通过后再删。
- 测试结束后不能留下 bridge、devin、模拟器以外的常驻进程。动手前和收尾时都检查一遍。

### 1.4 兼容性底线
- **App 与 bridge 必须双向兼容**：新 App 连旧 bridge、旧 App 连新 bridge 都不能崩、不能卡死。新增的协议字段一律可选，读不到就走旧逻辑。
- 新增的 `_devingo/*` 字段在 `bridge/hub.go` 的分节注释里写清楚含义。

### 1.5 动效与 UI 约定（批 3–7 都适用）
- **唯一的动效来源是 `ui/Motion.kt` 的 `MotionScheme`**（通过 `LocalMotion.current` 取用）。不要新建第二套 token；需要新曲线就加到 `MotionScheme` 里，并写注释说明用途。
- 新代码禁止在调用点直接写 `tween(...)`、`spring(...)`，也禁止写不带参数的 `fadeIn()`、`expandVertically()` 之类默认动画。
- 只读 Material 3 的设计约定：`.devin/skills/material-design-3-ui/`（尤其是 `references/motion.md`）。

---

## 2. 并行执行方案

### 2.1 为什么不能简单地"一批一个子代理"
- **文件重叠**：批 1、3、4、5、7 都要改 `SessionStore.kt`、`Transcript.kt`、`WorkLog.kt`、`ChatScreen.kt`、`Composer.kt`。多个代理同时改同一个 3700 行的文件，合并冲突的成本会超过并行省下的时间。
- **依赖**：活动行（批 4）依赖批 3 的性能地基；实时活动（批 6）依赖 T1.8、批 3 的 diff 统计和 bridge 下发的回合开始时间。
- **验证资源只有一套**：一个 MuMu 模拟器、一台真机，Gradle 很吃内存（仓库根目录已有 9 个 `hs_err_pid*.log`）。

所以按**文件归属**拆分：每个子代理只改分给自己的文件，在独立的 worktree 和分支里工作；主代理负责合并、全量验证、真机验收和提交。

### 2.2 阶段与角色

```
阶段 0  主代理：批 0 → 打基线分支 v024/base → 建 worktree
          │
阶段 1  ├─ A bridge    ├─ B App 核心    ├─ C 转录性能    ├─ D 动效外围      （4 路并行）
          │
        主代理：按 A → B → C → D 合并 → 全量验证 → 模拟器验收 → 分支 v024/stage1
          │
阶段 2  ├─ E 活动行    ├─ F 实时活动                                          （2 路并行）
          │
        主代理：按 F → E 合并 → 全量验证 → 模拟器 + 真机验收 → 分支 v024/stage2
          │
阶段 3  主代理（或一个子代理 G）串行：计划卡片 + 剩余动效 + 接线 + 收尾
          │
        主代理：最终验证 → 合并回 main（不推送、不打 tag）
```

| 角色 | 阶段 | 任务 |
|---|---|---|
| 主代理 | 0 | 批 0（T0.1、T0.2）；建测试脚手架 `SessionStoreTestHarness.kt`；建 worktree |
| **A** bridge | 1 | 批 2 全部（T2.1–T2.8）；T6.2 的 bridge 部分（下发回合开始时间，契约见 2.5 C1） |
| **B** App 核心 | 1 | 批 1 全部（T1.1–T1.9，含 T1.6 的 Composer 部分）；T3.7、T3.10（在 SessionStore 里，从批 3 改派）；T8.1 第 1、3、4 项 |
| **C** 转录性能 | 1 | 批 3 的 T3.1–T3.5、T3.8、T3.9；**T4.1**（活动状态判定，从批 4 改派，改的都是 C 的文件） |
| **D** 动效外围 | 1 | T7.0；T3.6（= M18，Workbench 归 D）；M2 中 WorkLog/Transcript/Composer 以外的部分；M5、M17、M20、M22；M7 的 `DevinSheet` API 部分；M10 的 FWC 部分；M11 的 AppShell/HomeScreen 部分；M12 的 RevertSheet 部分；M16 的 FWC 部分；M23 中 ChatSheets、MaterialMarkdown、SessionList、PermissionCard chevron、Home animateItem；T8.1 第 2 项（设置页耗电说明）；以上文件的 T7.1 零散写法替换 |
| **E** 活动行 | 2 | 批 4 的 T4.2–T4.4（T4.1 已由 C 完成） |
| **F** 实时活动 | 2 | 批 6 的 T6.2（App 部分）、T6.3、T6.4、T6.5（ChatScreen 打开 review sheet 的部分除外）、T6.6、T6.7 |
| 主代理 / G | 3 | 批 5 全部；T6.5 的 ChatScreen 部分（`EXTRA_OPEN_REVIEW`）；Composer/ChatScreen/Transcript/WorkLog 里剩下的动效项（M2 余下、M3、M4、M6、M7 调用点、M8、M9、M10 的 capsuleInset、M11 的 ChatScreen BackHandler、M12 的 Composer 部分、M13、M14、M15、M16 余下、M19、M23 余下含 FreshEntry 与 chevron、Transcript 旧 token 映射）；T7.1 全局检查；批 8 余下（T8.2–T8.4） |

### 2.3 文件归属

路径前缀：App 为 `app/app/src/main/java/com/devingo/app/`，rerere 组件为 `app/app/src/main/java/me/rerere/rikkahub/ui/components/richtext/`。

| 文件 | 阶段 1 | 阶段 2 | 阶段 3 |
|---|---|---|---|
| `bridge/**`（含 `hub_test.go`） | A | 主代理 | 主代理 |
| `SessionStore.kt` | B | F（信号与 `turnStartedAtMs`）+ E（只限 `buildTranscriptModel(` 调用处，见 2.4） | 主代理 |
| `acp/AcpClient.kt`、`acp/Protocol.kt` | B | F | 主代理 |
| `ConnectionManager.kt`、`MainActivity.kt`、`SessionService.kt` | B | F | 主代理 |
| `SessionModels.kt`（含 `UiState`）、`ChatViewModel.kt`、`tailnet/**` | B | F | 主代理 |
| `ui/Composer.kt` | B（只限 T1.6、T1.9 的提示） | — | 主代理 |
| `TranscriptModel.kt`、`ui/Transcript.kt`、`ui/WorkLog.kt`、`ui/ChatScreen.kt`、rerere `HighlightCodeBlock.kt` | C | E | 主代理 |
| `LiveStatus.kt`、`notification/**`、`PermissionActionReceiver.kt`、`AndroidManifest.xml` | — | F | 主代理 |
| 新文件 `LiveSummary.kt` | — | F | 主代理 |
| 新文件 `ui/LiveTurnViewOptions.kt` | — | E | 主代理 |
| `ui/Motion.kt`、`ui/theme/Theme.kt`、`ui/Workbench.kt`、`ui/WorkShimmer.kt`、`Prefs.kt`、`ui/SettingsScreen.kt` | D | 只读 | 主代理 |
| `ui/AppShell.kt`、`ui/HomeScreen.kt`、`ui/SessionList.kt`、`ui/FloatingWorkingControl.kt`、`ui/PermissionCard.kt`、`ui/PendingUserInputCard.kt`、`ui/SecretRequestCard.kt`、`ui/RevertSheet.kt`、`ui/ChatSheets.kt`、`ui/DevinComponents.kt`、`ui/terminal/TerminalSheet.kt`、rerere `MaterialMarkdown.kt` | D | — | 主代理 |
| 新文件 `ui/PlanDock.kt` | — | — | 主代理 / G |
| 上表没列出的其他 `ui/**` 文件 | D | — | 主代理 |
| 上表没列出的其他非 ui 文件 | B | F | 主代理 |
| `progress.txt`、`README.md`、`docs/v0.2.4/CHANGELOG.md`、`**/build.gradle*`、`gradle.properties`、`settings.gradle.kts` | 主代理 | 主代理 | 主代理 |
| `docs/v0.2.4/handoff/<角色>.md` | 各角色自己 | 各角色自己 | — |

**规则**
- 子代理只能改归属自己的文件；"只读"表示可以读、可以调用其中的 API，但不能改。
- 需要改别人的文件时：停下，在交接文件的"需要主代理处理"里写明要改什么、为什么，用 2.5 的契约或临时桩先把自己的部分做完。
- 新增测试文件按角色命名，避免冲突：`app/app/src/test/java/com/devingo/app/<主题>_<角色>Test.kt`（例如 `Queue_BTest.kt`）。已有的 `TranscriptModelTest.kt` 阶段 1 归 C、阶段 2 归 E。bridge 的测试都在 `hub_test.go`（A）。
- 需要新增依赖或改 Gradle 配置：写进交接文件，由主代理处理。

### 2.4 阶段 2 共享 `SessionStore.kt` 的划分
- **F** 只改 `turn_running` 信号处理、attach/needLoad 结果解析、`UiState` 的 `turnStartedAtMs`。
- **E** 只改 `buildTranscriptModel(` 的调用处（约 549 行附近），为它传入新参数 `collapsedLiveTurns` 和 `showAllLiveSteps`；这两个状态放在 E 新建的 `ui/LiveTurnViewOptions.kt`（`MutableStateFlow`，按 sessionId 隔离），由 ChatScreen 写入、SessionStore 读取。
- 两人的改动在不同的代码块，git 可以自动合并；合并时如有冲突，以主代理手工合并为准。

### 2.5 跨角色接口契约（开工前固定，不得私自改）

**C1 回合开始时间（A 实现，F 消费）**
- `_devingo/turn_running` 标记参数改为 `{"sessionId": string, "running": bool, "startedAt"?: int64}`（构造位置：`hub.go` 的 `broadcastTurnStateLocked`）。`startedAt` 是 Unix 毫秒，只在 `running == true` 时出现，表示 `s.running` 从 0 变 1 的时刻；回合结束前保持不变（中途有新的 prompt 计入也不变）。
- `_devingo/attach` 结果和 needLoad 结果中，在现有 `running` 字段旁新增可选的 `turnStartedAt: int64`，含义相同。
- 旧客户端忽略这些字段；新客户端读不到时按 T6.2 的兼容逻辑处理。
- A 必须在 `hub_test.go` 加测试钉住这个形状；F 在 App 侧用假帧测试解析。

**C2 elicitation 挂起与补发（A 实现）**
- 语义不变，只是不再"无人在线时立即失败"。App 无需改动；如果 A 发现 App 需要配合改，写进交接文件。

**C3 `UiState.cancelling: Boolean`（B 实现，阶段 3 也会用）**
- 默认 false；`cancelTurn()` 置 true；下降沿在 drain 之前、或看门狗超时时置 false。

**C4 diff 统计（C 实现，E、F 消费）**
- `Turn` 新增构造属性 `diffStats: Pair<Int, Int>`（added, removed）和 `filesChanged: Int`，在 `buildTurns` 中算好，不再使用 `by lazy`。
- `ToolDiff`（或现有的 diff 承载类型）新增 `added`、`removed`、`oldLines`。

**C5 活动判定（C 实现，E、F 消费）**
- `TranscriptModel.kt` 里新增 `internal fun ChatItem.isActiveTool(): Boolean`（pending 或 in_progress 的 Tool）。
- `runningDetail` 只看最后一轮（T4.1）。

**C6 动效 API（D 实现，所有人使用）**
- `LocalMotion.current` 提供的 `MotionScheme` 方法签名以当前 `ui/Motion.kt` 为准；D 只新增、不改名、不删除。
- T7.0 之后 `isReducedMotion()` 返回 `LocalMotion.current.reduced`，调用方式不变。
- `DevinSheet` 新增可选参数 `closeSignal`（或 `requestDismiss`），默认行为不变（M7）。
- 阶段 1 里 B、C 新写的 UI 代码直接用 `LocalMotion.current` 现有的方法；如果需要 D 才会加的新方法，先写成私有的临时实现并在交接文件里注明，阶段 3 统一替换。

**C7 实时活动摘要（F 实现）**
- F 新建 `LiveSummary.kt`：`internal data class LiveSummary(action, steps, filesChanged, added, removed, planDone, planTotal, planCurrent, queued, errorSummary)` 和纯函数 `internal fun liveSummaryOf(model: TranscriptModel, queued: Int): LiveSummary`。
- 只读 `TranscriptModel` 的现有字段（`turnByKey`、`itemById`、`rows`）加上 C4/C5 的新字段；计划进度直接从最后一个 `Kind.Plan` 条目的 `planEntries` 算，**不依赖批 5**。
- 在 `ConnectionManager` 的 combine 里（`flowOn(Dispatchers.Default)` 一侧）调用，不改 `TranscriptModel.kt`。

### 2.6 worktree 与分支

主代理在阶段 0 结束时执行（PowerShell）：
```powershell
cd E:\project\my\DevinGo
git switch -c v024/base            # 批 0 的提交就在这条分支上
New-Item -ItemType Directory -Force E:\project\my\DevinGo-wt\_locks | Out-Null
foreach ($r in 'a-bridge','b-core','c-perf','d-motion') {
  git worktree add "E:\project\my\DevinGo-wt\$r" -b "v024/$r" v024/base
}
```
- 阶段 2：在 `v024/stage1` 上用同样方式建 `v024/e-activity`、`v024/f-live`。
- worktree 里没有被 git 忽略的本地文件（例如 `app/app/signing.properties`、`*.jks`）。**不要复制签名文件**；子代理不跑需要签名的任务（见 2.7）。
- 每个阶段合并完成后，用 `git worktree remove` 清理该阶段的 worktree（先确认没有未提交的改动）。

### 2.7 构建与验证资源
| 资源 | 规则 |
|---|---|
| `go build/vet/test`（含 `-race`） | A 随意使用 |
| Gradle | 子代理只跑 `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest`。`compileReleaseKotlin`、`assembleDebug`、`assembleProfile` 由主代理在合并后跑 |
| Gradle 并发 | 同时最多 2 个 Gradle 构建。开始前抢占一个槽位，结束后释放（见下） |
| bridge 实例（:8790）、MuMu 模拟器、真机 | **只有主代理**使用。子代理需要手测时，把步骤写进交接文件 |

Gradle 槽位（PowerShell，建目录是原子操作）：
```powershell
$locks = 'E:\project\my\DevinGo-wt\_locks'
$slot = $null
while (-not $slot) {
  foreach ($n in 1,2) {
    try { New-Item -ItemType Directory "$locks\gradle-$n" -ErrorAction Stop | Out-Null; $slot = $n; break } catch {}
  }
  if (-not $slot) { Start-Sleep 20 }
}
try { ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest } finally { Remove-Item "$locks\gradle-$slot" }
```
超过 30 分钟没有释放的槽位视为残留，可以删除。

### 2.8 交接文件模板 `docs/v0.2.4/handoff/<角色>.md`
```markdown
# 角色 X 交接（阶段 N）
- 分支：v024/…    最后提交：<hash>
## 完成
- T…：<一句话>；测试：<测试名>
## 跳过 / 未复现
- T…：<原因与验证过程>
## 契约变化
- 无 / <如果实现与 2.5 有出入，写清楚>
## 需要主代理处理
- <要改的别人的文件、要加的依赖、要做的手测步骤>
## 验证
- go test / Gradle 命令与结果
```

### 2.9 主代理的合并与验收流程（每个阶段）
1. 确认每个子代理的交接文件已写好、分支上没有未提交改动。
2. 按顺序合并到阶段分支（阶段 1：A → B → C → D；阶段 2：F → E），`git merge --no-ff`。有冲突时，以契约和文件归属为准手工解决。
3. 处理各交接文件里"需要主代理处理"的项。
4. 全量验证：1.2 节的全部命令；bridge 重编译并重启；MuMu 装 profile 包，按各任务的验收条目逐项手测（阶段 2 另加真机）。
5. 追加 `progress.txt`，提交，记录阶段分支名。
6. 某个子代理的分支验收不过：只退回这个角色修，其他角色的合并保留。

### 2.10 阶段 3
- 由主代理串行完成，或者交给一个子代理 G（此时 G 拥有阶段 3 列出的全部文件，主代理只做验收）。
- 建议顺序：批 5 计划卡片 → T6.5 的 ChatScreen 部分 → 剩余动效（先 M2/M4/M12/M7 调用点这些"删多余、补 key"的低风险项，再 M3/M9/M11 这些需要新结构的）→ T7.1 全局检查 → 批 8。
- 阶段 3 完成后按 2.9 做最终验收，然后把 `v024/stage3` 合并回 `main`（不推送、不打 tag）。

---

## 批 0　基线核对

目标：把工作区里已有的修复验证、补测、提交，作为后续批次的基线。

### T0.1　验证并补测已有修复
| 已有修复 | 位置 | 要补的单测 |
|---|---|---|
| 自己的回合结束后 running 卡在 true（wedge） | `SessionStore.kt` `launchPrompt` 的 finally：`if (promptJob === coroutineContext[Job]) promptJob = null`；`steer` 同理 | 发起 prompt → 先收到 `turn_running(false)` → 再收到 prompt 响应 → 断言 `ui.running == false`，并且队首消息被发出 |
| 启动 job 时 running 没有马上变 true | `launchPrompt`、`steer` 用 `CoroutineStart.LAZY` 加 `job.start()` | `send()` 返回后同步断言 `ui.running == true`（在 Main.immediate 测试调度器上） |
| `turnSignalSeen` 永不复位，`finishLoad` 丢掉 hub 的 running | `turnSignalSinceAttach`（在 `beginLoad` 复位） | 收到过信号 → 断线 → needLoad，attach 结果 `running=true` → 断言 `ui.running == true` |
| 切换配置后不读 Devin 的回复 | `applyConfigChange` | 只补一个"失败时回滚"的测试即可，不扩展 |

- 如果 app 端还没有 SessionStore 的测试脚手架，用假的 `AcpClient`（接口或开放类）和 `kotlinx-coroutines-test` 的 `StandardTestDispatcher` 搭一个，放在 `app/app/src/test/java/com/devingo/app/SessionStoreTestHarness.kt`，后续批次复用。

### T0.2　提交
- 编译和测试全绿后提交：`v0.2.4 批0: 基线（wedge/LAZY/turnSignalSinceAttach/config 回写 + Motion 基础）`。
- 然后按 2.6 建基线分支和阶段 1 的 worktree，把 2.2–2.9 的规则连同各角色的任务交给子代理。

**验收**：四个测试全部通过；在模拟器上发两条排队消息，第一条回合结束后第二条自动发出，界面不卡"工作中"。

---

## 批 1　App 正确性

### T1.1　断线时排队消息被逐条判失败【确认 · P1】
- **位置**：`SessionStore.kt` `onDisconnected`（约 1168-1200）→ `refreshRunning`（约 3359-3380，下降沿调用 `drainQueue()`）→ `drainQueue`（约 1935）→ `launchPrompt`。
- **问题**：断线时 `remoteTurn`、`hubTurnRunning` 先被清零，`refreshRunning()` 出现下降沿就执行 `drainQueue()`，在死 socket 上发 prompt。`send` 抛错后标记失败，finally 又出现一次下降沿，再取下一条，直到队列清空成一串"消息可能未送达"。
- **修法**：
  1. 新增 `private fun canDrain(): Boolean = attached && <socket 存活>`。socket 状态用现有的连接状态（搜 `attached`、`AcpClient` 的连接标志或 `ConnectionManager.conn`），不要新造一套。
  2. `refreshRunning()` 末尾改成 `if (!running && canDrain()) drainQueue()`。
  3. 在 `markAttached`（约 659）和 `finishLoad`（约 802）完成之后补一次：`if (!_ui.value.running && canDrain()) drainQueue()`。
- **测试**：队列 2 条 → 断线 → 断言队列仍是 2 条、没有失败气泡 → 重连 attach（running=false）→ 断言发出第 1 条 → 第 1 条结束 → 发出第 2 条。
- **验收**：模拟器上排队 2 条后关掉 bridge，再重启 bridge：两条按顺序发出，没有"未送达"。

### T1.2　请求超时被当成"取消"，重连循环悄悄退出【确认 · P1】
- **位置**：`acp/AcpClient.kt` `request()`（约 1005-1015）：`withTimeout` 抛出的 `TimeoutCancellationException` 是 `CancellationException` 的子类，被 `catch (e: CancellationException) { throw e }` 原样抛出。上层 `ConnectionManager.kt`（约 1398-1401、499-502、1457）也是 `catch (CancellationException) { throw }`，重连协程因此静默结束。
- **修法**：
  1. 在 `request()` 里，`catch (e: CancellationException)` **之前**加：
     ```kotlin
     } catch (e: TimeoutCancellationException) {
         pending.remove(id)
         deferred.cancel()
         throw AcpException("请求超时（${timeoutMs / 1000}s）：$method")
     }
     ```
  2. 检查 `ConnectionManager` 的重连循环和 `ensureSocket`：收到 `AcpException` 时要进入下一次退避重试，界面显示错误原因。
- **测试**：假 transport 对 `initialize` 永不回复 → 断言抛出 `AcpException` 而非取消；重连循环在退避后发起第 2 次尝试。
- **验收**：bridge 进程挂起不响应（可用 hub_test 里 HANG 桩的思路，或者临时让 bridge 不回 initialize）时，App 显示"请求超时"，并按退避继续重连，不会停在"重连中（第 N 次）"。

### T1.3　服务器主动关闭时发两次 Disconnected【确认 · P2】
- **位置**：`acp/AcpClient.kt` 的 `onClosing`（约 344-353）和 `onClosed`（约 366-369）都调用 `failAll(...)`，`failAll` 默认 emit `AcpEvent.Disconnected`（约 1497-1506）。OkHttp 会先后回调这两个方法。
- **修法**：每个 socket 持有一个 `AtomicBoolean disconnectEmitted`；`onClosing`、`onClosed`、`onFailure` 调 `failAll(reason, emitEvent = disconnectEmitted.compareAndSet(false, true))`。
- **验收**：bridge 主动关闭连接时，每个会话只追加一行"连接已断开…重连后自动补齐"。

### T1.4　有些 journal 帧不产生事件，cursor 出现空洞【确认 · P2】
- **位置**：`acp/AcpClient.kt` `dispatch`：未知 kind 只打日志（约 1443），info 级 output（约 1193-1197），解码失败直接 return（约 1363），以及约 1422。这些路径都没有上报 `_seq`。下一条 live 帧会触发 `liveGap`（`ConnectionManager.kt` 约 1623-1626），导致不必要的重新 attach 并丢掉当前帧。
- **修法**：在 `dispatch` 入口解析一次 `_seq`；**所有**提前返回的路径都要把 seq 交给现有的 seq 记录机制（搜 `seqTracker` / `noteSeq` / `consumedSeqs`，沿用它，不要另造）。
- **测试**：依次喂入 seq=1（正常帧）、seq=2（未知 kind）、seq=3（正常帧）→ 断言不触发 liveGap，cursor 最终为 3。
- **附带验证【疑似】**：`SecretRequested` 只处理 live 帧（`SessionStore.kt` 约 1136）。修完后确认：重连期间到达的密钥请求，在 attach 回放后能显示出卡片；不能显示就把它改成回放时也处理（以 requestId 去重）。

### T1.5　取消看门狗的两个漏洞【确认 · P2】
- **位置**：`SessionStore.kt` `cancelTurn`（约 2228-2245）的 `promptJob ?: return`；`launchPrompt` 的 finally（约 1997-1999）`remoteTurn = hubTurnRunning && …`。
- **问题**：① steer 卡住时没有看门狗；② 强制结束后，finally 又把 `remoteTurn` 设成 `hubTurnRunning`（agent 没响应时仍是 true），界面显示"本轮已强制结束"，running 却还是 true。
- **修法**：
  1. 看门狗目标改为 `promptJob ?: steerJob`。
  2. 新增 `forcedEnd` 标志：看门狗强制结束时置 true，并把 `remoteTurn`、`hubTurnRunning` 置 false；finally 里 `forcedEnd == true` 时不沿用 hub 状态。下一个 `turn_running(true)` 或下一次自己发 prompt 时复位。
  3. 强制结束时追加系统行："已强制结束本轮，等待 Devin 确认"。
- **测试**：prompt 发出 → cancel → agent 一直不回 → 看门狗超时 → 断言 `ui.running == false`；之后收到 `turn_running(true)` → 断言 running 重新为 true。

### T1.6　Stop 按钮置灰状态挪进 store【疑似（概率高）· P2】
- **位置**：`ui/Composer.kt` 约 265-282：`stopping` 只靠 `LaunchedEffect(ui.running)` 复位；`Composer.kt` 约 760、317-324 的发送禁用逻辑。
- **问题**：有排队消息时点 Stop，回合结束后 `refreshRunning` 立刻 drain 并 launchPrompt，running 在同一帧内 false→true，Compose 看不到中间的 false，新一轮的 Stop 最多灰 10 秒。另外 stopping 期间连"发送"也被禁用（没法排队），键盘发送路径却不检查，两边不一致。
- **验证**：排队 1 条 → 点 Stop → 观察新一轮 Stop 是否可点。
- **修法**：
  1. `UiState` 新增 `cancelling: Boolean`。`cancelTurn()` 置 true；`refreshRunning` 在**下降沿、drain 之前**置 false；看门狗超时也置 false。
  2. Composer 删掉本地 `stopping` 和两个 `LaunchedEffect`，改读 `ui.cancelling`。
  3. `cancelling` 只禁用 Stop 本身；发送和排队始终可用（按钮和键盘两条路径行为一致）。
- **顺带修**：`Composer.kt` 约 818-837，发送菜单打开期间本轮结束时，"立即转向"仍可点，结果变成普通 prompt 却带"已转向"角标。修法：`ui.running` 变 false 时自动关闭菜单；`steer()` 入口在 `!running` 时按普通发送处理，并且不打 steered 标记。

### T1.7　attach 回放帧可能被 `drainDeferred` 误丢【疑似 · P1】
- **位置**：`ConnectionManager.kt` 约 692-718，`SessionStore.kt` `drainDeferred`（约 755-760）、`markAttached`（约 659-671）；bridge 先发 attach 响应再发 backlog（`hub.go` 约 1625-1632）。
- **怀疑**：事件收集器连续消费 channel、不让出主线程时，backlog 帧先于 attach 的续体被路由，在 `attachDefer == true` 时被暂存；`markAttached` 把 cursor 设成 `lastSeq` 后，`drainDeferred` 只保留 `seq > lastSeq` 的帧，backlog 被丢掉。同样的顺序问题还会让 attach 快照里旧的 `running=true` 覆盖已经收到的 `turn_running(false)`。
- **验证**：在 `drainDeferred` 里打 debug 日志（丢弃了多少帧、各自的 seq），用长会话反复断网重连 20 次，看有没有丢弃 `seq ≤ lastSeq` 但 `> replayBaseSeq` 的帧；同时看重连后有没有缺行。
- **修法（确认后）**：`drainDeferred` 保留 `seq > replayBaseSeq` 的帧并按回放路由；`markAttached` 里，如果 attach 窗口内已经收到过 `turn_running`（`turnSignalSinceAttach == true`），就不用快照覆盖 running。

### T1.8　实时活动的更新管线挂在 Activity 上【确认 · P1】
- **位置**：`MainActivity.kt` 约 101-136：`LaunchedEffect(Unit) { combine(cm.sessionStatuses, cm.conn, cm.pendingApprovals, prefs.settingsVersion) … .collect { SessionService.update(this@MainActivity, snapshot) } }`。
- **问题**：Activity 被系统回收或用户划掉后，前台服务和连接还在，但通知不再更新，会一直停在"Devin 正在工作"。
- **修法**：
  1. 在 `ConnectionManager` 新增 `internal fun startLiveActivityPipeline()`，用它自己的 `scope`（`ConnectionManager.kt` 约 176）和 `app`（Application context）实现完全相同的 combine/map/flowOn/distinctUntilChanged/debounce 链，最后调用 `SessionService.update(app, snapshot)`。要求幂等：重复调用只启动一次。
  2. 在 `SessionService.onCreate` 里调用它（拿到 `connectionManager` 之后）。
  3. 删掉 `MainActivity` 里的这段 `LaunchedEffect`。
  4. **顺带修**：`MainActivity.kt` 约 74-77 在 composition 里给单例 cm 赋值了一个捕获 Activity 的 lambda（`notifActionHandler`），Activity 销毁后会泄漏。改为在 `onDestroy` 里置空，或者把处理逻辑挪进 ConnectionManager（只依赖 Application）。
- **验收**：回合进行中，从最近任务里划掉 App（前台服务保持），通知上的当前动作和步数仍在更新，回合结束后变成完成卡片。

### T1.9　图片在主线程编码，单帧可能超过 bridge 上限【确认 · P1】
- **位置**：`SessionStore.kt` `buildBlocks`（约 2035-2043，Base64 编码）在 `launchPrompt` 里同步调用；`acp/AcpClient.kt` 约 489-493（构造 JSON）、约 1022-1026（`send` 时整帧 `toString`），都在 Main 上执行。bridge 入站上限 `wsReadLimit = 4<<20`（`bridge/main.go` 约 60）。
- **问题**：3MB 原图会产生约 4M 字符的 Base64，瞬时内存 30MB 以上，有卡顿和 ANR 风险。现有的"附件合计不超过 3MB"（Base64 之前）在编码后约为 4,000,000 字节，离 4 MiB（4,194,304）只剩约 190KB，再带一段长中文草稿就会超限，被 1009 断开，所有会话一起掉线。
- **修法**：
  1. `buildBlocks` 挪进 prompt 协程，用 `withContext(Dispatchers.Default)` 执行；`AcpClient` 的 JSON 构造和序列化也放到 `Dispatchers.Default`，只有 `ws.send(String)` 留在原处（OkHttp 的 send 本身线程安全）。排队消息和 steer 走同一条路径。
  2. 发送前计算最终帧的 UTF-8 字节数；超过 **3.75 MiB**（给 JSON 外壳留余量）就不发送，在输入框上方提示"附件太大（x.x MB），请减少图片或缩短文字"，消息保留在输入框里。
  3. 把附件"合计 ≤ 3MB"的预检查改成按 Base64 之后的大小估算（`ceil(n/3)*4`），和第 2 步使用同一个常量。
- **验收**：选 3 张手机原图加 5 万字中文发送：要么正常发送，要么在发送前被拦下并提示；任何情况下都不触发 1009 断线，主线程上没有超过 16ms 的编码操作（用 Perfetto 或 `StrictMode` 的慢调用检查确认）。

---

## 批 2　Bridge 健壮性

所有任务都要在 `hub_test.go` 里加测试。现有测试用 stub devin（含 HANG 桩），沿用它的写法。

### T2.1　stdout 没读完就调用 `cmd.Wait()`，并且 Windows 下孙进程可能让退出永远检测不到【确认 + 疑似 · P1】
- **位置**：`hub.go` `devinProc.run`（约 350-372：`StdoutPipe`、`cmd.Stderr = &stderrLogger{}`）、`readLoop`（约 504-516）、`watch`（约 518-525）。
- **问题**：
  1. 【确认】`watch` 里的 `cmd.Wait()` 与 `readLoop` 并发执行。Go 文档写明读完 `StdoutPipe` 之前不能调用 Wait，因为 Wait 会关掉管道。devin 退出时缓冲区里剩下的最后几帧（例如最后一个 prompt 的结果）会丢失，客户端收到的是"devin process died"，而不是真实结果。
  2. 【疑似，Windows】`cmd.Stderr` 不是 `*os.File`，Go 会建一个管道，并让 `Wait` 等所有持有写端的进程退出。`main.go` 约 1178 的注释承认 devin 会把句柄传给孙进程（`runDevinOutput` 为此专门改用临时文件）。devin 崩溃但 npx、playwright 之类的 MCP 进程还活着时，`Wait` 永远不返回，`procDied` 不会被调用，`s.running` 卡在大于 0，只能重启 bridge。
- **修法**：
  1. stdout 和 stderr 都改成自己创建的 `os.Pipe()`：`cmd.Stdout = stdoutW`、`cmd.Stderr = stderrW`（都是 `*os.File`，Go 不会再起拷贝 goroutine，`Wait` 也不再等管道）。`cmd.Start()` 成功后，父进程立刻关闭两个写端。
  2. `readLoop` 读 `stdoutR`，读到 EOF 时 `close(readDone)`；另起一个 goroutine 读 `stderrR` 交给原来的 `stderrLogger` 逻辑。
  3. `watch`：`err := cmd.Wait()`（进程一退出就返回）→ 最多等 2 秒 `<-readDone`，把缓冲区里的帧读完 → `procDied` → 关闭 `stdoutR`、`stderrR`，让被孙进程拖住的读循环退出。
  4. 检查 `killProcessTree` 现有实现（例如 `taskkill /T /F`）。**可选**：Windows 下用 Job Object 并设置 `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`，确保孙进程跟着结束；做的话放进单独的 `proc_windows.go`，带 `//go:build windows`。
- **测试**：
  - stub 先写出一行 prompt 结果，然后立即 `os.Exit(0)` → 断言客户端收到真实结果，而不是 died 错误。
  - （Windows）stub 启动一个继承 stderr、sleep 60 秒的子进程后退出 → 断言 3 秒内 `procDied` 被调用，`s.running` 归零。

### T2.2　手机不在线时，elicitation 被立即判失败【确认 · P1】
- **位置**：`hub.go` 约 1143：`noAnswer := len(targets) == 0 && head.Method != "session/request_permission"` → 约 1154-1157 回复 `no client connected`；离线推送只针对 permission（约 1147-1153）；约 1195 起，非 permission 请求只投递给一个客户端。
- **问题**：手机锁屏或在后台时，agent 发出 `elicitation/create`（App 在 `Protocol.kt` 约 446 声明了这个能力），立刻收到错误，这一轮可能因此失败。
- **修法**：把"需要用户回答"的方法归成一类，`session/request_permission` 和 `elicitation/create` 都属于它（如果代码里还有 secret 或 input 类的 agent 请求，也一起加进来）。这一类：
  - 没有目标客户端时保持挂起，沿用 permission 现有的 TTL 和超时处理；
  - 广播给所有订阅者，而不是只发一个；
  - 离线推送：elicitation 的文案为"Devin 有问题需要你回答"。
  - 客户端重连 attach 时能收到挂起中的请求（确认 permission 现有的补发机制同样覆盖 elicitation）。
- **测试**：没有客户端时 stub 发出 `elicitation/create` → 断言不立即回错误 → 客户端连上 attach → 收到请求 → 回答 → stub 收到回答。

### T2.3　devin 卡住不回复时，回合计数永远不归零【确认 · P1】
- **位置**：客户端发来的请求在 `pendingClient` 里没有超时，只有 `callDevin` 有（`hub.go` 约 1987）；只有进程死掉才会清零（约 576-581）。
- **修法**：
  1. 每个会话记录 `lastDevinActivity`（收到该会话的任何 devin 帧就刷新）。
  2. 新增 flag `-prompt-stall`（默认 `30m`；长时间跑测试的工具调用可能半天没输出，所以默认值要保守）。
  3. 有在途 prompt 且超过 stall 时长没有任何 devin 活动：先向 devin 发送 `session/cancel`；再等 60 秒仍没有该 prompt 的响应，就合成一个错误响应发给发起方（`-32000`，"Devin 长时间无响应，已结束本轮"），`s.running--`，广播 `turn_running(false)`；devin 之后迟到的真实响应直接丢弃（按 id 匹配，打日志）。
- **测试**：HANG 桩加上很短的 stall 时长 → 断言先发了 cancel、之后客户端收到合成错误、`turn_running(false)` 被广播、迟到的响应没有重复投递。

### T2.4　已托管会话再次 `session/load` 时，历史被追加进 journal【确认是 bridge 行为，界面影响疑似 · P1】
- **位置**：`hub.go` 约 1237（load 窗口内也执行 `appendLocked`）、约 1043-1055（load 结束广播 `session_resync`）。
- **验证**：两台客户端 A、B 都订阅同一个已托管的会话；A 触发 `session/load`；看 B 收到 resync 并重新 attach 后，转录里有没有重复消息；同时看 journal 条数是否翻倍。
- **修法（确认后）**：load 开始时如果会话已有 journal，就清空 journal 并让 `epoch++`；回放作为新的标准历史写入；`session_resync` 带上 `{epoch, reset: true}`。客户端收到 `reset: true` 时走完整重载（`beginLoad`，从 afterSeq=0 开始），清掉旧转录，不做增量合并。旧客户端读不到 `reset` 字段，就按现有行为处理（兼容）。
- **阶段 1 修正补充（保守收敛定稿）**：fresh epoch 本身超出 ring 时，没有任何自动恢复能可靠收敛——普通 `session/load` 只会再制造一个同样放不进 ring 的 epoch，曾评估的 `recoveryOnly` 免重置加载（replay 照流但结算时回滚 canonical journal）因正确性无法证明已整体移除，不进入实现。最终方案：bridge 对 pre-reset cursor 的 `needLoad` 响应带 `reset: true`（`epochStart > 1 && afterSeq < epochStart`，即连替代 epoch 也不可服务）；客户端命中 `needLoad && reset` 时 surface 终端错误（"重置后的历史超出 bridge 可回放范围，请升级/重启 bridge 或手动重新加载会话"），不做普通 load、不无限 retry；普通 `needLoad`（首个 epoch 截断、bridge 重启丢状态）仍可走 `session/load`。rollback 合并 snapshot 与 load-window canonical fact 后重新执行 ring cap 的逻辑保留。

### T2.5　单帧超过 8MB 会把整个 journal 清空【确认 · P2】
- **位置**：`hub.go` `appendLocked` 约 1716-1724：循环条件 `len(s.journal) > 0 && (… || s.jBytes > journalMaxBytes)` 会连刚追加的这一条也删掉。
- **修法**：条件改为 `len(s.journal) > 1 && (…)`，最新一条永远保留。
- **测试**：追加一条 9MB 帧 → 断言 journal 只剩这一条，`jBytes` 正确；之后再追加普通帧，旧的大帧被正常淘汰。

### T2.6　attach 回放全程持有全局锁【确认 · P2】
- **位置**：`hub.go` 约 1627-1632，在 `h.mu` 内回放最多 5000 条；jResp 条目每条要做两次 `json.Marshal`（`wrapEventFrame`，约 2097），`withSeq` 每次还复制一份帧。
- **修法**：在 `appendLocked` 写入 journal 时就把带 `_seq` 的帧和 jResp 的包装帧（`wrapped`）算好存进 `journalEntry`，回放时直接投递。**不要**把回放挪到锁外，否则会和 live 帧乱序。
- **测试**：加一个 benchmark：5000 条（其中 30% 是 jResp）attach 回放，记录改前改后的耗时，写进 progress.txt。

### T2.7　发送队列按条数限流，一次重连 attach 多个会话时可能被反复踢掉【疑似 · P2】
- **位置**：`hub.go` 约 60：`clientSendBuffer = journalMaxEntries + 512` 是每个客户端共用一个队列；满了就踢（约 1928-1934）。
- **验证**：测试里让一个慢客户端同时以 `afterSeq=0` attach 两个各 5000 条的会话，看是否被踢。
- **修法（确认后）**：改成按字节限流（每个客户端上限例如 64MB），踢之前先打日志；或者回放按批次投递，等客户端消费后再发下一批。

### T2.8　Bridge 小问题合集【确认 · P3】
1. `hub.go` 约 1823：`go killProcessTree(p.cmd)` 在 `p.cmd == nil`（进程还没起来）时什么都不做。改成先把 `alive` 置 false，让新请求不再路由到这个进程，再 kill。
2. `hub.go` 约 1848 的日志固定打印 `*idleTTL`，走 `orphanReapDelay` 时实际是 5 分钟，改成打印实际值；约 1839 计时器已经在跑时，较短的 TTL 也要能生效（Reset 成较小的值）。
3. 数据竞争：`c.id` 在约 1446 持锁写，却在 `client.go` 约 61 和 `main.go` 约 1261 不加锁读。改成 `atomic.Value` 或读时加锁；`go test -race` 验证。
4. `procDied` 只清零 running，没有清 `lastPrompter`，补上。
5. 约 1126：没有会话归属的 agent 请求，会从 `h.clients` 这个 map 里随便挑一个客户端（遍历顺序随机）。改为确定性选择：优先 `lastPrompter`，其次最近连接的客户端。
6. 约 507：`ReadBytes` 没有单行长度上限。改成 `bufio.Reader` 加自定义上限（32MiB），超限的行丢弃并记日志；约 507-510 去掉 `string(line)` 和 `[]byte(trimmed)` 两次复制，改用 `bytes.TrimRight`。
7. 约 2209-2215：改 id 时做 map 解析再重新编码，会把 `<>&` 转义成 `\u003c` 之类。改成按字节替换 id 字段，或者用 `json.Encoder` 并 `SetEscapeHTML(false)`。约 1247 每条 `session/update` 都再完整解析一遍，只为检测配置变更：先用 `bytes.Contains(line, []byte("config_option_update"))` 或 `current_mode_update` 预筛。
8. "投递对象是 loaders 还是 subs"的选择逻辑写了三遍（约 1176-1182、1254-1260 和 broadcast*），合并成 `s.audienceLocked()`。

---

## 批 3　转录性能地基

批 4 的活动行依赖本批，必须先做。

### T3.1　流式 tail 在页面根部收集，每次刷新整页重组【确认 · P2】
- **位置**：`ui/ChatScreen.kt` 约 99（另见 264、325）收集 tail；`ui/Transcript.kt` 约 280、292、352 把 tail 传给每一行；约 471-495 `remember(turn.work, tail)` 让每个可见的 WorkRow 都重新映射、新建列表。
- **修法**：`Transcript` 改为接收 `tail: State<ChatItem?>`（或 `() -> ChatItem?`），只在**用到 tail 的那一行内部**读取；只有 `item.id == tail.id` 的行才把 tail 合并进去，其余行完全不读。
- **验收**：Layout Inspector 的重组计数显示，流式输出期间只有正在流式的那一行在重组，ChatScreen 根部和其他行为 0。

### T3.2　diff 统计在主线程组合期间计算【确认 · P2】
- **位置**：`TranscriptModel.kt` 约 26-27 `Turn.diffStats by lazy`（首次读取在 `Transcript.kt` 约 497、954，也就是组合期间）；`ui/WorkLog.kt` 约 855-860 DiffCard 每次重组都数一遍 `oldText` 行数，没有 remember；`diffStatsOf` 也在组合期间执行。文件超过 4000 行（`tooLarge`）时虽然不显示正文，统计仍跑全文。
- **修法**：
  1. `Turn.diffStats` 改成构造参数，在 `buildTurns`（Default 线程）里算好。
  2. `ToolDiff`（或现有的 diff 承载类型）增加 `added`、`removed`、`oldLines` 字段，在构建模型时算好；DiffCard 只读字段。
  3. 新增一个全局的 `DiffStatsCache`，以 `ToolDiff` 实例（或 `oldText.hashCode()` 与 `newText.hashCode()` 的组合）为键缓存结果。
- **验收**：在主线程 trace 里搜不到 `diffStats`、`workDiffStats`、`diffStatsOf`。

### T3.3　会话级 diff 每次结构性重建都全量重算【确认 · P2】
- **位置**：`TranscriptModel.kt` 约 314-329 `buildSessionDiffs`。
- **修法**：复用 T3.2 的 `DiffStatsCache`，内容没变的 diff 直接取缓存；合并结果按 turn 缓存，只有变化的 turn 重算。
- **测试**：构造 200 个 diff 的会话，只改最后一个工具 → 断言只重算 1 个（用计数桩）。

### T3.4　DiffBody 缓存键是长度或行数【疑似 · P2】
- **位置**：`ui/WorkLog.kt` 约 941-947、858。
- **问题**：内容变了但长度相同时，会显示旧的 diff。
- **修法**：缓存键改成内容哈希（或者对象引用加内容哈希）。
- **测试**：同长度不同内容的两段文本，断言两次 diff 结果不同。

### T3.5　每秒一次的计时让整个 WorkRow 重组【确认 · P2】
- **位置**：`ui/Transcript.kt` 约 501-516、632：`elapsed` 在 WorkRow 作用域里读取（Row、Column 是 inline，没有独立的重组范围），注释却说是"叶子组件"。
- **修法**：抽出 `@Composable fun LiveElapsedText(startedAtMs: Long, style: TextStyle, color: Color)`，计时 state 只在它内部读；字体加 `fontFeatureSettings = "tnum"`；改正注释。
- **验收**：Layout Inspector 显示每秒只有 `LiveElapsedText` 重组一次。

### T3.6　状态六边形每帧重组【确认 · P2】（并行方案中由 D 完成）
- **位置**：`ui/Workbench.kt` 约 80-89 `StatusHexagon` 在组合阶段读取动画透明度（`Transcript.kt` 约 422 的状态行、约 1452 的计划条目都在用）。
- **修法**：透明度挪到 `graphicsLayer { alpha = … }` 或 `drawBehind` 的 lambda 里读；停止脉冲时用 `Animatable` 以 `motion.fast()` 回到 1，不要从约 0.45 直接跳到 1（同 M18）。

### T3.7　大会话回放时有 O(n²) 复制【确认 · P2】
- **位置**：`SessionStore.kt` 约 3350-3354（staged 每帧 `transform` 后再 `toMutableList`，复制两次）；约 3453-3461（超过 1500 条后，每次 append 都新建 HashSet 并过滤 `_turnTimes`）；约 3440（每次流式 flush 都复制整个列表并拼接字符串）。
- **修法**：staged 期间用一个 `ArrayList` 原地修改，commit 时一次性发布；`capMessages` 改成超过阈值（例如 1500 + 200）时才批量裁剪一次，裁剪时再清理 `_turnTimes`；流式 flush 只替换最后一项（`list.toMutableList().also { it[last] = … }` 仍是 O(n)，可接受，但不要再做额外的拼接复制）。
- **测试**：回放 5000 条帧的单测，记录耗时；断言结果与旧实现一致（同样的 ChatItem 列表）。

### T3.8　回放后列表被拉回底部，展开状态丢失【确认 · P2】
- **位置**：`ui/ChatScreen.kt` 约 208-215：只要 `lastUserId` 变化就 `animateScrollToItem(0)`；session/load 重放时 `nextItemId` 不重置，id 全部重新生成；`expandedWork`（约 153）以 `turn.key`（user item id）为键。
- **修法**：
  1. 只有新增的、**不是回放来的**（`!isReplay`）User 条目才滚到底。
  2. 展开状态改用稳定键：优先用协议里的消息标识（如果 `ChatItem` 有对应字段）；没有就用 `"${userText.hashCode()}#${同文本出现序号}"`。
- **验收**：往上翻到历史中段，触发一次断线重连（needLoad）→ 滚动位置不变，展开过的 WorkRow 仍是展开状态。

### T3.9　流式代码块挂着 animateContentSize【确认 · P2】
- **位置**：rerere `HighlightCodeBlock.kt` 约 351。
- **问题**：每来一个 chunk 就触发一次弹簧高度动画，LazyColumn 的条目每帧重新测量；内容被裁切、跟不上文字，像"橡皮筋"。
- **修法**：只在用户切换自动换行时开启（例如 `if (!streaming && wrapToggled)`），流式增长期间不做动画。
- **验收**：流式输出一段 200 行代码时，没有裁切和回弹；该条目每个 chunk 只测量一次。

### T3.10　流式快速路径漏比 `subagentTurnIds`【确认 · P3】
- **位置**：`SessionStore.kt` 约 526-544。
- **修法**：把 `subagentTurnIds` 加进快速路径的相等判断；不相等就走结构性重建。

---

## 批 4　活动行可见化

### 4.1 目标
用户反馈：手机上一直显示折叠的"工作中"，看起来像卡住了。目标样式参考 Devin 桌面端：

```
⌄ 工作中 3:12 · 第 12 步 · +144 −2          ← 头部行（运行中带 steppedShimmer）
  思考 ›                                   ← 思考折叠成一行；只有最新一条显示单行预览
  ┌ SelectedMealFeeDialog.vue   +1 −1 ┐    ← 编辑工具直接显示 DiffCard（正文默认 6 行）
  └──────────────────────────────────┘
  思考 ›
  ▸ 读取 3 个文件                           ← 只读工具连续 ≥2 个时合并成一组（沿用 groupWorkEntries）
  $ go test .                    ✓          ← 命令一行，输出折叠
  （agent 正文按时间顺序穿插在步骤之间）
```
回合结束后，整轮折叠成一行："工作了 9 分 43 秒 · 23 步 · +144 −2"。

### 4.2 现状（为什么像卡住）
- `ui/ChatScreen.kt` 约 153 `expandedWork` 初始为空；`ui/Transcript.kt` 约 355 只有 `== true` 才展开；约 701-709 只有展开时才组合 `WorkLogColumn`。
- 折叠态只有：标题"工作中 · m:ss"（约 627-642）、一行 currentStep（约 672-700，只认 `in_progress` 工具，否则固定显示"思考中/回复中"），以及最多 4 行思考预览（约 581-607）。
- 思考、工具、问答都被排除在正文行之外（`TranscriptModel.kt` 约 207-214）。
- 就算展开，`ui/WorkLog.kt` 约 165 `stickToEnd = false`，日志停在顶部，320dp 高度上限之下看不到新步骤。

### T4.1　活动状态判定【确认 · P1】（并行方案中由 C 在阶段 1 完成）
- **位置**：`TranscriptModel.kt` 约 234-252 `runningDetail`；`ui/Transcript.kt` 约 522；`ui/WorkLog.kt` 约 468、751。
- **问题**：
  1. 只把 `in_progress` 当活动。工具以 `pending` 新建（`SessionStore.kt` 约 1013），agent 直接从 pending 跳到 completed 时，整个过程都显示"思考中"，没有转圈图标。
  2. `runningDetail` 在**整个会话**范围里找 in_progress 工具；早先被打断的轮次留下的残留会一直显示。只要会话里出现过 Thought，就恒定显示"思考中"。
- **修法**：
  1. 新增 `internal fun ChatItem.isActiveTool() = kind == Kind.Tool && (status == "pending" || status == "in_progress")`，以上三处统一用它。
  2. `runningDetail` 只在**最后一轮**的 `body` 里找，按时间顺序取最新一条活动（最新的活动工具，否则最新的 Thought 是最后一条时显示"思考中"，否则最后是 Agent 文本时显示"回复中"）。
- **测试**：构造"上一轮残留 in_progress + 本轮只有 pending 工具"的消息列表 → 断言 runningDetail 是本轮 pending 工具的标题。

### T4.2　行模型：运行中的轮次展开成逐步的行
- **位置**：`TranscriptModel.kt` `RowKind`（约 124-136）、`buildTranscriptModel`（约 171-218）、`Turn`（约 15-28）。
- **新增**：
  ```kotlin
  sealed interface RowKind {
      // 已有：Status / Work / Body / User / Queue
      /** 运行中轮次的头部行；与已结束轮次的 Work 行共享 LazyColumn key（"w$turnKey"）。 */
      data class WorkHeader(val turnKey: Long) : RowKind
      /** 运行中轮次的一个步骤：Step（单个思考或工具）或 ToolGroup。 */
      data class WorkStep(val turnKey: Long, val entryKey: String, val newest: Boolean) : RowKind
      /** 超过 LIVE_STEP_CAP 时，更早的步骤折叠成一行"更早 K 步 ›"。 */
      data class WorkOlder(val turnKey: Long, val hidden: Int) : RowKind
  }
  ```
  `TranscriptModel` 新增 `workEntryByKey: Map<String, WorkEntry>`。
- **构建规则**（最后一轮且 `running == true`，并且用户没有手动收起它）：
  1. 按 `turn.body` 的**原始时间顺序**遍历：连续的 Thought/Tool 项组成一段，对每段调用 `groupWorkEntries(段)`，每个 entry 输出一个 `WorkStep`；Agent 正文等非工作项照常输出 `Body`；`Answered` 归入工作段。这样步骤和正文按时间交错。
  2. entry 的键：`Step` 用 `"s${item.id}"`；`ToolGroup` 用它现有的 `key`。
  3. 步骤总数超过 `LIVE_STEP_CAP = 40`，且用户没有点过"显示全部"时：只为最近 40 步输出 `WorkStep`，更早的部分输出一个 `WorkOlder(hidden = K)`。"显示全部"的状态作为 `buildTranscriptModel` 的参数传入（`showAllLiveSteps: Set<Long>`）。
  4. 段落顺序是"头部 → 步骤/正文 … → 最新"。rows 是反向列表（index 0 在视觉底部），所以按反序 add。
  5. `newest = true` 只给最新的一个 WorkStep（用于单行思考预览和 shimmer）。
- **已结束的轮次**：保持现状，只输出一个 `RowKind.Work`。用户手动展开时沿用现有的 `WorkLogColumn`。
- **用户在运行中手动收起**：头部行点击收起 → 这一轮回退为单个 `Work(live = true)` 行（现有的紧凑样式）。收起状态作为参数 `collapsedLiveTurns: Set<Long>` 传入。
- **测试**（纯函数单测）：
  - 运行中轮次：rows 里依次出现 WorkHeader、交错的 WorkStep/Body，顺序与 body 时间顺序一致。
  - 运行结束（running=false）后同一轮只剩一个 Work。
  - 两次重建之间，键保持稳定。
  - 45 步时，输出 1 个 WorkOlder(hidden=5) 和 40 个 WorkStep。

### T4.3　渲染
- **LazyColumn key 与 contentType**：
  - `WorkHeader` 与已结束的 `Work` 都用 key `"w${turnKey}"`。这样回合结束时 LazyColumn 把它当同一项，头部原地变成折叠行，步骤行淡出，不会整块跳动。
  - `WorkStep` 的 key：`"ws${turnKey}:${entryKey}"`；contentType 按类别分：`thought` / `tool` / `edit` / `exec` / `group`。
  - `WorkOlder` 的 key：`"wo${turnKey}"`。
- **从 WorkLog.kt 抽出可复用的单步组件**：`@Composable fun WorkStepRow(entry: WorkEntry, live: Boolean, newest: Boolean, …)`。现有 `WorkLogColumn` 里每一步的渲染改为调用它，确保展开后的已结束轮次和运行中的逐步行视觉一致。
- **各类步骤的样式**：
  - **思考**：一行"思考 ›"；`newest` 时在后面追加一行思考内容预览（maxLines = 1，省略号），点击展开全文（`motion.expandIn()` / `collapseOut()`）。
  - **编辑类工具（有 diff）**：直接显示 DiffCard。正文默认显示 6 行，"展开全部"再显示完整内容；卡片头可以整体折叠，状态按 `item.id` 存在 `rememberSaveable` 的 map 里。
  - **执行命令**：一行 `$ 命令`，右侧显示状态（运行中转圈 / ✓ / ✕）；输出默认折叠。
  - **只读工具组**：一行"读取 N 个文件 ›"，展开后列出每个文件。
  - **活动中**的步骤（`isActiveTool()`）：标题加 `steppedShimmer()`，右侧转圈。
- **头部行**：`⌄ 工作中 <LiveElapsedText> · 第 N 步 · <TurnDiffStatPill>`。
  - 计时用 T3.5 的叶子组件；步数用 `RollingNumber`；diff 统计来自 T3.2 预先算好的值。
  - 点击切换"逐步展开 ↔ 紧凑"。
- **自动跟随**：利用 reverseLayout 底部锚定。用户在底部时，新步骤自然出现在底部；用户往上翻时不打扰。不要新增 scrollTo 逻辑。
- **结束时**：头部行的文字用 `motion.swap()` 从"工作中 …"切换到"工作了 9 分 43 秒 · 23 步 · +144 −2"；步骤行通过 `animateItem(fadeOutSpec = motion.exit(), placementSpec = motion.spatial())` 退出。
  - 用户在运行中手动展开过的 DiffCard 或思考，结束后这一轮保持展开（把这一轮写进 `expandedWork`）。
- **嵌套的 WorkLogColumn**（已结束轮次手动展开时使用）：`ui/WorkLog.kt` 约 165 `stickToEnd` 的初值改为 `live`；改正约 163-164 的注释（t3code 运行中的分组会跟随到底：`thread-work-log.tsx` 约 442、725）。

### T4.4　性能约束（必须满足）
- 每个步骤是 LazyColumn 的独立条目，不能再把整轮塞进一个 Column。
- DiffCard 的代码行用固定行高，去掉 `IntrinsicSize`（`ui/WorkLog.kt` 约 1032、1070）。
- diff 计算和统计都在后台线程完成（批 3）。
- tail 只影响它自己那一行（T3.1）。

### 4.5 验收
- 视觉对照：运行中的轮次和 4.1 的示意一致，截图存到 `docs/v0.2.4/screenshots/activity-*.png`。
- 一个 200 步的回合：在 120Hz 设备上滚动，P90 帧耗时 ≤ 8ms（测量方法见附录 A）。
- 回合结束时没有跳动：头部原地变成折叠行，上方内容不被顶开。
- session/load 回放出来的历史轮次全部是折叠的已结束样式。
- 工具从 pending 直接变成 completed 时，界面上能看到这个工具的步骤行（不再一直显示"思考中"）。

---

## 批 5　计划卡片（输入框上方）

### 5.1 目标
计划固定在输入框上方，默认折叠，只显示正在进行的那一项，可以展开看全部。

```
┌───────────────────────────────────────────┐
│ ● 计划 3/7 · 接入打印小票的服务端时间        ›│   ← 折叠态，44–48dp
│ ▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂░░░░░░░░░░░░░░░░░░░    │   ← 细进度条
└───────────────────────────────────────────┘
[ 输入框 ……………………………………………………… ➤ ]
```

### 5.2 现状
- 整个会话只有一个原位更新的 `Kind.Plan` 条目：`SessionStore.kt` 约 1098-1101 → `upsertPlan`（约 3755-3769），用 `planItemId` 记录；`ChatItem.planEntries`（`SessionModels.kt` 约 133）。它停在第一次收到计划的那一轮，会话一长就被滚出屏幕。
- 渲染：`ui/Transcript.kt` 约 840 → `PlanCard`（约 1336-1507），默认展开，全部完成时折叠（约 1353）；条目为空时直接 return，但仍留下一个空行。
- `planItemId` 在 `beginLoad`（约 776）和缓存恢复（约 3686）时重置。

### T5.1　数据
- `TranscriptModel` 新增：
  ```kotlin
  @Immutable data class PlanDock(
      val planItemId: Long,
      val entries: List<PlanEntry>,
      val done: Int,
      val total: Int,
      /** 第一个 in_progress；没有就取第一个 pending；全部完成为 null。 */
      val current: PlanEntry?,
      /** entries 的内容哈希：用户关闭后，计划有变化时重新出现。 */
      val contentHash: Int,
  )
  val activePlan: PlanDock? = null
  ```
  在 `buildTranscriptModel` 里（后台线程）从最后一个 `Kind.Plan` 条目推导；没有条目或 `entries` 为空时为 null。
- 转录里原来的 PlanCard 位置改成一条安静行："计划已更新 3/7 ›"（样式同系统行）。点击它展开 dock。原 `PlanCard` 的"复制 / 保存 plan.md"功能挪到 dock 的展开态里。
- `upsertPlan` 原位更新时**不要**再把 `streamingId` 置空（`SessionStore.kt` 约 3756），否则紧接着的 agent 文本会另起一个气泡，代码块可能被拆断【疑似】。只有新建计划条目时才置空。

### T5.2　组件 `ui/PlanDock.kt`
- **位置**：`ui/ChatScreen.kt` 中 `SecretRequestCard(...)`（约 456）之后、`Composer(...)`（约 465）之前。Composer 自带 `imePadding`（`Composer.kt` 约 336-341），dock 放在它前面会被键盘自然顶起。宽度沿用 `widthIn(max = 720.dp)` 加左右 16dp。
- **折叠态**：
  - 左侧 `StatusHexagon`（进行中带脉冲）；
  - "计划 " + `RollingNumber(done)` + "/" + total + " · " + current.content（单行省略）；
  - 右侧 › 图标（展开时旋转 90°，`motion.fast()`）；
  - 底部 2dp 进度条：宽度比例 `done/total`，用 `animateFloatAsState(motion.spatial())`；
  - 整行可点，触控高度 ≥ 48dp，`contentDescription` = "计划，已完成 3 项，共 7 项，当前：…"。
- **展开态**：全部条目，每项前面是状态图标（完成 ✓ / 进行中 hexagon / 待办 ○），高度上限 240dp、内部可滚动；底部操作："复制""保存 plan.md"。展开收起用 `motion.expandIn()` / `collapseOut()`。
- **状态保存**：展开状态和"已关闭"状态用 `rememberSaveable(ui.sessionId)` 保存；切换会话时重置。
- **显示规则**：
  - `activePlan == null` → 不显示。
  - 键盘弹出（`WindowInsets.isImeVisible`）→ 自动折叠（不隐藏）。
  - 有权限、提问或密钥卡片 → 隐藏（同 `ContextChip` 约 418-421 的规则）。
  - Composer 有 `/`、`@` 弹出框或排队编辑横幅（`Composer.kt` 约 347-402）→ 隐藏。需要把这几个状态从 Composer 提升出来（例如 `onOverlayVisibleChange` 回调或 hoisted state），不要在 ChatScreen 里复制判断逻辑。
- **退场**：
  - 全部完成且 `!running` → 显示"计划完成 7/7 ✓" 3 秒，然后 `motion.sinkOut()`。
  - 用户点 × 关闭 → 记住 `contentHash`；计划内容变化（hash 改变）时重新出现。
- **入场**：`motion.riseIn()`（从输入框方向升起）。

### 5.3 验收
- 长会话里计划始终可见；默认是折叠的一行。
- 键盘弹出时 dock 跟着上移并折叠，不遮挡输入框，不出现双重 inset。
- 有审批卡片时 dock 隐藏，审批结束后恢复。
- 在"减少动态效果"下，所有过渡退化为短淡入淡出或直接切换。
- 截图存到 `docs/v0.2.4/screenshots/plan-*.png`（折叠、展开、完成、键盘弹出四张）。

---

## 批 6　实时活动（通知）

### 6.1 现状（为什么单调）
单会话卡片（`SessionService.kt` `buildNotification` / `applyStatusStyle`）：
- 标题固定为"Devin 正在工作"（约 323）；
- 正文是 `runningDetail ?: "处理中"`（`LiveStatus.kt` 约 116），而 runningDetail 常常卡在"思考中"（T4.1 已修）；
- 进度条永远是不确定进度（约 241-244）；状态文字固定为"工作中"（约 245）；
- 唯一的按钮"打开"（约 197）与点击卡片（约 196）效果相同，等于占掉了唯一的按钮位；
- 失败卡片只写"本轮失败"（`LiveStatus.kt` 约 130），不显示原因。

### T6.1　前置：更新管线移到服务里
即 T1.8。必须先完成。

### T6.2　断线重连后计时从 0 重新开始【确认 · P2】
- **位置**：`ConnectionManager.kt` 约 1091-1117：计时起点 `turnStart` 只在 running 上升沿取当前时间。`onDisconnected` 把 running 置为 false（`SessionStore.kt` 约 1175-1198），重连后再变 true，`turnStart` 被重置；而且断线引起的下降沿会被当成"完成"（`finished = Done`）。App 启动前或其他设备发起的回合，计时也只能从 App 得知的那一刻算起。
- **修法**：
  1. **bridge**：`Session` 新增 `turnStartedAt int64`（Unix 毫秒），`s.running` 从 0 变 1 时赋值，归零时清零；`_devingo/turn_running` 标记里带上 `startedAt`；attach 结果和 needLoad 结果里也带上（字段可选）。
  2. **app**：`SessionStore` 记录 hub 下发的 `turnStartedAtMs`，通过 `UiState` 暴露；`ConnectionManager` 计时以它为准。没有这个字段（旧 bridge）时，沿用本地 `turnStart`，但**因断线（`reconnecting == true`）引起的下降沿不重置 `turnStart`，也不标记 finished**。
  3. 应用内的悬浮胶囊和 WorkRow 头部计时也优先使用 `turnStartedAtMs`。
- **测试**：bridge：断言 `turn_running(true)` 帧带 `startedAt`，且 attach 结果一致；app：运行中断线 → 重连 → 断言 `turnStart` 不变，没有产生 Done 卡片。

### T6.3　LiveStatus 扩展字段
`LiveStatus` 新增（全部有默认值）：
```kotlin
val action: String? = null,        // 当前动作，例如"编辑 SelectedMealFeeDialog.vue"或"运行 go test ."（不带" · N 步"）
val steps: Int = 0,
val filesChanged: Int = 0,
val added: Int = 0,
val removed: Int = 0,
val planDone: Int = 0,
val planTotal: Int = 0,
val planCurrent: String? = null,
val queued: Int = 0,
val errorSummary: String? = null,  // 失败原因的第一行，最长 80 字
```
- 摘要由 F 新建的 `LiveSummary.kt` 计算（契约 C7）：action、steps、本轮 diff 统计（C4）、filesChanged、plan 进度（直接取最后一个 `Kind.Plan` 条目，不依赖批 5）。在 `ConnectionManager` 的 combine 里、Default 线程上调用，**不修改 `TranscriptModel.kt`**。`runningDetail` 保留，给悬浮胶囊兼容使用。
- `deriveLiveStatus` 增加对应参数并填充；失败时 `errorSummary` 取本轮最后一条 `Kind.Error` 的第一行。
- `SessionService.update()` 和 `ACTION_UPDATE` 的解析都要新增这些 extras，保证 `START_STICKY` 重启后能还原同样的卡片。

### T6.4　单会话卡片的信息分层
| 状态 | 标题 | 正文 | subText | shortCriticalText | 进度 |
|---|---|---|---|---|---|
| Working | 会话名或项目名 | `action`，为空时"思考中" | "第 12 步 · +144 −2 · 排队 2"（为 0 的部分省略） | 有计划时为"3/7"，否则为"工作中" | 有计划：分段进度（见下）；否则不确定进度 |
| NeedsPermission | 不变 | 不变 | "第 12 步" | 不变 | 不变 |
| NeedsInput | 不变 | 问题摘要（第一行） | "第 12 步" | 不变 | — |
| Done | 会话名 | "已完成 · 用时 9:43 · 5 个文件 +144 −2" | — | "已完成" | — |
| Failed | 会话名 | "失败：<errorSummary>" | "用时 9:43" | "失败" | — |

- **分段进度**：`NotificationCompat.ProgressStyle()`，每个计划项一个 `Segment`（等长），已完成的用主色，进行中的用次色，待办的用 surfaceVariant；`setProgress(planDone)`，进行中的那一项加 `Point`。先确认当前 `androidx.core` 版本有这些 API；没有就退回 `setProgress(planTotal, planDone, false)`。
- 计时（`setUsesChronometer` / `setWhen`）用 T6.2 的开始时间。

### T6.5　操作按钮
- 删掉重复的"打开"按钮（`SessionService.kt` 约 197），点击卡片仍打开对应会话。
- **Working**："停止"按钮。新增 `ACTION_STOP_TURN`（加在 `PermissionActionReceiver` 里，或者新建一个同样模式的 `TurnActionReceiver`，记得在 manifest 注册），带 `sessionId`；收到后找到对应的 `SessionStore` 调用 `cancelTurn()`，然后刷新卡片。PendingIntent 的 requestCode 按 sessionId 区分（参考现有的 `requestKey`）。
- **NeedsPermission**：保持现有的允许和拒绝按钮。
- **Done**：有 diff 时显示"查看改动"，打开 App 并直接进入该会话本轮的 review sheet（Intent 额外参数 `EXTRA_OPEN_REVIEW = true`）。F 负责通知按钮和 `MainActivity` 把参数传进 ChatViewModel；ChatScreen 打开 sheet 的部分在阶段 3 由主代理完成。
- **Failed**：保留点击打开即可，不额外加按钮。
- **（可选，不强制）** NeedsInput 和 Done 用 `RemoteInput` 直接回复。先确认 elicitation 的 schema 是否是纯文本；不是就不做。

### T6.6　多会话聚合卡片
- 读 `notification/SessionActivity.kt`（`aggregateActivity`、`displayStatus`）和 `ActivityPresentation`。
- 每一行补上 `action` 和"第 N 步"；有计划时显示"3/7"。
- 新字段也走 `activity_*` extras（只用字符串），保证重启后能还原。

### T6.7　更新频率
- 保持 `distinctUntilChanged()` 加 `debounce(300)`；步数变化导致的更新，每张卡片最多每秒 1 次（在 snapshot 层对 steps 做节流）。Android 对通知更新有频率限制，超过会被系统丢弃。

### 6.8 验收
- Android 16 真机：Working 卡片显示当前动作、步数、diff，有计划时显示分段进度；"停止"能在不打开 App 的情况下结束本轮。
- 断线重连后计时连续，不归零，也不出现假的"已完成"。
- 划掉 App 后卡片仍在更新（T1.8）。
- 完成卡片的"查看改动"直接进入 review sheet。
- 截图存到 `docs/v0.2.4/screenshots/live-*.png`（Working 有计划、Working 无计划、Done、Failed、聚合卡片）。

---

## 批 7　动效统一

### 7.1 原则（判断任何一处动效的标准）
按**状态变化**审视界面：出现、消失、移动、变大小、换内容、换图标、数值跳动、按下、加载、完成、出错，每一处都问一句：用户看得懂吗？是突然跳过去的，还是有来有去、交代清楚了？
- 动效是在解释发生了什么：东西从哪来、到哪去、和什么有关，而不是装饰。
- 整个项目一套语言：同一类变化用同一种曲线和节奏。
- 克制：快、轻、不抢戏；用户反复做的操作要更快，宁可少动也不乱动。
- 跟手、可打断：拖动和调整大小时直接跟手，动画进行中再次操作也能自然接上（位置和尺寸一律用 spring）。
- 不付性能代价：尽量只改 `graphicsLayer`；长内容里也要稳定满帧。
- 不引入新问题：不抖、不闪、不重排、不溢出，尊重系统的"减少动态效果"。

### 7.2 Token：沿用 `ui/Motion.kt` 的 `MotionScheme`
| 用途 | 用法 |
|---|---|
| 按压、勾选、图标切换、chevron、复制反馈 | `motion.fast()`（spring 1.0 / 1600，约 150ms）；`IconSwap`、`pressScale` |
| 展开折叠、卡片、横幅、胶囊尺寸、列表让位 | `motion.spatial()`（spring 1.0 / 500，约 280ms）；`expandIn()` / `collapseOut()` |
| 页面推入/返回、长距离移动、共享元素 | `motion.slow()`（spring 1.0 / 220，约 420ms） |
| 透明度、颜色 | `motion.enter()`（180ms 减速）/ `motion.exit()`（120ms 加速） |
| 从底部出现（输入框上方的卡片、dock、胶囊） | `riseIn()` / `sinkOut()` |
| 从顶部出现（横幅） | `dropIn()` / `liftOut()` |
| 同一位置换文字或状态 | `swap()` |
| 计数增减、步骤推进 | `roll(forward)`、`RollingNumber` |
| 循环动画（扫光、脉冲） | `steppedShimmer()`（`ui/WorkShimmer.kt`）；脉冲 900ms 往返 |

- 规则：位置、尺寸、缩放用 spring（被打断时保留速度，能自然接上），带 `IntOffset/IntSize.VisibilityThreshold`；透明度用 tween；退出比进入快；列表新项上升 8–12dp（`Transcript.kt` 里现有 FreshEntry 是 25dp，改成 10dp）；打字触发和逐 chunk 的变化不做动画；用户主动发起的大块变化才用 `spatial()` 或 `slow()`。
- 原有 Transcript 的 token 映射：`DISCLOSURE` → `spatial()`；`FADE_IN/OUT` → `enter()/exit()`；`ENTRY` → `spatial()` + `enter()`。映射完删掉旧常量。

### T7.0　"减少动态效果"做成实时监听，并加应用内开关【确认 · P2】
- **位置**：`ui/Workbench.kt` 约 52-62 `isReducedMotion()` 用无 key 的 `remember` 只读一次、不监听，并且只判断 `== 0f`；`ui/theme/Theme.kt` 约 117-122 用它构造 `MotionScheme`。
- **修法**：
  1. 新增 `@Composable fun rememberSystemReducedMotion(): State<Boolean>`：用 `ContentObserver` 监听 `Settings.Global.ANIMATOR_DURATION_SCALE` 和 `TRANSITION_ANIMATION_SCALE`，任一为 0 即为 true；在 `DisposableEffect` 里注册和注销。
  2. `Prefs` 新增 `reduceMotion: Boolean`（默认 false），设置页"外观"分组加一个开关"减少动态效果"，变化时 bump `settingsVersion`。
  3. `DevinGoTheme`：`MotionScheme(reduced = systemReduced || prefs.reduceMotion)`。
  4. `MotionScheme` 在 reduced 下：spatial/fast/slow → `snap()`；enter/exit → `tween(80)` / `tween(60)`（保留极短的淡入淡出，参照 iOS 的语义：位移改成淡变，不是一刀切成全无）；循环动画全部停掉。改正 Motion.kt 顶部"every spec collapses to snap"的注释。
  5. `isReducedMotion()` 改为返回 `LocalMotion.current.reduced`，现有调用点不用改。
  6. 不要再手动乘 animator scale，Compose 已经乘过一次。
- **验收**：开发者选项里把动画缩放改为"关闭"，**不重启 App**，所有动画立即变成直接到达终态；应用内开关打开时，只剩短淡入淡出。

### T7.1　全量替换零散写法【确认】
- 用下面的命令找出所有零散写法，逐个改成 7.2 的 token：
  ```
  rg -n "tween\(|spring\(|fadeIn\(\)|fadeOut\(\)|expandVertically\(\)|shrinkVertically\(\)|scaleIn\(\)|animateContentSize\(\)|slideIn.*\{\}" app/app/src/main/java/com/devingo/app/ui -g "!Motion.kt" -g "!WorkShimmer.kt"
  ```
- 当前已知分布（2026-11-25 审查时）：
  - 时长有 12 种：100、120、140、150、160、180、200、220、240、900、1200、1400ms；
  - 默认 spring 写法共 65 处：`fadeIn()` 17、`fadeOut()` 16、expand 10、shrink 12、`animateContentSize()` 8、slide 7；
  - 曲线有 4 种：FastOutSlowIn、FWC 的 easeOutCubic、Linear（rerere）、默认 spring。
- **验收**：上面的命令只剩下有注释说明理由的例外（例如脉冲 900ms），例外清单写进 progress.txt。

### T7.2　按状态变化修复的清单

#### A. 高优先级（高频操作，或跳变明显）

**M1　流式代码块高度动画**：即 T3.9。

**M2　尺寸动画嵌套**【确认】
- 位置：`ui/WorkLog.kt` 约 307+331、399+432、487+553、757+794；`ui/Transcript.kt` 约 1365+1424；`ui/Composer.kt` 约 408 + 413/420。
- 现象：外层 `animateContentSize`（默认 spring）加内层 `expandVertically`（又一个 spring），两套时钟同时驱动高度，展开时出现二次缓动或轻微回弹。WorkLog 外面还有 maxH 动画（`WorkLog.kt` 约 129），再加上 stickToEnd 的 scrollTo，三者叠在一起。
- 修法：删掉外层 `animateContentSize`，只保留 `AnimatedVisibility(enter = motion.expandIn(), exit = motion.collapseOut())`；maxH 改成固定上限。

**M3　输入框获得焦点时，从胶囊切到展开态**【确认】
- 位置：`ui/Composer.kt` 约 450-455、497-511，以及约 590 的第二个 `ComposerSendArea`。
- 现象："+"按钮和发送钮都是 `if (!expanded)` 直接移除；发送钮在第二处重新创建，等于从行尾瞬移到工具栏右下角；只有工具栏在做 160ms 淡入。
- 修法：用 `LookaheadScope` 加 `Modifier.animateBounds(lookaheadScope, boundsTransform = { _, _ -> motion.slow() })`（或 `SharedTransitionLayout` 的 `sharedElement`），让同一个发送钮平移过去；"+"用 `popOut()`；工具栏用 `enter()` 淡入。

**M4　发送钮在 Disabled 和 Send 之间闪一下**【确认】
- 位置：`ui/Composer.kt` 约 781-812、773-777。
- 现象：两个状态是同一个箭头，但 `AnimatedContent` 按枚举值切换；输入第一个字或清空时，箭头缩到 0.8 再淡入，平白闪一下；底色从灰到黑是瞬切。
- 修法：`AnimatedContent` 加 `contentKey = { it == SendState.Stop }`，只有 Send↔Stop 才做 `iconSwap()`；底色用 `animateColorAsState(motion.enter())`。

**M5　权限、提问、密钥卡片的出现和处理完成**【确认】
- 位置：`PermissionCard.kt` 约 91-97、`PendingUserInputCard.kt` 约 95-101、`SecretRequestCard.kt` 约 75-81。
- 现象：只做了 slide 加 fade，没有 expand。出现时上方转录区第一帧就让出整张卡的高度（跳变）；退出时位置一直占着，结束瞬间转录区才回落。进入用 MediumLow、退出用默认 spring，进出不对称。连续两个权限请求（A→B，中间没有 null）时内容瞬间替换；`showDetails`（`PermissionCard.kt` 约 115）没有按请求作 key，上一张卡的展开状态会带到下一张。
- 修法：enter = `expandVertically(motion.spatial(), expandFrom = Alignment.Bottom) + riseIn()`，exit 对称（`shrinkVertically + sinkOut()`）；卡片内容用 `AnimatedContent(targetState = p.requestId, transitionSpec = { motion.swap() })`；`showDetails` 改成 `remember(p.requestId)`。

**M6　连接断开/重连横幅**【确认】
- 位置：`ui/ChatScreen.kt` 约 994-1011。
- 现象：默认 `AnimatedVisibility`；退出时 content 已经是 null，文字变空、颜色被重置，只剩一条空灰条在收起（闪）；状态之间的文案和颜色是瞬切；横幅会把整个 LazyColumn 往下推，每帧重新布局。
- 修法：保留最后一个非空内容（同 Composer 的 lastTrigger 做法）；文案用 `swap()`；颜色用 `animateColorAsState(motion.enter())`；入场退场用 `dropIn()` / `liftOut()`。优先改成浮在转录区顶部的浮层（不推布局）。

**M7　Sheet 被父级直接关掉**【确认】
- 位置：`ui/ChatScreen.kt` 约 536、573、693、713、732、736。
- 现象：直接把状态置为 false 或 null，ModalBottomSheet 从组合中移除时没有退出动画，瞬间消失。"定位引用""编辑排队""重命名成功"都走这条路径。
- 修法：给 `DevinSheet` 增加 `closeSignal`（或 `requestDismiss()`）；父级改成先 `sheetState.hide()`，在 `invokeOnCompletion` 里再置空状态。

**M8　工具完成时转圈直接变成结果**【确认】
- 位置：`ui/WorkLog.kt` 约 519-550。
- 现象：`when` 直接换组件，转圈瞬间变成空白、chevron 或 ✕，没有"成功"反馈；"已复制"也是瞬切。
- 修法：尾部用 `IconSwap(state = status)`；完成时先显示 ✓ 约 600ms 再变成 chevron（只对 live 的步骤，回放不播）。

**M9　WorkRow 的状态切换**【确认】
- 位置：`ui/Transcript.kt` 约 558-580、627-656、641。
- 现象：占位行"正在思考…"换成完整行（`return@Column`）时高度瞬变，reverseLayout 下上方内容被顶开；"工作中 · m:ss"变成"工作了 N 秒 · N 步"是瞬切；计时 Text 没有 tnum，宽度每秒抖动，连带后面的"· N 个失败"一起动。
- 修法：占位行和完整行放进同一个 `AnimatedContent`，`transitionSpec = { motion.swap() }`；标题用 `swap()`；计时用 T3.5 的 `LiveElapsedText`（带 tnum）。

**M10　浮动胶囊（FloatingWorkingControl）**
- 【确认】`FWC.kt` 约 132 `if (hasCapsule)` 让胶囊瞬间消失，只剩 ↓ 按钮，Row 重排后按钮位置跳一下。
- 【确认】约 177-207 子代理、排队分段直接出现或消失，宽度有动画，内容却没有淡入。
- 【疑似】约 369-387 每换一个工具，detail 文案都会改变胶囊宽度，经约 145 的 `animateContentSize` 每次缩放约 240ms，胶囊像在"呼吸"；约 149 的 `AnimatedContent` 默认带 SizeTransform，又和约 145 嵌套。
- 统一曲线：胶囊横移（约 65，240ms easeOutCubic）和列表让位 capsuleInset（`ChatScreen.kt` 约 315-318，240ms FastOutSlowIn）都改成 `motion.spatial()`；胶囊淡入用 `enter()`。
- 修法：胶囊和各分段都套 `AnimatedVisibility(enter = fadeIn(motion.enter()) + expandHorizontally(motion.spatial()), exit = …)`；detail 设固定最大宽度（例如 180dp）并用 `swap()`；删掉嵌套的 `animateContentSize`。

**M11　页面导航**【确认】
- 位置：`AppShell.kt` 约 102-107、`ChatScreen.kt` 约 172、`HomeScreen.kt` 约 698-701。
- 现象：Home↔Chat 进出都是对称的淡入加缩放 0.98，看不出"推入/返回"的方向；用的是 `BackHandler`，不是 `PredictiveBackHandler`，返回手势不跟手；设置页从底部滑入，用默认 spring，和 Chat 转场不是一种语言。
- 修法：按方向区分。push：新页 `slideInHorizontally(motion.slow()) { it / 4 } + fadeIn(enter())`，旧页 `slideOutHorizontally { -it / 10 } + fadeOut(exit())`（视差）；pop 方向相反。接入 `PredictiveBackHandler`，用 `SeekableTransitionState` 让返回手势直接跟手、松手后用 spring 完成或回弹。设置页也用同一套 push/pop。

#### B. 中优先级

**M12　退出时内容先变空，空容器再收起**【确认】
- 位置：`RevertSheet.kt` 约 136（`selected?.let`）、`Composer.kt` 约 425（`citation?.let`）、`Composer.kt` 约 413-418（attachments 已清空）。
- 修法：退出期间保留最后一个非空值：`val last = remember { mutableStateOf(x) }; if (x != null) last.value = x`，渲染 `last.value`。

**M13　转录列表的插入和删除**【疑似】
- 位置：`ui/Transcript.kt` 约 262-269、340-346。
- 现象：placementSpec 为 null，同时 fadeOut 120。删一行时它原地淡出、其他行瞬间补位，两者重叠出"鬼影"；排队气泡出现是瞬切（不在 FreshEntry 内）；排队消息变成用户气泡时两者之间没有视觉连续。
- 修法：删除时 `fadeOutSpec = null`（直接移除），`placementSpec = motion.spatial()`；排队行也套 FreshEntry；排队消息发出时，排队行和新用户气泡用相同 key 前缀做共享元素（可选）。

**M14　reverseLayout 下展开 WorkRow**【疑似】
- 位置：`ui/Transcript.kt` 约 701。
- 现象：底部条目变高时锚点在底部，标题被往上推，看起来不像"向下展开"。
- 修法：展开时按高度增量 `listState.scrollBy(delta)` 补偿（只在该行完全可见时做）；做不好就保持现状，但时长用 `fast()`。

**M15　滚到底按钮**【疑似】
- 位置：`ui/ChatScreen.kt` 约 409、213。
- 现象：离底部很远时 `animateScrollToItem(0)` 会组合中间所有条目，可能掉帧。
- 修法：距离超过约 10 个条目时先 `scrollToItem(3)`，再 `animateScrollToItem(0)`。

**M16　数字跳变**【确认】
- 位置：排队数、子代理数（`FWC.kt` 约 187、200）、计划 done/total（`Transcript.kt` 约 1388，没有 tnum）、上下文百分比（`ChatScreen.kt` 约 1041）、diff 的 +/−。
- 修法：计数类统一用 `RollingNumber`；计时器和倒计时只加 tnum、不做滚动（否则每秒都在动，太吵）。

**M17　骨架屏 shimmer**【确认】
- 位置：`HomeScreen.kt` 约 887、896；`Workbench.kt` 约 114-142（`Workbench.shimmer`，1400ms 默认 FastOutSlowIn，60fps 常驻）；rerere `Shimmer.kt` 约 53-58（1200 Linear）。
- 现象：每个色块各自一个 InfiniteTransition，扫光速度随块宽变化；曲线非线性；60fps 常驻。
- 修法：骨架统一改用 `steppedShimmer()`（或者所有骨架共用一个 progress，按屏幕坐标画渐变）；删掉 `Workbench.shimmer`。

**M18　状态六边形停止脉冲时跳到不透明**：即 T3.6。

**M19　复制图标在 Copy 和 ✓ 之间瞬切**【确认】
- 位置：`ui/Transcript.kt` 约 978、1406。
- 修法：用 `IconSwap`。

**M20　按压反馈**【疑似】
- 位置：`PermissionCard.kt` 约 283、`PendingUserInputCard.kt` 约 406。
- 现象：ripple 颜色用的是 surfaceContainer，几乎看不见；发送钮、胶囊分段、MetaAction、各列表行只有 ripple，没有缩放。
- 修法：主要可点元素统一 `pressScale(interactionSource)`（0.96，`fast()`）；ripple 改用默认 `LocalIndication`。

#### C. 系统层面与次要问题

**M21　"减少动态效果"**：即 T7.0。

**M22　键盘（IME）**【疑似】
- Composer 用 adjustResize、edge-to-edge、`navigationBarsPadding().imePadding()`，做法正确。
- 键盘动画期间 LazyColumn 每帧都要重新布局，需要实测帧耗时（附录 A 的 IME 场景）。
- `TerminalSheet.kt` 约 153 在 ModalBottomSheet 内又加了 `imePadding`，可能重复叠加 inset；在终端 sheet 里弹出键盘，看输入框上方有没有多出一段空白，有就去掉。

**M23　小项**
- `ChatSheets.kt` 约 253 的勾选用默认 `scaleIn` → `popIn()`。
- MaterialMarkdown 的 chevron 用默认 spring → `fast()`；`MaterialMarkdown.kt` 约 169 的 details 用 `expandIn()/collapseOut()`。
- WorkLog 里每步 `entries.forEach` 没有 `key(id)`，新步骤出现是瞬切 → 加 `key(entryKey)`，新步骤用 FreshEntry。
- 【疑似】同类工具达到 2 个时，Step 行会瞬间换成 Group 行 → 外层用 `AnimatedContent(targetState = entry 类型)` 加 `swap()`。
- **chevron 统一**：全部改成 0→90°，`fast()`（现在有 0→90、0→180、-90→0 三种：`Transcript.kt` 约 547/1240/1412、子代理 96、`WorkLog.kt` 约 538/752、`PermissionCard.kt` 约 116、`SessionList.kt` 约 95）。
- **Home 列表的 animateItem**：组头和"更多"行（`HomeScreen.kt` 约 495、569）与会话行（约 544-554）统一为同一套 spec。
- **FreshEntry 的三个漏洞**（`Transcript.kt` 约 803-813）：
  - 用墙钟 `createdAtMs` 判断 3 秒窗口，改成 `SystemClock.elapsedRealtime()`；
  - Animatable 没有跨离屏保存，3 秒内滑出再滑回会重放动画，改成按 item.id 记录"已播放"集合（放在 ChatScreen 层，键为 sessionId）；
  - 排队消息转成气泡时，旧行淡出和新气泡上升两段动画叠加，排队转发送这一路径跳过 FreshEntry。

### T7.3　保留的做法（不要改坏）
- FreshEntry：3 秒新鲜度门控、回放不播动画、用 graphicsLayer。
- steppedShimmer：只在绘制阶段失效、暂停期间零帧、按前台门控。
- 卡片和 Composer popup 保留 last 值，退出时还有内容可播。
- 胶囊 separation 用 `graphicsLayer.translationX`。
- 流式增长和 placement 都不做动画。

### 7.3 验收
- T7.1 的 rg 检查通过。
- 动画缩放调到 5×，对 M2–M20 逐条录屏，改前改后对比存到 `docs/v0.2.4/motion/`（文件名用条目编号，例如 `M5-before.mp4`、`M5-after.mp4`）。
- 动画缩放设为 0：所有状态直接到达终态，没有残留的半透明或空白容器。
- 附录 A 的帧耗时指标不劣于批 3 之后的基线。

---

## 批 8　收尾：小问题、注释、文档、版本

### T8.1　App 小问题【确认 · P3】
1. `SessionStore.kt` 约 2665、2823、2866：`withContext(scope.coroutineContext)` 把 store 的 Job 带了进来；store 被 drop 时，用户已经回答的 elicitation 不会 respond。改成 `withContext(scope.coroutineContext.minusKey(Job))`，或者用 ConnectionManager 的 scope 发送回答。
2. `SessionService.kt` 约 103-109：PARTIAL 唤醒锁在连接期间一直持有（有意设计）。在设置页"保持连接"开关下方加一行说明"会增加耗电"，不改行为。
3. `TailnetManager.kt` 约 92-101：stop 和正在进行的 start 有竞态，poll 会被重新拉起，最后报"启动超时"。加一个 generation 计数，stop 时 +1，start 的回调检查 generation 不一致就直接退出。
4. 转向之后，前一段没有结束时间【确认 · P2】：`SessionStore.kt` 约 3364-3373 下降沿只给最后一个 User 打 end。转向（steer）时给前一段补上 end，悬浮胶囊的计时改为本轮总时长；前一段的标题参考 t3code 显示 "Continued for …"。

### T8.2　注释与实现对齐
- `Transcript.kt` 约 501-516 "叶子组件"（T3.5 已改）。
- `WorkLog.kt` 约 163-165 "t3code 打开时停在顶部"（T4.3 已改）。
- `hub.go` 约 1848 idle TTL 日志（T2.8 已改）。
- `SessionStore.kt` `finishLoad` 约 798-801 的注释说"load 期间到达的信号"，确认现在与 `turnSignalSinceAttach` 一致。
- `Motion.kt` 顶部关于 reduced 的注释（T7.0 已改）。

### T8.3　文档
- README：更新活动行、计划 dock、实时活动（停止、查看改动）、减少动态效果开关、`-prompt-stall` 参数、`turn_running.startedAt` 协议字段。
- `docs/v0.2.4/CHANGELOG.md`：按批列出改动，每条附任务编号。

### T8.4　版本号
- `app/app/build.gradle(.kts)` 的 `versionCode` +1，`versionName = "0.2.4"`。
- **不要**打 tag、发 Release 或推送，等用户确认。

---

## 批 9　（可选，不进 v0.2.4）大文件拆分

只写方案，或者在 v0.2.4 发版后单独开 PR。要求：**零行为变化**；每次只移动一个模块；移动后全部测试照样通过。

**`bridge/hub.go`（约 3661 行）**，按现有的分节注释切：

| 新文件 | 内容 | 现位置（约） |
|---|---|---|
| `proc.go` | spawn profile、devinProc、run/readLoop/watch/procDied、callDevin | 196-597、1982-2078 |
| `dispatch.go` | handleFrame、forwardToDevin、clientResponse、fanAuthenticate | 598-904 |
| `devin_in.go` | devinResponse、devinRequest、devinNotification、agentReqTargets | 905-1270 |
| `sessconfig.go` | sessionConfigPatch、syncConfigLocked 及辅助函数 | 1271-1420 |
| `gateway.go` | `_devingo/*`：hello、sessions、attach、detach | 1421-1664 |
| `session.go`、`journal.go` | getSession、appendLocked、空闲清理、踢出 | 1665-1910 |
| `delivery.go` | deliver、removeClient、addClient | 1911-1981 |
| `frames.go` | withSeq、wrapEventFrame、markerFrame、rewriteID、rpcHead/rpcParse | 2079-2248、3627-3661 |
| `fs.go` | fs/write、list、search、tree、read | 2249-2841 |
| `git.go` | git diff 和 git 操作 | 2842-3626 |

另外，`main.go` 里每个 handler 都重复写 method、auth、origin 三道检查，可以抽成 `withGuards(method, h)` 中间件。

**`app/.../SessionStore.kt`（约 3770 行）**：
1. `TurnState`（纯状态机，可单测）：remoteTurn/turnEnded/turnEpoch/turnSignalSeen/turnSignalSinceAttach/hubTurnRunning/promptAcked、`refreshRunning` 和信号处理。
2. `JournalCursor` + `ReplayCoordinator`：seqCursor/consumedSeqs/liveSeqFloor/staged/attachDefer/deferredLive、begin/end Replay/Load、isLive/liveGap。
3. `TranscriptBuffer`：mutateMessages、流式 flush、append、capMessages、tool/plan/compaction/turnTimes。
4. `PromptRunner`：send、launchPrompt、steer、队列编辑、drainQueue、取消看门狗、额度重试；`PromptEncoder`：buildBlocks 和 mention 解析。
5. `AgentRequestBroker`：权限、elicitation、secret 队列和 requestLock。
6. `SessionConfig`：mode/model/extra 的读写和响应回写。
7. `SubagentTracker`、`ShellTracker`。
8. `WorkspaceOps` 接口：替代构造函数里那十几个 git/fs lambda。
9. `TranscriptCodec`：exportMarkdown、cacheSnapshot/restoreFromCache。

---

## 附录 A　性能测量方案

- **Macrobenchmark**：在现有 baseline profile 模块里新增 `TranscriptScrollBenchmark`。现在只有 `StartupTimingMetric`，需要补 `FrameTimingMetric`，并在 `CompilationMode.Partial()` 和 `None` 两种模式下各跑一遍。场景：
  1. 打开内置的长会话样例（没有就加一个 2000 条消息、含 200 个 diff 的 fixture），fling 转录 3 次；
  2. 展开和折叠 WorkRow 以及 WorkLog 工具行；
  3. 点输入框让键盘弹起，再收起；
  4. 打开和关闭 Sheet；
  5. 用 mock 数据模拟 10 秒流式输出加 200 个步骤的运行中回合（批 4 之后）。
  - 指标：`frameDurationCpuMs` 的 P50/P90/P99 和 `frameOverrunMs`。目标：P90 ≤ 8ms（120Hz 设备），P99 ≤ 16ms。
- **自定义 trace**：关键路径加 `trace("WorkRow")`、`trace("WorkStepRow")`、`trace("CodeBlock")`、`trace("buildTranscriptModel")`，用 `TraceSectionMetric` 量化。
- **重组计数**（Layout Inspector）：steppedShimmer 和胶囊 separation 为 0 次重组；计时器只重组叶子节点；流式输出时只有正在流式的那一行重组。
- **JankStats**：在 profile 构建里接入，用 `PerformanceMetricsState` 标注 `streaming`、`ime`、`expand`、`replay`，按状态统计卡顿占比，日志输出到 logcat 的 `DevinGoJank` tag。
- **辅助手段**：
  - `adb shell dumpsys gfxinfo com.devingo.app framestats`；
  - Perfetto 加 Compose runtime-tracing，定位 measure 尖峰；
  - 开发者选项把动画缩放调到 5× 或 10× 录屏复核；设为 0 验证终态。
- **记录**：每批（至少批 3、4、7 之后）把 P50/P90/P99 追加到 progress.txt，和批 0 的基线对比。

## 附录 B　t3code 参考位置

路径相对 `.research/t3code-20261123/`。

| 主题 | 位置 |
|---|---|
| 运行中的轮次不折叠 | mobile `apps/mobile/src/lib/threadActivity.ts` 约 1309-1320；web `apps/web/src/components/chat/MessagesTimeline.logic.ts` 约 1183、1603 |
| "Working for {timer}" 头部 | mobile `threadActivity.ts` 约 1852-1859、2119-2137；web `TimelineWorkGroupRows.tsx` 约 352-367 |
| 每个步骤是虚拟列表的独立一行 | `ThreadFeed.tsx` 约 4391-4416（keyExtractor、getItemType、drawDistance=500、maintainScrollAtEnd） |
| 连续工具合并、活跃尾部扫光 | `threadActivity.ts` 约 2310-2346（`liveToolActivitySummary`） |
| 展开后高度上限 256，跟随到底 | `thread-work-log.tsx` 约 442、725 |
| 末尾 Thinking 行 | `threadActivity.ts` 约 1969-1990 |
| 结束后折叠成 "Worked for {duration}"，+/− 在折叠行上 | `threadActivity.ts` 约 1366-1372；`ThreadFeed.tsx` 约 2082-2087 |
| 文件修改的摘要与 Open diff | `threadActivity.ts` 约 676-680；web `V2ItemInspector.tsx` 约 298-322 |
| 计划：安静日志行 "Tasks {done}/{total} · {current}" | `apps/web/src/session-logic.ts` 约 498-513；mobile `threadActivity.ts` 约 736-797、2652 |
| 输入框上方可折叠的范式 | `QueuedRunsControl.tsx` 约 62-63、253-254 |
| 步进扫光 | `apps/mobile/src/features/threads/work-shimmer-steps.ts`（已移植到 `ui/WorkShimmer.kt`） |

注意：内联 diff 卡片是 DevinGo 自己已有的（`WorkLog.kt` 约 846-935），t3code 并没有，不需要移植。

## 附录 C　总验收清单

- [ ] 批 0：四个基线测试通过，已提交；`v024/base` 和阶段 1 worktree 已建好。
- [ ] 阶段 1：A/B/C/D 交接文件齐全，已合并为 `v024/stage1`，全量验证与模拟器验收通过。
- [ ] 阶段 2：E/F 交接文件齐全，已合并为 `v024/stage2`，模拟器与真机验收通过。
- [ ] 阶段 3：完成后已合并回 `main`；所有 worktree 已清理。
- [ ] 批 1：T1.1–T1.9 完成；T1.6、T1.7 的验证结论已记录。
- [ ] 批 2：T2.1–T2.8 完成；T2.4、T2.7 的验证结论已记录；`go test -race` 结果已记录。
- [ ] 批 3：T3.1–T3.10 完成；帧耗时基线已记录。
- [ ] 批 4：活动行符合 4.1 的示意；200 步回合 P90 ≤ 8ms；截图已存。
- [ ] 批 5：计划 dock 四张截图已存；键盘、审批卡片联动正确。
- [ ] 批 6：真机截图已存；"停止"、"查看改动"可用；重连后计时连续。
- [ ] 批 7：rg 检查通过；录屏对比已存；减少动态效果实时生效。
- [ ] 批 8：README、CHANGELOG、版本号已更新；没有打 tag，没有推送。
- [ ] 全程：新 App 连旧 bridge、旧 App 连新 bridge 都能正常使用。
- [ ] 全程：测试结束后没有残留进程；`DevinGo-wt\_locks` 下没有残留槽位。

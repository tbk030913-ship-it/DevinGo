# DevinGo 优化任务清单（合并版）

> 来源：Claude 体验审查（11-23 13:27）+ AWS Quick 补充审查（UI 渲染、架构修正、功能对标 t3code）。
> 用途：交给编码代理按批执行。每批单独提交，验收通过再进下一批。

---

## 0. 执行约定（每批都适用）

- **编译**：`go build ./... && go vet ./...`（bridge/）；`./gradlew :app:assembleDebug :app:assembleProfile`（app/）。两边都绿才算完成。
- **验证**：在 MuMu x86_64 模拟器上装 profile 包实测；涉及网络切换的项再用真机走一遍 Tailscale。
- **度量**：每批前后都按第 6 节的基线指标测一次，结果追加到 `progress.txt`。
- **进程**：测试结束后不能留下网关、devin、模拟器之外的常驻进程。动手前和收尾时都检查一遍。
- **不要碰**：`~/.claude.json`、devin 的 `credentials.toml`、签名文件。需要改配置时只给建议，等用户确认。
- **删除文件**：先移到 `bridge/_old/`，验证通过后再删。
- **文档**：每批结束时更新 README 里受影响的小节。

---

## 第 1 批：小改动先做（预计 1–2 天）

成本低、收益直接，不依赖架构改造。

### B1. 网关整理与安全（原第 7 条 + 补充）　S

- 从 HEAD 重新编译出唯一的 `devingo-bridge.exe`。`devingo-bridge-new.exe`、`devingo-bridge-v3.exe`、两个 `.exe~`、旧版 `devingo-bridge.exe`、`acptest.exe` 先移到 `bridge/_old/`，`acptest` 只保留源码。
- `.gitignore` 加上 `*.exe`、`*.exe~`、`*.log`、`hs_err_pid*.log`、`replay_pid*.log`、根目录截图。
- 首次启动自动生成随机 token（32 字节，base64url），存到 `%APPDATA%\DevinGo\bridge.json`，之后复用。二维码 `pairJSON` 里带上 token。
- 不再支持免 token 监听非 loopback 地址。`-insecure` 保留，但启动日志里打一条显眼的警告。
- 用 `schtasks /create /sc onlogon /rl limited` 注册当前用户登录时启动的计划任务。不做成系统服务，因为网关要读用户目录下的 devin 凭据。提供 `-install` / `-uninstall` 两个参数。
- **WS 压缩**：`websocket.AcceptOptions` 加 `CompressionMode: websocket.CompressionNoContextTakeover`（先确认 coder/websocket v1.8.14 的默认值）。抓握手头，确认 OkHttp 协商出了 `permessage-deflate`。
- **查 JVM 崩溃**：根目录有 9 个 `hs_err_pid*.log`，看是不是 Gradle daemon 内存不够，必要时调整 `gradle.properties` 里的 `org.gradle.jvmargs`。

**验收**：电脑重启后不用手动操作，手机就能连上。旧版扫码配对会失败，新版扫码一次即可。同一 Wi-Fi 下不带 token 访问 `/acp` 返回 401。

### B2. 图片压缩（原第 3 条）　S

- 位置：`Composer.kt:127`。
- 改成在 `Dispatchers.IO` 上用 `ImageDecoder` 或 `BitmapFactory`（`inSampleSize`）解码，长边限制在 2048px，转成质量 85 的 JPEG（有透明通道时用 WebP）。处理 EXIF 方向。
- 单次发送的附件合计超过 3MB（Base64 之前）时，在界面上拦下并提示，不再发出去。
- 网关侧：超过帧上限时，用 1009 关闭码加可读原因关闭，并且**不杀 devin**（第 3 批之前先做到能说清原因）。

**验收**：一张 6MB 的手机原图能正常发送，会话不断开。主线程上没有超过 16ms 的解码操作。

### B3. 及时发现网关断开（原第 4 条）　S

- 位置：`AcpClient.kt:161` 附近。
- 实现 `onClosing`：立刻调用 `webSocket.close(code, reason)`，并 `failAll(AcpException(code, reason))`。
- 1011 关闭码的原因要显示在界面上，例如「devin 进程已退出：…」，`running` 立刻置为 false。
- 所有 socket 回调开头都判断一下 `if (webSocket !== ws) return`，修掉新旧连接之间的竞态。

**验收**：在网关侧杀掉 devin，App 1 秒内显示原因，不会一直卡在「运行中」。

### B4. 几个小 bug（原第 10 条）　各 S

1. 回合进行中排队的消息要保存图片本身（`QueuedPrompt` 存 `List<ImageAttachment>`，不只存数量）。位置：`ChatViewModel.kt:593`。
2. 错误提示上的「重试」要带上原来的 `resumeId` / `cwd`。位置：`HomeScreen.kt:317`。
3. 工具调用返回 `status == "failed"` 时，要显示失败图标，也要计入 `failedCount`。位置：`WorkLog.kt:204`、`Transcript.kt`。
4. 发送失败的用户消息加「重发」入口，可以在长按菜单或「未发送」旁边加个按钮。

### B5. 流式输出时的卡顿，先改几处（补充 U1 / U4 / U5 / U8）　S

- **U1 不要弹簧重新定位**：`Transcript.kt` 里的 `animateItem` 把 `placementSpec` 改成 `null`，只保留 `fadeInSpec`。在 profile 包里对比一下改前改后流式输出时的手感，并记录 janky frames。
- **U4 减少不必要的重组**：
  - `BodyItem` / `AgentText` 不再接收整个 `ui: UiState`，只传需要的字段。
  - `ChatItem`、`Turn`、`TurnTiming`、`PendingPermission` 标 `@Immutable`。列表改用 `kotlinx.collections.immutable`，或者在 compose 编译器配置里加上 stability 配置文件。
  - 工作步骤列表、diff 统计、`failedCount` 在 `buildTurns` 阶段就算好，存进 `Turn`，不要在每次重组里新建列表。
- **U5 侧栏关着时不组合**：`AppShell.kt:109` 改成只在 `drawerState.targetValue == Open` 或正在拖动时才组合 `HomeScreen`，关闭时放一个空占位。
- **U8 diff 计算移出主线程**：`WorkLog.kt` 里的 `computeDiffRows` / `lcsOps` 改用 `produceState` 放到 `Dispatchers.Default` 上算，计算期间先显示行数统计的占位。

**验收**：在 profile 包里让 Devin 持续输出一段 3 分钟左右、带代码块的长回复，用 `adb shell dumpsys gfxinfo com.devingo.app` 看 janky frames，比例要比改前下降，目标低于 5%。

### B6. Baseline Profile（补充 U10）　S

- 加 `androidx.profileinstaller` 和一个 `:baselineprofile` 模块（Macrobenchmark）。
- 覆盖的路径：冷启动 → 首页列表 → 打开会话 → 在会话里滚动 → 展开工作过程。
- **验收**：用 Macrobenchmark 测冷启动时间，并和改前对比。

---

## 第 2 批：先验证，再定第 3 批的方案（预计半天）

### G1. 一个 devin acp 进程能否同时跑多个会话　S

在 `bridge/acptest` 里加一个场景，结果写进 `bridge/acptest/probe-logs/11-multi-session.log`：

1. 同一个进程里先 `initialize`，再 `session/new` 建出 A、B 两个会话。
2. 两个会话**同时** `session/prompt`，都给能跑 30 秒以上、会触发工具调用和审批的任务。
3. 核对：
   - 每条 `session/update` 是不是都带了正确的 `sessionId`。
   - `session/request_permission` 带不带 `sessionId`，两个会话的审批会不会互相阻塞。
   - `session/cancel` A 时，B 是否不受影响。
   - 一个会话还在跑的时候，对另一个已有会话做 `session/load` 是否正常。
   - 一个会话在进程 X 里跑着，另一个进程能不能 `session/load` 同一个会话（预期不行，确认一下后果）。

**决策**：
- 全部通过：第 3 批用 **方案 A**，一个常驻 devin 进程承载所有会话。
- 并发有问题：用 **方案 B**，网关为每个会话保留一个进程，App 仍然只用一条 WS，由网关按 `sessionId` 分发。
- 不管哪种方案，App 侧的改法都一样，差别只在网关内部。

---

## 第 3 批：主体改造（体验差的主要原因）

### C1. 网关按会话托管进程，带事件日志（原第 1 条，已修正）　M–L

**和原方案的区别**：进程和缓冲按**会话**保存，不按客户端。每个会话一份带序号的事件日志，这样以后多台设备同时看同一个会话、桌面开始手机接着用，都能直接支持（t3code 就是这种模式）。

**网关内部结构**

- `Hub`：管理 devin 进程（方案 A 只有一个，方案 B 每会话一个）。
- `Session`：`sessionId`、所属进程、`running`、事件日志（环形缓冲，上限比如 5000 条或 8MB）、还没回复的 agent→client 请求（审批）、最后活跃时间。
- `Client`：一条 WS 连接，带 `clientId` 和已订阅的会话集合。

**网关自己代理 initialize**

- 每个进程启动时，由网关自己做一次 `initialize` + `authenticate`，把 initialize 的结果缓存下来。
- 客户端发来的 `initialize` 直接返回缓存结果，不再转给 devin。这样打开会话时少一次握手。

**请求 ID 重写**

- 客户端发来的请求 ID 由网关映射成内部 ID（单调递增），响应回来时再映射回去。这样多个客户端、冷启动前后的请求都不会撞号，不用靠客户端随机起点。

**事件序号**

- devin 发出的、属于某个会话的消息（`session/update`、`session/request_permission` 等），由网关分配递增的 `seq` 后写入日志，并在发给客户端的帧里加上顶层字段 `"_seq": N`。普通 ACP 客户端会忽略这个字段。

**网关私有方法**（`_devingo/` 前缀，由网关处理，不转给 devin）

| 方法 | 参数 | 作用 |
|---|---|---|
| `_devingo/hello` | `clientId` | 声明客户端身份，返回网关版本和能力 |
| `_devingo/sessions` | `cwd?` | 返回会话列表，合并 devin 的 `session/list` 和网关里正在跑的会话（带 `running`、`pendingPermission`），**不再为拉列表单独起进程** |
| `_devingo/attach` | `sessionId`, `afterSeq?` | 订阅会话。会话还在网关里时，补发 `seq > afterSeq` 的事件和还没处理的审批；日志已经被截掉，或者会话不在网关里时，返回 `needLoad: true`，由客户端再走 `session/load` |
| `_devingo/detach` | `sessionId` | 取消订阅 |

**进程生命周期**

- WS 断开**不再**调用 `killProcessTree`。
- 会话在这几种情况下保留：有客户端订阅着、有回合在跑、有审批没处理、最后一个客户端离开后的宽限期内（默认 10 分钟，`-idle-ttl` 可配）。
- 进程上没有需要保留的会话时，再关掉进程（方案 A 的常驻进程可以一直留着）。
- 进程总数有上限，超出时先回收最久没用的空闲会话。

**审批**

- 审批请求记在会话上，所有订阅的客户端都会收到。第一个回复生效，网关再给其他客户端发 `_devingo/permission_resolved`。
- 审批没人处理时保持挂起，不再因为客户端断开就自动取消（App 端 5 分钟超时也去掉，改成由网关统一设超时，默认 30 分钟）。

**参考**：VS Code `src/vs/base/parts/ipc/common/ipc.net.ts` 里的 `PersistentProtocol`（断线后保留一段时间、消息排队、重连补发）。

**验收**
- 手机开启飞行模式 5 分钟再恢复：任务没中断，期间的输出全部补发，界面不清空。
- 锁屏 10 分钟后点开：期间的审批请求还在，能正常批准。
- 网关日志里，拉会话列表不再起新的 devin 进程。

### C2. App 全程只用一条连接，连接放到应用级（原第 2 条 + 第 9 条的前提）　M

- 新建 `ConnectionManager`（应用级单例，由 `SessionService` 前台服务持有），负责：建连、`_devingo/hello`、重连、按 `sessionId` 分发消息。App 启动就建好连接。
- 新建 `SessionStore`：每个会话一份状态（消息、`UiState`、审批队列、草稿、回合计时、`lastSeq`）。`ChatViewModel` 只是当前会话的视图，不再自己持有连接。
- 首页列表、打开、新建、切换、删除会话都走这一条连接。删掉 `AppShell.kt` 里的 `delay(2300)` 和先断开再连接的逻辑，删掉 `ChatViewModel.kt:521` 单独起 WS 拉列表的做法。
- 收到 `session/update` 时按 `sessionId` 分发（`AcpClient.kt:533`），非当前会话的输出写进对应的 `SessionStore`，不再串进当前会话。
- 非当前会话发来的审批：在侧栏对应会话上标角标，弹出 Snackbar 或通知，点了跳过去处理。
- 拉列表的协程挂到 ViewModel 上，用 `collectLatest` 或 `flatMapLatest`，参数一变就取消旧请求（`HomeScreen.kt:194`）。抽屉里的列表直接读缓存，打开抽屉时只在后台刷新一次。

**验收**：切换会话不超过 1.5 秒，不闪回首页；切走后旧会话里的任务继续跑，切回来能看到这段时间的输出。

### C3. 界面结构和渲染（补充 U2 / U3 / U6 / U7 / U9）　M

- **U6 页面切换和连接状态分开**：页面状态改成 `Home | Chat(sessionId)`，单独管理，不再用 `phase == Ready` 决定显示哪个页面。连接状态（连接中、重连中、已断开）改成聊天页顶部的横幅。加上 `BackHandler`：在聊天页按返回回到会话列表；支持预测式返回。
- **U2 行模型移出主线程**：`buildTurns`、`rows`、`itemById`、`turnByKey` 挪到 `SessionStore`，在 `Dispatchers.Default` 上增量维护。界面上分成两个 Flow：
  - `historyRows`：已完成的部分，只在新增条目时变化。
  - `streamingTail`：正在输出的那段文字，单独更新。
  
  MainActivity 里那个 `combine` 加上 `.flowOn(Dispatchers.Default)`，`deriveLiveStatus` 不再每次扫描整个消息列表。
- **U3 Markdown 增量解析**：已经写完的块缓存解析结果，只重新解析末尾还在增长的那块。也可以在文字超过约 4KB 后，把刷新间隔从 60ms 放宽到 120ms。
- **U7 打开会话不再逐条刷屏**：`session/load` 回放期间先攒在 `SessionStore` 里，结束后一次性提交给界面。最近 20 个会话的记录缓存到本地（文件或 Room），打开时先显示缓存，再用 `attach` 或 `load` 和服务端对齐。
- **U9 回合计时放进 SessionStore**：按会话保存，重进会话后历史回合也能显示「工作了 N 秒」。

### C4. 断线恢复（原第 5 条）　S

- 注册 `ConnectivityManager.registerDefaultNetworkCallback`。网络恢复或 App 回到前台时立刻重连。
- App 在前台时不限重连次数，退避从 2s 开始、30s 封顶，加随机抖动。在后台时由前台服务维持连接。
- 重连后对每个已订阅的会话调用 `_devingo/attach(afterSeq = lastSeq)`，**不清空消息**。只有收到 `needLoad: true` 才 `session/load`，并且等加载完再一次性替换。

### C5. 多地址配对（原第 6 条）　S–M

- 配对时把二维码里的所有候选地址都存下来（局域网、Tailscale、手动填写的）。
- 每次连接和重连都并行探测 `/healthz`，局域网优先，不通再走 Tailscale。探测超时 1.5s。
- Tailscale 改成 App 启动时后台预热，不阻塞局域网连接。
- `prefs.host` 改成 `StateFlow`，地址变化时首页自动刷新。

### C6. 草稿和附件不丢（原第 8 条）　S

- 草稿按会话 ID 存进 `SessionStore`。文字部分另外存一份到 `SavedStateHandle`，并持久化到 DataStore，进程被回收后也能恢复。
- 图片只留在内存里（压缩后的字节），不放进 Bundle。

### C7. 锁屏直接审批（原第 9 条）　S（依赖 C2）

- 通知上的「允许 / 拒绝」改用 `PendingIntent.getBroadcast`，由 `BroadcastReceiver` 交给 `ConnectionManager` 在后台直接回复，Intent 里带上 `sessionId` 和 `toolCallId`。
- 回复前核对这个请求还在不在、是不是还没处理。对不上就只打开 App，不替用户做决定。
- 「允许」仍然只选 `allow_once`。
- 同一时间有多个审批时，通知里显示数量，点开进 App 处理。

### C8. 离线推送（可选）　M

- 手机进程被杀、前台服务也不在的时候，有新审批要能通知到用户。网关可以选配 ntfy 或 UnifiedPush：有审批或回合结束时推一条只写「有新审批」「任务完成」的消息，不带具体内容。
- 先做成可选配置，默认关闭。

---

## 第 4 批：P2，穿插着做

| ID | 项目 | 说明 |
|---|---|---|
| P1 | `/models` 缓存 | 网关启动时异步跑一次 `devin models list`，只缓存 id 和 name（约 3KB），每 6 小时刷新一次 |
| P2 | 删死代码 | 网关的 `/sessions`（背后跑 `devin list`，要 3.9–5s），App 里的 `fetchBridgeSessions` |
| P3 | MCP 配置 | 列出每个 `devin acp` 带起的 MCP 子进程，以及连不上的那 4 个（bigmodel.cn ×3、github），**写成建议交给用户决定，不要自己改配置** |
| P4 | 回退菜单 | 能力探测不支持 `revert` 时，隐藏「回退 / 分叉」菜单项 |
| P5 | README | 更新「首次登录」「已知限制」两节；补充新的会话托管机制、私有方法和计划任务说明 |

---

## 第 5 批：功能（对标 t3code 移动端）

按性价比排序。

| ID | 功能 | 实现要点 | 工作量 |
|---|---|---|---|
| F1 | 会话变更汇总 | 按文件汇总这个会话里所有工具调用的 diff，显示 +/− 统计，点进去看完整 diff。入口放在聊天页顶部菜单 | S–M |
| F2 | 语音输入 | 输入框加麦克风按钮，用系统 `SpeechRecognizer`（也可以走 `RecognizerIntent`），支持中文 | S |
| F3 | `@` 引用文件 | 网关加 `/fs/list?path=` 接口，只允许访问会话 cwd 及其子目录，需要 token。App 在输入框里输入 `@` 时弹出文件选择器，插入的引用用 ACP 的 resource link 或纯文本路径 | M |
| F4 | Git 快捷操作 | 网关提供 `git status / diff / add / commit / push` 接口，限定在会话 cwd。App 里看完变更汇总可以一键提交，push 前需要二次确认 | M |
| F5 | 多设备共用会话 | C1 做完后基本自带。补一个桌面浏览器端的只读页面作为验证 | S |
| F6 | 任务输出流或只读终端 | 放到最后，单独评估 | L |

---

## 6. 基线指标和目标

每批前后都测一次，记进 `progress.txt`。

| 指标 | 现状 | 目标 | 测量方法 |
|---|---|---|---|
| 打开已有会话（服务端） | 2.0–2.9s | 有缓存时立刻显示，对齐完成不超过 1.5s | devin 日志 + App 打点 |
| 切换会话 | 约 5s，会闪回首页 | 不超过 1.5s，不闪 | App 打点 |
| 拉会话列表 | 每次起一个新进程 | 不超过 150ms，不起进程 | 网关日志 |
| 网关断开后多久发现 | 15–30s | 不超过 1s | 杀 devin 测试 |
| 锁屏或断网 10 分钟 | 任务被杀 | 任务不中断，输出全部补发 | 飞行模式测试 |
| 6MB 照片 | 会话断开 | 正常发送 | 手动测试 |
| 流式输出 janky frames | 待测 | 低于 5% | `dumpsys gfxinfo` |
| 冷启动 | 待测 | 加 Baseline Profile 后下降 | Macrobenchmark |

---

## 7. 依赖关系

```
第 1 批（B1–B6）── 各项独立，可以并行
        │
第 2 批 G1 ──► 决定 C1 用方案 A 还是 B
        │
C1 网关会话托管 ──► C2 App 单连接 ──► C3 / C4 / C6 / C7
                                    └─► C5（可以提前做）
        │
C8（可选）、第 4 批（随时穿插）
        │
第 5 批 F1、F2 随时可以做；F3、F4 依赖 C2；F5 依赖 C1
```

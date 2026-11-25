# DevinGo 代码审查报告（只读，未改任何文件）

审查范围：`bridge/`（hub.go、main.go、client.go、models.go）、`app/`（SessionStore、AcpClient、ConnectionManager、Transcript、WorkLog、Composer、ChatScreen、SessionService、LiveStatus、MainActivity 等），参考实现 `.research/t3code-20261123/`。
按你的要求，模型切换（swe-2.1 max）相关的条目已全部去掉。
本版已合并动效审查的全部内容（第 5 节），不需要再单独看动效报告。

**标注说明**
- **确认**：顺着代码路径能推出问题。
- **疑似**：代码上有依据，但需要跑起来验证。
- 路径前缀：App 相对 `app/app/src/main/java/com/devingo/app/`，bridge 相对 `bridge/`。

> **注意：审查期间仓库有人在改代码。** `SessionStore.kt`（10:47）和 `acp/AcpClient.kt`（10:45）在审查进行中被修改过，不是我改的。下面 SessionStore 和 AcpClient 的行号已经按当前文件重新对过。第 0 节列出的几项在当前工作区里已经修好，其他条目都按当前代码核对过。

---

## 0. 工作区里已经修好的（请确认是否已提交）

| 项 | 现状 |
|---|---|
| 自己发起的回合结束后 running 卡在 true（wedge，排队消息发不出去） | `SessionStore.kt:2004` 在 finally 里加了 `if (promptJob === coroutineContext[Job]) promptJob = null`；steer 在 `:1759` 做了同样处理 |
| 启动 job 时 running 拉不起来（Main.immediate 抢先执行协程体） | `:1959`、`:1725` 改成了 `CoroutineStart.LAZY` 加 `job.start()` |
| `turnSignalSeen` 永不复位，导致 `finishLoad` 丢掉 hub 发来的 running | 新增了按 attach 窗口复位的 `turnSignalSinceAttach`（`:429`、`:795`、`:811`） |
| 切换配置后不读回 Devin 的响应 | 新增 `applyConfigChange`，用响应里的 `configOptions` 回写，失败时回滚（`:2247` 起） |

---

## 1. 缺陷清单（按严重度）

### P1：会丢数据、卡死，或让用户明显感觉坏了

**1.【确认】断线时，排队消息会被逐条变成"消息可能未送达"**
- 位置：`SessionStore.kt:1168-1198`（onDisconnected）→ `:3379`（refreshRunning 在下降沿调用 drainQueue）→ `:1935-1941` → `:1959`。
- 原因：`onDisconnected` 先清掉 `remoteTurn`/`hubTurnRunning` 再调用 `refreshRunning()`，出现下降沿就执行 `drainQueue()`，在已经断开的 socket 上 `launchPrompt`。`send` 抛错后标记失败，finally 里又出现一次下降沿，再取出下一条，直到队列清空。
- 触发：有排队消息时断网，或 bridge 重启。
- 修法：`drainQueue` 只在 `attached && socket 存活` 时执行，`markAttached`/`finishLoad` 之后补一次 drain。

**2.【确认】请求超时被当成"取消"吞掉，重连循环会悄无声息地退出**
- 位置：`acp/AcpClient.kt:1006-1014`（`withTimeout` 抛出的 `TimeoutCancellationException` 被 `catch (CancellationException) { throw }` 原样抛出）；调用方 `ConnectionManager.kt:1398-1401`、`499-502`、`1457` 也是同样的写法。
- 后果：重连协程静默结束，界面停在"重连中（第 N 次）"，要等切回前台或网络变化才恢复；`ensureSocket` 卡在"ACP 握手…"；配置切换超时没有任何提示。
- 修法：在 `request()` 里把超时转换成 `AcpException("请求超时")`。

**3.【确认】bridge 在 stdout 还没读完时就调用了 `cmd.Wait()`**
- 位置：`hub.go:518-519`（watch 调用 `cmd.Wait()`）与 `hub.go:504-515`（readLoop 读 StdoutPipe）并发执行。Go 文档写明"读完管道前不要调用 Wait"，因为 Wait 会关闭管道。
- 后果：devin 退出时还在缓冲区里的最后几帧（比如最后一个 prompt 的结果）会丢失，客户端收到的是"devin process died"，而不是真实结果。
- 修法：readLoop 读到 EOF 后再调用 Wait（例如用 channel 串起来），或者改用 `cmd.Process.Wait()`。

**4.【疑似，Windows】devin 崩溃后，残留的 MCP 孙进程可能让 bridge 一直以为它还活着**
- 位置：`hub.go:366` 的 `cmd.Stderr = &stderrLogger{}` 不是文件句柄，Go 会建一个管道并等所有持有写端的进程退出。`main.go:1178` 附近的注释承认 devin 会把句柄传给孙进程，`runDevinOutput` 也为此专门改用了临时文件。
- 后果：devin acp 退出后，npx、playwright 之类的进程还活着，`Wait` 永远不返回，`procDied` 不会被调用，`s.running` 卡在大于 0，只能重启 bridge。
- 修法：stderr 改成自己创建的 `os.Pipe` 并自己读；退出检测用 `cmd.Process.Wait()`；配合 Job Object 设置 `KILL_ON_JOB_CLOSE`。

**5.【确认】手机不在线时，elicitation（agent 向用户提问）会被立刻判失败**
- 位置：`hub.go:1143` 的 `noAnswer := len(targets)==0 && head.Method != "session/request_permission"` → `hub.go:1156` 回复 `no client connected`；离线推送只针对 permission（`:1147`）。
- 触发：手机锁屏或在后台时 agent 发出 `elicitation/create`（App 在 `Protocol.kt:446` 声明了这个能力），这一轮可能因此失败。
- 修法：elicitation 按 permission 的方式处理：保持挂起、发推送、广播给所有订阅者。

**6.【确认】实时活动（通知）的更新管线挂在 Activity 的 composition 里**
- 位置：`MainActivity.kt:101-136`，`LaunchedEffect(Unit) { combine(...).collect { SessionService.update(...) } }`。
- 后果：Activity 被系统回收或用户划掉后，前台服务还在、连接也还在，但通知不再更新，会一直停在"Devin 正在工作"。这会让"实时活动单调"的问题更严重。
- 修法：把这段收集逻辑移到 `SessionService.onCreate` 或 ConnectionManager 的 scope 里。

**7.【确认】活动行在运行中默认折叠，看起来像卡住了（对应你的参考图）**
- 位置：`ui/ChatScreen.kt:153`（`expandedWork` 初始为空）、`ui/Transcript.kt:355`（`== true` 才展开）、`ui/WorkLog.kt:165`（`stickToEnd=false`，展开后也不跟随到底）、`TranscriptModel.kt:234-242`（runningDetail 在整个会话范围里找）、`Transcript.kt:522` / `WorkLog.kt:468,751`（只把 `in_progress` 当作活动）。
- 现象：
  - 折叠态只有"工作中 · m:ss"、一行当前步骤和最多 4 行思考预览。
  - 工具从 `pending`（`SessionStore.kt:1013`）直接跳到 `completed` 时，整个过程都显示"思考中"。
  - 会话里早先被打断的轮次如果留下 in_progress 残留，会一直显示它。
- 修法：见第 2 节方案。

**8.【疑似】attach 回放帧可能被 `drainDeferred` 误丢，导致重连后缺行，并可能再次出现 wedge**
- 位置：`ConnectionManager.kt:692-718`、`SessionStore.kt:741-760`；bridge 先发 attach 响应再发 backlog（`hub.go:1625-1632`）。
- 原因：事件收集器连续消费 channel、不让出主线程时，backlog 帧会比 attach 的续体先被路由，于是被暂存。之后 `markAttached` 把 cursor 设成 `lastSeq`，`drainDeferred` 只保留 `seq>lastSeq` 的帧，这些 backlog 就被丢掉了。同样的顺序问题还会让 attach 快照里旧的 `running=true` 覆盖已经收到的 `turn_running(false)`。
- 修法：`drainDeferred` 改为保留 `seq>replayBaseSeq` 的帧，并按回放方式路由；running 按到达顺序取最新值。
- 验证：在 `drainDeferred` 里打日志，统计被丢弃的帧数。

**9.【确认是 bridge 行为，界面影响疑似】已托管的会话再次 `session/load` 时，devin 的整段历史回放会追加进 journal**
- 位置：`hub.go:1237`（load 窗口内也执行 `appendLocked`）、`hub.go:1053`（load 结束后广播 `session_resync`）。
- 后果：其他订阅者按 lastSeq 重新 attach 时，会把整段历史再收一遍，而且序号都是新的。App 没有按内容去重的话就会出现重复消息。长会话还会把真正的实时条目挤出 5000 条或 8MB 的上限。
- 修法：load 窗口内的回放只发给发起 load 的客户端，不写入 journal（或者 load 之前先清空 journal、换一个新纪元）。

**10.【确认】devin 卡住不回复时，回合计数永远不归零**
- 位置：客户端请求在 `pendingClient` 里没有超时，只有 `callDevin`（`hub.go:1987`）有；只有进程死掉才会清零（`hub.go:576-581`）。
- 后果：devin 不回 prompt 响应时，`s.running` 一直大于 0，手机一直显示"工作中"，排队消息也永远发不出去。
- 修法：给 prompt 加一个看门狗（比如 permTTL 的几倍），超时后补发 `turn_running=false`，并回复客户端一个错误。

**11.【确认】图片发送在主线程编码，内存峰值高，而且离 bridge 的帧大小上限只剩约 190KB**
- 位置：`SessionStore.kt:2035-2043`（Base64）、`acp/AcpClient.kt:489-493`、`:1024`（整帧 `toString`），都在 Main 上执行；bridge 侧 `main.go:60` `wsReadLimit = 4<<20`。
- 后果：3MB 原图会产生约 4M 字符的 Base64，再加上 JSON 帧，瞬时占用 30MB 以上，有卡顿和 ANR 风险。如果再带一段长中文草稿，帧可能超过 4MB，被 1009 断开，所有会话一起掉线（这一点疑似）。
- 修法：编码放到 `Dispatchers.Default`；发送前先压缩或缩放图片，并按 Base64 之后的字节数设上限。

### P2：性能问题、偶发错误

**12.【确认】单帧超过 8MB 会把整个 journal 清空**
- 位置：`hub.go:1716-1724`。循环条件 `len>0 && jBytes>max` 会连刚追加的这一条也删掉。
- 后果：之后所有客户端重连都会收到 needLoad。
- 修法：最后一条永远保留；超大的帧只存摘要，并标记 needLoad。

**13.【确认】attach 回放全程持有全局锁**
- 位置：`hub.go:1627-1632`，最多 5000 条；jResp 条目每条要做两次 `json.Marshal`（`hub.go:2097` wrapEventFrame）。
- 后果：回放期间 devin 的 stdout 处理全部被阻塞。
- 修法：wrapEventFrame 的结果在写入 journal 时预先算好；锁内只复制切片，锁外发送。

**14.【疑似】发送队列按条数限流，一次重连 attach 多个会话时可能被反复踢掉**
- 位置：`hub.go:60` `clientSendBuffer = journalMaxEntries + 512` 是每个客户端共用一个队列，满了就踢（`hub.go:1928-1934`）。
- 触发：网速慢时，同时以 `afterSeq=0` attach 两个 journal 接近满的会话，会形成"踢掉 → 重连 → 再溢出"的循环。
- 修法：按字节限流，对回放做背压或分批拉取。

**15.【确认】journal 里有些帧不产生事件，cursor 出现空洞，引发不必要的重新 attach**
- 位置：`acp/AcpClient.kt:1443`（未知 kind 只打日志）、`:1193-1197`（info 级 output）、`:1363`（解码失败直接 return）、`:1422`。
- 原因：这些帧的 seq 没有被记录，下一条 live 帧就会触发 `liveGap`（`ConnectionManager.kt:1623-1626`），导致重新 attach。`SecretRequested` 只处理 live 帧（`SessionStore.kt:1136`），所以密钥卡片可能出不来（这一点疑似）。
- 修法：`dispatch` 里只要 `seq>0` 就统一记录。

**16.【确认】服务器主动关闭连接时会发两次 Disconnected**
- 位置：`acp/AcpClient.kt:344-353`（onClosing 调 `failAll`）和 `:366-369`（onClosed 再调一次），`failAll` 每次都 emit（`:1505`）。
- 后果：每个会话都会追加两行"连接已断开…重连后自动补齐"。
- 修法：每个 socket 加一个一次性标志。

**17.【确认】取消看门狗的两个漏洞**
- 位置：`SessionStore.kt:2235` 是 `promptJob ?: return`，steer 卡住时没有看门狗。
- 另外：强制 cancel 之后，finally 里又把 `remoteTurn` 设成 `hubTurnRunning`（`:1998`）。agent 没有响应时 hub 仍然是 true，结果显示了"本轮已强制结束"，running 却还是 true。
- 修法：看门狗同时覆盖 steerJob；强制结束时清掉本地的 latch，并提示"等待 agent 确认"。

**18.【疑似，概率高】有排队消息时点 Stop，新一轮的 Stop 按钮会灰掉最长 10 秒**
- 位置：`ui/Composer.kt:269-278`，`stopping` 只靠 `LaunchedEffect(ui.running)` 复位。
- 原因：结束时 `refreshRunning` 立刻执行 drain 并 launchPrompt，running 在同一帧内 false→true→true，Compose 看不到中间的 false。
- 修法：按轮次标识复位（例如 `LaunchedEffect(lastUserId)`），或者由 store 暴露 `cancelling` 状态。

**19.【确认】流式 tail 在页面根部收集，每次刷新整页重组**
- 位置：`ui/ChatScreen.kt:99`（另见 264、325）→ `Transcript.kt:280,292,352` 把 tail 传给每一行 → `Transcript.kt:471-495` 的 `remember(turn.work, tail)`。
- 后果：每 60–120ms 整页重组一次，可见的每个 WorkRow 都重新做映射、新建列表。
- 修法：把 State 或 lambda 传进 Transcript 内部再读；只有 id 命中的那一行才拿到 tail。

**20.【确认】diff 统计在主线程组合期间计算**
- 位置：`TranscriptModel.kt:27`（`Turn.diffStats by lazy`，首次读在 `Transcript.kt:497/954`）、`ui/WorkLog.kt:855-860`（DiffCard 每次重组都数一遍行数，没有 remember）。
- 后果：每次结构性重建都生成新的 Turn，主线程要把整轮所有 diff 逐行统计一遍。文件超过 4000 行时虽然不显示正文，统计照样跑全文。
- 修法：在 `buildTurns`（后台线程）里算好，结果放进 ToolDiff。

**21.【确认】工作日志是一个不懒加载的大块**
- 位置：`ui/WorkLog.kt:206-250` 用的是普通 Column 加 verticalScroll，整轮所有步骤和 DiffCard 一次全部组合；`:1032`、`:1070` 用了 IntrinsicSize，测量开销翻倍。
- 修法：见第 2 节，把步骤拆成 LazyColumn 的独立行；代码行改固定行高。

**22.【确认】大会话回放时有 O(n²) 复制**
- 位置：`SessionStore.kt:3350-3354`（staged 每帧 `transform` 后再 `toMutableList`）、`:3453-3461`（超过 1500 条后，每次 append 都新建 HashSet 并过滤 `_turnTimes`）、`:3440`（每次流式 flush 都复制整个列表）。
- 修法：staged 期间原地修改；`capMessages` 改为批量执行，或在 commit 时统一裁剪。

**23.【确认】session/load 重放后，列表会被拉回底部，工作日志的展开状态也会丢**
- 位置：`ui/ChatScreen.kt:208-215`，只要 lastUserId 变化就 `animateScrollToItem(0)`；重放时 `nextItemId` 不重置，id 全部重新生成，而 `expandedWork` 以 id 为键。
- 修法：只有新增的、不是回放来的 User 条目才滚到底；展开状态改用稳定的键（例如 user 消息的内容哈希或 messageId）。

**24.【确认】每秒一次的计时让整个 WorkRow 重组；六边形状态图标每帧重组**
- 位置：`Transcript.kt:501-516,632`（`elapsed` 在 WorkRow 作用域里读，注释却说是"叶子组件"）、`ui/Workbench.kt:80-89`（StatusHexagon 在组合阶段读动画透明度）。
- 修法：计时抽成 `LiveElapsedText` 叶子组件；透明度挪到 `drawBehind` 或 `graphicsLayer` 的 lambda 里读。

**25.【确认】转向之后，前一段没有结束时间**
- 位置：`SessionStore.kt:3364-3373`，下降沿只给最后一个 User 打上 end。
- 后果：前一段显示"查看过程 · N 步"而不是耗时，悬浮胶囊的计时也归零重来。t3code 显示的是总时长加 "Continued for"。
- 修法：转向时给前一段补上 end。

**26.【确认，已更正】断线重连后，实时活动的计时会从 0 重新开始；App 启动前就在跑的回合计时偏短**
- 位置：`ConnectionManager.kt:1091-1117`。计时起点 `turnStart` 只在 running 上升沿取当前时间（`:1103-1104`）。`onDisconnected` 会把 running 置为 false（`SessionStore.kt:1175-1198`），重连后 running 再次变 true，`turnStart` 就被重置成重连那一刻。
- 后果：手机息屏或网络切换引起的重连很常见，每次重连后通知上的计时都从 0:00 重新开始。App 启动时、或者另一台设备发起的回合已经在跑，计时也只能从 App 得知的那一刻算起。
- 更正说明：上一版写的是"`startedAtMillis` 为 0 时每次重建都归零"，这个判断不对。上升沿总会给 `turnStart` 赋值，所以 `SessionService.kt:237-240` 的兜底分支实际走不到。
- 修法：bridge 在 running 从 0 变 1 时记下回合开始时间，通过 `turn_running` 标记和 attach 快照下发，客户端以它为准；客户端侧在"因断线而下降"时不重置 `turnStart`，也不标记完成。

**27.【确认，动效和性能都受影响】流式输出的代码块挂着 animateContentSize**
- 位置：`HighlightCodeBlock.kt:351`（rerere）。
- 后果：每来一个 chunk 就触发一次弹簧高度动画，LazyColumn 的条目每帧重新测量，内容被裁切、跟不上文字。
- 修法：流式输出期间关掉，只在用户切换自动换行时才开。

**28.【确认】每次结构性重建都把整个会话的 diff 重新合并、重新统计**
- 位置：`TranscriptModel.kt:314-329`。
- 后果：虽然在后台线程，但每来一次工具更新，开销都和会话里全部 diff 文本量成正比，长会话越跑越慢，转录刷新延迟变大。
- 修法：按 ToolDiff 实例缓存统计结果（内容不变就复用），只重算本次变化的那一条。

### P3：小问题和代码质量

**bridge**
1. `hub.go:1823`：`go killProcessTree(p.cmd)` 在 `p.cmd` 为 nil（进程还没起来）时什么都不做；kill 到 procDied 之间进来的请求还会路由到这个快死的进程。
2. `hub.go:1848`：日志固定打印 `*idleTTL`，但走 `orphanReapDelay` 时实际是 5 分钟；`hub.go:1839` 在计时器已经运行时，较短的 TTL 不会生效。
3. 数据竞争：`c.id` 在 `hub.go:1446` 持锁写，`client.go:61`、`main.go:1261` 却不加锁读。可以用 `go test -race` 验证。
4. `procDied` 没有清 `lastPrompter`。
5. `hub.go:1126`：没有会话归属的 agent 请求，会从 `h.clients` 这个 map 里随便挑一个客户端处理（map 遍历顺序不确定）。
6. `hub.go:507`：`ReadBytes` 没有单行长度上限，`hub.go:507-510` 每行还多做两次复制（`string(line)` 加 `[]byte(trimmed)`）。
7. `hub.go:2209-2215`：改 id 时做 map 解析再重新编码，会把 `<>&` 转义成 `\u003c` 之类，帧变大。`hub.go:1247` 每条 session/update 都再完整解析一遍，只为检测配置变更。修法：按字节改 id，或者 `SetEscapeHTML(false)`；用 `bytes.Contains` 预先筛一遍。

**App**
8. `MainActivity.kt:74-77`：在 composition 里给单例 cm 赋值了一个捕获 Activity 的 lambda，Activity 销毁后会泄漏，直到下次重新赋值。
9. `SessionStore.kt:2665/2823/2866`：`withContext(scope.coroutineContext)` 把 store 的 Job 带了进来；store 被 drop 时，用户已经回答的 elicitation 不会 respond。
10. `SessionService.kt:103-109`：PARTIAL 唤醒锁没有超时，连接期间一直持有（这是有意设计，但建议在设置里说明耗电影响）。
11. `TailnetManager.kt:92-101`：stop 和正在进行的 start 有竞态，poll 会被重新拉起，最后报"启动超时"。
12. `Transcript.kt:803-813` FreshEntry 的三个问题：用墙钟时间判断 3 秒窗口；滑出屏幕再滑回会重放动画；排队消息变成气泡时，淡出和上升两段动画叠在一起。
13. `Composer.kt:760` 与 `:317-324`：stopping 期间连"发送"也被禁用，没法排队；而键盘的发送路径不检查 stopping，两边行为不一致。
14. `Composer.kt:818-837`：发送菜单打开期间本轮结束，"立即转向"仍然可以点，结果变成一条普通 prompt，却带着"已转向"角标。
15. `SessionStore.kt:3756`：计划原位更新时把 `streamingId` 置空，紧接着的 agent 文本会另起一个气泡，代码块可能被拆断（疑似）。
16. `SessionStore.kt:526-544`：流式快速路径不比较 `subagentTurnIds`，子代理变化要等下一次结构变化才显示。
17. `WorkLog.kt:941-947,858`：diff 缓存键是文本长度和行数，内容变了但长度相同时会显示旧的 diff（疑似）。

**注释和实现不一致**
- `Transcript.kt:501-516` 注释说 elapsed 是叶子组件，实际不是。
- `WorkLog.kt:163-165` 注释说"t3code 打开时停在顶部"，但 t3code 运行中的分组会跟随到底（`thread-work-log.tsx:442,725`）。
- `hub.go:1848` 见第 2 条。

---

## 2. 活动行可见化（对照参考图）

**目标样式**：运行中不折叠。顶部一行"工作中 9:43 · +144 −2"，下面按时间顺序展开每个步骤：思考折叠成一行"思考 ›"，编辑直接显示 diff 卡片，命令一行、输出折叠。结束后整轮折叠成"工作了 9 分 43 秒 · +144 −2"。

**t3code 的依据**
- 运行中的轮次永远不折叠：mobile 见 `threadActivity.ts:1309-1320`；web 见 `MessagesTimeline.logic.ts:1183,1603`。
- 每个步骤是虚拟列表里的独立一行（`ThreadFeed.tsx:4391-4416`）；展开后跟随到底（`thread-work-log.tsx:442,725`）。
- 结束后才折叠成 "Worked for {duration}"，+/− 统计显示在折叠行上（`threadActivity.ts:1366-1372`、`ThreadFeed.tsx:2082-2087`）。
- 内联 diff 卡片是 DevinGo 自己已有的（`WorkLog.kt:846-935`），t3code 并没有，所以这部分是改默认可见性，不需要移植。

**改法**
1. **数据**：`buildTranscriptModel`（后台线程）里，最后一轮且仍在运行时，不再只输出一个 `RowKind.Work`，而是输出一行 `WorkHeader`，再按 `turn.body` 的原顺序为每个步骤输出一行 `WorkStep`，和 agent 正文交错排列。key 用 `s${item.id}`；contentType 分为 thought、tool、edit、group。已结束的轮次仍是单个折叠行。
2. **默认规则**：
   - 运行中全部展开。
   - 思考行折叠，只有最新一条显示单行预览。
   - 编辑工具直接显示 DiffCard（正文默认 6 行），卡片头可以单独折叠。
   - 结束时自动折叠；用户在运行期间手动展开过的保持展开。
3. **配套修复**：第 7 条（`pending` 也算活动；runningDetail 只在最后一轮里找）、第 19–21 条（tail 只给当前行；统计提前算好；改成懒加载行）、第 24 条（计时用叶子组件）。
4. **性能约束**：只展开最近 40 步，更早的折叠成"更早 K 步 ›"一行；底部锚定直接利用 reverseLayout；diff 计算继续放在后台，缓存键改用内容哈希。

## 3. 计划卡片固定在输入框上方

**现状**
- 整个会话只有一个原位更新的 `Kind.Plan` 条目（`SessionStore.kt:1098-1101` → `upsertPlan :3755-3769`），停在第一次收到计划的那一轮，会话一长就被滚出屏幕。
- 渲染在 `Transcript.kt:840` → `PlanCard :1336-1507`，默认展开。
- t3code 没有固定在输入框上方的计划卡：web 用一条安静的日志行 "Tasks {done}/{total} · {current}"（`session-logic.ts:498-513`）；可以参考的折叠范式是 `QueuedRunsControl.tsx:62-63,253-254`。

**方案**
1. **数据**：在模型里新增 `activePlan`，包含 entries、done、total、current（第一个 in_progress，没有就取第一个 pending）。转录里原来的位置改成一条安静行"计划已更新 3/7"。
2. **位置**：放在 `ChatScreen.kt:456-464`（SecretRequestCard）之后、Composer（`:465`）之前。Composer 自带 `imePadding`，所以计划卡会被键盘自然顶起。
3. **折叠态**：一行 44–48dp：「● 计划 3/7 · 当前项」，下面一条细进度条，右侧 ›。点开后高度上限约 240dp，可以滚动。
4. **何时隐藏**：键盘弹出时自动折叠；有权限、提问或密钥卡片，或者有 `/`、`@` 弹出框时隐藏。
5. **退场**：全部完成且本轮结束后，显示"计划完成 7/7"约 3 秒，然后淡出；用户手动关闭后，按计划内容哈希记住，计划有更新时再出现。

## 4. 实时活动（通知）优化

（这个方向的子任务因为服务错误失败了，以下是我自己读 `SessionService.kt`、`LiveStatus.kt`、`MainActivity.kt` 后整理的。）

**为什么单调**：单会话卡片的内容是固定的：
- 标题固定为"Devin 正在工作"（`SessionService.kt:323`）。
- 正文是 `runningDetail ?: "处理中"`（`LiveStatus.kt:116`），而 runningDetail 本身常常卡在"思考中"（第 7 条）。
- 进度条永远是不确定进度（`:241-244`），状态文字固定为"工作中"（`:245`）。
- 唯一的按钮是"打开"（`:197`）。

**审查时额外发现的两处（确认）**
- "打开"按钮是多余的：`SessionService.kt:196` 已经设了点卡片打开 App，`:197` 又加了一个效果完全相同的"打开"按钮，占掉了唯一的按钮位。建议换成"停止"（运行中）或"查看改动"（完成后）。
- 失败卡片只写"本轮失败"（`LiveStatus.kt:130`），不显示原因，用户必须打开 App 才知道哪里出错。

**建议（按投入从低到高）**
1. **先修两个 bug**：第 6 条（管线移到服务里）、第 26 条（重连后计时归零）。
2. **信息分层**：
   - 标题：会话名或项目名。
   - 正文：当前动作，例如"编辑 SelectedMealFeeDialog.vue"或"运行 go test ."。
   - subText：「第 12 步 · +144 −2」。
   - 需要在 `LiveStatus` 和 `ActivitySnapshot.extras` 里新增步数、diff 统计、计划进度这几个字段（都是字符串，`START_STICKY` 重启后照样能重建）。
3. **确定进度**：有计划时，`ProgressStyle` 改用 `setProgress(done, total)`，每个计划项对应一个 segment，进行中的那项加 point；没有计划时保持不确定进度。状态文字改成"3/7"或步数。
4. **操作按钮**：
   - 运行中加"停止"（用 broadcast 走取消流程，和现有的允许/拒绝一样不打开 App）。
   - 有排队消息时，正文末尾显示"排队 2"。
   - NeedsInput 状态下，如果问题是纯文本，可以加 `RemoteInput` 直接回复（疑似可行，要看 elicitation 的 schema）。
5. **完成卡片**：「已完成 · 9:43 · 改了 5 个文件 +144 −2」，按钮"查看改动"直接跳到 review sheet，再加"继续"（`RemoteInput` 发下一条）。失败卡片显示错误信息的第一行，而不是固定的"本轮失败"（`LiveStatus.kt:130`）。
6. **多会话聚合卡片**（`applyAggregate`）：每一行也补上当前动作和步数。

## 5. 动效（完整版）

路径相对 `app/app/src/main/java/com/devingo/app/ui/`，rerere 组件另注。为了不和第 1 节的缺陷编号混淆，本节问题编号用 M1–M23。"确认"指看代码就能看出问题；"疑似"需要真机配合 5× 动画缩放复核。

### 5.1 现有动效清单（已剔除 import 和注释）

| API | 次数 | 分布 |
|---|---|---|
| AnimatedVisibility | 26 | Composer 5、Transcript 5、WorkLog 4、ChatScreen 2、HomeScreen 2、三张卡片各 1、Revert/ChatSheets/FWC/Settings/Markdown/HighlightCode 各 1 |
| animateFloatAsState | 13 | 基本都是 chevron 旋转，另有 pressScale 和胶囊 separation |
| animateContentSize | 9 | WorkLog 4、Transcript 1（计划卡）、Composer 1、FWC 1、PermissionCard 1、HighlightCodeBlock 1 |
| AnimatedContent | 7 | AppShell 页面、Composer 发送图标、FWC 状态、Home 状态、Transcript 状态行和步骤行、Pill loading |
| steppedShimmer / shimmer / rerere Shimmer | 7 / 2 / 1 | 三套实现 |
| rememberInfiniteTransition | 4 | 六边形脉冲、子代理圆点、旧 shimmer、rerere shimmer |
| animateItem | 4 | Transcript 1、Home 3 |
| animateDp / animateColor / Animatable | 2 / 1 / 1 | — |
| Crossfade / updateTransition / SharedTransition / animateBounds | 0 | — |

- **时长**：用到了 100、120、140、150、160、180、200、220、240、900、1200、1400ms，外加步进扫光 1350+1450ms。
- **默认 spring 写法共 65 处**：fadeIn() 17、fadeOut() 16、expand 10、shrink 12、animateContentSize() 8、slide 7。
- **曲线有 4 种**：tween 默认的 FastOutSlowIn、FWC 的 easeOutCubic(0.215,0.61,0.355,1)、Linear（rerere）、默认 spring。

### 5.2 不一致之处（均已确认）

- **展开/折叠有五套写法。**
  - WorkRow：expand tween180 加 fade 140/120（`Transcript.kt:701-706`）。
  - WorkLog 各行、计划卡、Shell 行：默认 spring，外层还套了 animateContentSize（`WorkLog.kt:307/331、399/432、487/553、757/794`，`Transcript.kt:1304、1365/1424`）。
  - 权限详情：只靠 animateContentSize 加 `if`，没有淡入（`PermissionCard.kt:191`）。
  - Markdown details：AnimatedVisibility 默认参数（`MaterialMarkdown.kt:169`）。
  - 搜索栏、RevertSheet、设置页：默认参数。
- **Chevron 有三种转向、三种节奏。**
  - 0→90：Transcript 547/1240/1412、子代理 96，用 tween180/200 或默认 spring。
  - 0→180：WorkLog 538/752，用默认 spring 或 tween200。
  - -90→0：PermissionCard 116、SessionList 95。
- **淡入淡出至少五组时长**：140/120（Transcript）、150/100（Composer）、160/120（Composer 工具栏、FWC label）、180/120（FWC、Home）、220/150（AppShell），另外还有默认 spring。
- **同一件事用了两条曲线。** 胶囊横移用 240 easeOutCubic（`FWC.kt:65`），列表给胶囊让位（capsuleInset）用 240 FastOutSlowIn（`ChatScreen.kt:315-318`），胶囊自身淡入却是 180。
- **Home 同一个列表里有两套 animateItem。** 组头和"更多"行用默认（`HomeScreen.kt:495、569`），会话行用自定义 180/120 加 spring MediumLow（`:544-554`）。
- **三套 shimmer。**
  - steppedShimmer：步进、按前台和"减少动态效果"门控（做得好）。
  - Workbench.shimmer：1400ms 用默认 FastOutSlowIn，扫光忽快忽慢，而且 60fps 常驻（`Workbench.kt:114-142`）。
  - rerere Shimmer：1200 Linear（`Shimmer.kt:53-58`）。
- **按压缩放 pressScale 只有 4 处**（Sheet 关闭钮、PillButton、筛选钮、子代理卡）。发送钮、胶囊分段、MetaAction、各列表行都只有 ripple。

### 5.3 按状态变化排列的问题

#### A. 高优先级（高频操作，或跳变明显）

**M1【确认】流式输出时代码块高度在变** — rerere `HighlightCodeBlock.kt:351`（同第 1 节第 27 条）
- 现象：代码 Text 上挂着 animateContentSize，每来一个 chunk 就触发一次弹簧高度动画，LazyColumn 的条目每帧重新测量。内容被裁切、跟不上文字，像"橡皮筋"。
- 修法：只在用户切换自动换行时开启（例如 `if (!streaming && wrapToggled)`），流式增长期间不做动画。

**M2【确认】尺寸动画嵌套** — `WorkLog.kt:307+331、399+432、487+553、757+794`；`Transcript.kt:1365+1424`；`Composer.kt:408 + 413/420`
- 现象：外层 animateContentSize（默认 spring）加内层 expandVertically（又一个 spring），两套时钟同时驱动高度，展开时出现二次缓动或轻微回弹。WorkLog 外面还有 maxH 动画（`WorkLog.kt:129`），再加上 stickToEnd 的 scrollTo，三者叠在一起。
- 修法：删掉外层 animateContentSize，只保留 AnimatedVisibility，统一用 Motion.standard。

**M3【确认】输入框获得焦点时，从胶囊切到展开态** — `Composer.kt:450-455、497-511`，以及约 590 行的第二个 ComposerSendArea
- 现象："+"按钮和发送钮都是 `if (!expanded)` 直接移除。发送钮在第二处重新创建，等于从行尾瞬移到工具栏右下角；只有工具栏在做 160ms 淡入。
- 修法：用 LookaheadScope 加 `Modifier.animateBounds`（或 SharedTransitionLayout 的 sharedElement）让同一个发送钮平移过去，"+"用淡出加缩放。

**M4【确认】发送钮在 Disabled 和 Send 之间切换** — `Composer.kt:781-812、773-777`
- 现象：两个状态显示的是同一个箭头，但 AnimatedContent 按枚举值切换。输入第一个字或清空时，箭头缩到 0.8 再淡入，平白闪一下；底色从灰到黑是瞬切。
- 修法：加 `contentKey = { it == SendState.Stop }`，底色改用 animateColorAsState(snappy)。Stop→Send（回合结束）同样走这条路径。

**M5【确认】权限、提问、密钥卡片的出现和处理完成** — `PermissionCard.kt:91-97`、`PendingUserInputCard.kt:95-101`、`SecretRequestCard.kt:75-81`
- 现象：只做了 slide 加 fade，没有 expand。出现时上方转录区在第一帧就让出整张卡的高度（跳变）；退出时位置一直占着，结束瞬间转录区才回落。进入用 MediumLow、退出用默认 spring，进出不对称。
- 连续两个权限请求（A→B，中间没有 null）时内容瞬间替换。`showDetails`（`PermissionCard.kt:115`）没有按请求作 key，上一张卡的展开状态会带到下一张。
- 修法：enter 改成 `expandVertically(standard) + slideIn(it/4) + fade`，exit 对称并更快；内容用 `AnimatedContent(targetState = p.id)`；`remember(p.id)`。

**M6【确认】连接断开/重连横幅** — `ChatScreen.kt:994-1011`
- 现象：用的是默认 AnimatedVisibility。退出时 content 已经是 null，文字变空、颜色被重置，只剩一条空灰条在收起（闪）。几个状态之间的文案和颜色都是瞬切。横幅会把整个 LazyColumn 往下推，每帧重新布局。
- 修法：照 Composer 的 lastTrigger 做法保留上一份内容；文案用 AnimatedContent 淡入淡出；颜色用 animateColorAsState；高度用 standard 曲线；或者改成浮层，不推布局。

**M7【确认】Sheet 被父级直接关掉** — `ChatScreen.kt:536、573、693、713、732、736`
- 现象：直接把状态置为 false 或 null，ModalBottomSheet 从组合中移除时没有退出动画，瞬间消失。"定位引用""编辑排队""重命名成功"都走这条路径。
- 修法：统一改成先 `sheetState.hide()` 再回调；可以给 DevinSheet 暴露一个 `requestDismiss` 或 `closeSignal`。

**M8【确认】工作日志里工具完成，转圈变成结果** — `WorkLog.kt:519-550`
- 现象：`when` 直接换组件，转圈瞬间变成空白、chevron 或 ✕，没有"成功"反馈；"已复制"也是瞬切。
- 修法：尾部套 `AnimatedContent(targetState = status)`，用 snappy 的 fade 加 scale 0.6→1；成功时先显示 ✓ 约 600ms 再变成 chevron。

**M9【确认】WorkRow 的状态切换** — `Transcript.kt:558-580、627-656、641`
- 占位行"正在思考…"换成完整行时（`return@Column`）高度瞬变，reverseLayout 下上方内容被顶开。
- "工作中 · m:ss"变成"工作了 N 秒 · N 步"是瞬切。
- 计时 Text 没有等宽数字（tnum），宽度每秒抖动，连带后面的"· N 个失败"一起动。
- 修法：标题用 AnimatedContent 淡入淡出；计时加 `fontFeatureSettings = "tnum"`；占位行和完整行放进同一个 AnimatedContent，加 SizeTransform(standard)。

**M10 浮动胶囊（FloatingWorkingControl）**
- 【确认】`FWC.kt:132` 的 `if (hasCapsule)` 让胶囊瞬间消失，只剩 ↓ 按钮，Row 重排后按钮位置跳一下。
- 【确认】`FWC.kt:177-207` 的子代理、排队分段直接出现或消失，宽度有动画，内容却没有淡入。
- 【疑似】`FWC.kt:369-387` 每换一个工具，detail 文案都会改变胶囊宽度，经 145 行的 animateContentSize 每次缩放约 240ms，胶囊像在"呼吸"。149 行的 AnimatedContent 默认带 SizeTransform，又和 145 行嵌套。
- 修法：胶囊和各分段都套 AnimatedVisibility（fade + expandHorizontally）；detail 设固定宽度上限，用 AnimatedContent 淡入淡出；AnimatedContent 写 `using SizeTransform(clip = false)` 或干脆去掉。

**M11【确认】页面导航** — `AppShell.kt:102-107`、`ChatScreen.kt:172`、`HomeScreen.kt:698-701`
- 现象：Home↔Chat 进出都是对称的淡入加缩放 0.98，看不出"推入/返回"的方向。用的是 BackHandler，不是 PredictiveBackHandler，返回手势不跟手。设置页从底部滑入，用默认 spring，和 Chat 转场不是一种语言。
- 修法：按方向区分 push 和 pop：进入时 slideX(1/4) + fade，旧页 -1/10 视差；返回方向相反。接入 PredictiveBackHandler 驱动 SeekableTransitionState。

#### B. 中优先级

**M12【确认】退出时内容先变空，空容器再收起** — `RevertSheet.kt:136`（`selected?.let`）、`Composer.kt:425`（`citation?.let`）、`Composer.kt:413-418`（attachments 已清空）
- 修法：退出期间保留最后一个非空值（last-non-null）。

**M13【疑似】转录列表的插入和删除** — `Transcript.kt:262-269、340-346`
- 现象：placementSpec 为 null，同时 fadeOut 120。删一行时它原地淡出、其他行瞬间补位，两者重叠出"鬼影"。排队气泡出现是瞬切（不在 FreshEntry 内）。排队消息变成用户气泡时两者之间没有视觉连续。
- 修法：删除时 fadeOutSpec 设为 null（直接移除）；排队行也套 FreshEntry；排队变发送可以考虑共享元素。

**M14【疑似】reverseLayout 下展开 WorkRow** — `Transcript.kt:701`
- 现象：底部条目变高时锚点在底部，标题被往上推，看起来不像"向下展开"。
- 修法：展开时按增量 `scrollBy` 补偿，或者接受现状但缩短时长。

**M15【疑似】滚到底按钮** — `ChatScreen.kt:409、213`
- 现象：离底部很远时 animateScrollToItem(0) 会组合中间所有条目，可能掉帧。
- 修法：距离超过约 10 个条目时先 `scrollToItem(3)` 再 animate 到 0（iOS 也是先跳后滑）。

**M16【确认】数字跳变**
- 位置：排队数、子代理数（`FWC.kt:187、200`）、计划 done/total（`Transcript.kt:1388`，没有 tnum）、上下文百分比（`ChatScreen.kt:1041`）、diff 的 +/−。
- 修法：计数类用"数字滚动"：`AnimatedContent(targetState = n)` 配 `slideInVertically { if (up) it else -it } + fade`（snappy），每一位单独做 key，统一加 tnum。计时器和倒计时只加 tnum、不做滚动，否则每秒都在动，太吵。

**M17【确认】骨架屏 shimmer** — `HomeScreen.kt:887、896`
- 现象：每个色块各自一个 InfiniteTransition，扫光速度随块宽变化；曲线非线性；60fps 常驻。
- 修法：所有骨架共用一个 progress，按屏幕坐标画渐变，或者直接复用 steppedShimmer；删掉 Workbench.shimmer。

**M18【确认】状态六边形停止脉冲** — `Workbench.kt:80-89`
- 现象：pulsing 变成 false 时，alpha 从约 0.45 直接跳到 1。另见第 1 节第 24 条（每帧重组）。
- 修法：停止时用 Animatable 回到 1（snappy），读取挪到绘制阶段。

**M19【确认】复制图标在 Copy 和 ✓ 之间切换** — `Transcript.kt:978、1406`
- 现象：瞬切。
- 修法：AnimatedContent 加 scale 0.6 的 snappy 过渡。

**M20【疑似】按压反馈** — `PermissionCard.kt:283`、`PendingUserInputCard.kt:406`
- 现象：ripple 颜色用的是 surfaceContainer，几乎看不见。发送钮和胶囊分段没有缩放反馈。
- 修法：主要可点元素统一 `pressScale`（0.96，micro spring）；ripple 改用默认 LocalIndication。

#### C. 系统层面与次要问题

**M21【确认】"减少动态效果"** — `Workbench.kt:52-62`
- 现象：isReducedMotion 用的是无 key 的 `remember`，只读一次、不监听，而且只判断 `== 0f`。只有 9 处调用它，其余 65 处默认 spring 都没走这个开关。
- 补充：Compose 自身会通过 MotionDurationScale 监听 ANIMATOR_DURATION_SCALE，缩放为 0 时默认动画会直接跳到终态；但自定义门控不会实时更新，两者可能不一致。由 delay 驱动的扫光和计时不受缩放影响，这是对的。
- 修法见 5.5。

**M22【疑似】键盘（IME）**
- Composer 用 adjustResize、edge-to-edge、`navigationBarsPadding().imePadding()`，做法正确。
- 键盘动画期间 LazyColumn 每帧都要重新布局，需要实测帧耗时。
- `TerminalSheet.kt:153` 在 ModalBottomSheet 内又加了 imePadding，可能重复叠加 inset。

**M23 小项**
- `ChatSheets.kt:253` 的勾选用默认 scaleIn。
- MaterialMarkdown 的 chevron 用默认 spring。
- WorkLog 中每步 `entries.forEach` 没有 `key(id)`，新步骤出现是瞬切。
- 【疑似】同类工具达到 2 个时，Step 行会瞬间换成 Group 行。

### 5.4 做得好的地方（保留并推广）

- FreshEntry：3 秒新鲜度门控、回放不播动画，而且用 graphicsLayer（它的三个小漏洞见第 1 节 P3 第 12 条）。
- steppedShimmer：只在绘制阶段失效、暂停期间零帧、按前台门控。
- 卡片和 Composer popup 保留 last 值，退出时还有内容可播。
- 胶囊 separation 用 graphicsLayer.translationX。
- 流式增长和 placement 都不做动画。

### 5.5 统一动效系统

新建 `ui/theme/Motion.kt`。表中 response 指 2π/√stiffness，对应 SwiftUI 的 response 概念。

| Token | spring（damping / stiffness） | 约合 response | tween 兜底 | 用途 |
|---|---|---|---|---|
| micro | 1.0 / 1500 | 0.16s | 100ms | 按压、勾选、图标切换、复制反馈 |
| snappy | 0.9 / 700 | 0.24s | 150 进 / 100 出 | chevron、计数滚动、发送图标、状态文案 |
| standard | 1.0 / 400 | 0.31s | 220 进 / 160 出 | 展开折叠、横幅、卡片、胶囊尺寸、Sheet 内部切换 |
| emphasized | 0.86 / 260 | 0.39s | 320 进 / 220 出 | 页面推入/返回、共享元素（发送钮）、设置页 |
| gentle | 1.0 / 200 | 0.44s | 260 | 新消息进入（替换 ENTRY 220） |
| ambient | — | — | 900 往返 / 扫光 1350+1450 | 脉冲、扫光（保留现状） |

**规则**
1. 位置、尺寸、缩放一律用 spring（被打断时保留速度，能自然接上），并带上 `IntOffset/IntSize.VisibilityThreshold`。透明度用 tween，alpha 用 spring 没有意义。
2. 退出时长约为进入的 0.7 倍，不用 delay；只有 label 交接可以保留 80ms 的错位。
3. 进入要"从来源处出现"：卡片和 popup 从输入框方向 slide(1/4) + expand；列表新项上升 8–12dp（现在是 25dp，偏大）。
4. 高频操作降一档：打字触发和逐 chunk 的变化不做动画或用 micro；点按触发用 snappy；用户主动发起的大块变化用 standard 或 emphasized。
5. 动画尽量只改 graphicsLayer。改布局的 expand 动画只用在矮的条目上，单个条目不超过一屏。
6. 原有 Transcript token 的映射：DISCLOSURE → standard，FADE_IN/OUT → standard 的 fade，ENTRY → gentle。

```kotlin
@Immutable data class DevinMotion(val reduced: Boolean) {
  fun <T> spatial(t: MotionToken): FiniteAnimationSpec<T> =
    if (reduced) snap() else spring(t.damping, t.stiffness)
  fun fadeIn(t: MotionToken) = fadeIn(tween(if (reduced) 80 else t.inMs))
  fun fadeOut(t: MotionToken) = fadeOut(tween(if (reduced) 60 else t.outMs))
  fun expand() = if (reduced) fadeIn(Standard) else expandVertically(spatial(Standard)) + fadeIn(Standard)
  fun shrink() = if (reduced) fadeOut(Standard) else shrinkVertically(spatial(Standard)) + fadeOut(Standard)
}
val LocalMotion = staticCompositionLocalOf { DevinMotion(false) }
@Composable fun rememberSystemReducedMotion(): State<Boolean> // ContentObserver 监听
  // Settings.Global.getUriFor(ANIMATOR_DURATION_SCALE) 和 TRANSITION_ANIMATION_SCALE，取值 == 0f
```

**"减少动态效果"的接入**
- 在 DevinGoTheme 里 `CompositionLocalProvider(LocalMotion provides DevinMotion(systemReduced || prefs.reduceMotion))`。Prefs 新增一个应用内"减少动态效果"开关，因为 Android 没有 iOS 那种独立的 Reduce Motion 系统项。
- 减少模式参照 iOS 的语义：位移、缩放、展开类动画改成短淡入淡出（不是一刀切成全无），无限动画全部停掉。
- `isReducedMotion()` 改为返回 `LocalMotion.current.reduced`，现有 9 个调用点不用改。
- 不要再手动乘 animator scale，Compose 已经乘过一次。

**迁移顺序**
1. 新建 Motion.kt 和 LocalMotion，接入 isReducedMotion（零视觉变化）。
2. 处理 M1、M2、M4、M7、M12（删多余的动画、补 key 和 last 值），收益最大、风险最低。
3. 统一 chevron（全部改成 0→90，snappy）和展开折叠（全部用 Motion.expand/shrink）。
4. 卡片、横幅、胶囊、工具行状态、WorkRow 标题（M5、M6、M8、M9、M10）。
5. 页面推入/返回、预测性返回、发送钮共享元素（M3、M11）。
6. 数字滚动组件 `RollingNumber`（M16），合并 shimmer（M17）。
7. 最后统一按压反馈（M20）。

### 5.6 性能验证（交付前需要在真机上量）

- **Macrobenchmark**：在 baselineprofile 模块新增 `TranscriptScrollBenchmark`。现在只有 StartupTimingMetric，需要补 FrameTimingMetric，并在 `CompilationMode.Partial()` 和 `None` 两种模式下各跑一遍。场景：
  - 打开内置的长会话样例，fling 转录 3 次；
  - 展开和折叠 WorkRow 以及 WorkLog 工具行；
  - 点输入框让键盘弹起，再收起；
  - 打开和关闭 Sheet；
  - 如果有 mock 桥接，加一个 10 秒流式输出。
  - 看 frameDurationCpuMs 的 P50/P90/P99 和 frameOverrunMs，目标是 P90 在 8ms 以内（120Hz 设备）。
- **自定义 trace**：关键路径加 `trace("WorkRow")`、`trace("CodeBlock")`，用 TraceSectionMetric 量化。
- **Layout Inspector 重组计数**：确认 steppedShimmer 和胶囊 separation 是 0 次重组；计时器只重组叶子节点；修完 M1 后，流式输出时 HighlightCodeBlock 和 LazyColumn 条目的 measure 次数明显下降。
- **JankStats**：在 profile 或 debug 构建里接入，用 PerformanceMetricsState 标注 `streaming`、`ime`、`expand` 等状态，按状态统计卡顿占比。
- **辅助手段**：
  - 开发者选项把动画缩放调到 5× 或 10×，逐条复核"确认"项，对比修改前后的录屏；
  - 用 `adb shell dumpsys gfxinfo com.devingo.app framestats` 采帧数据；
  - 用 Perfetto 加 Compose runtime-tracing 定位 measure 尖峰；
  - 把动画缩放设为 0，验证所有状态都能直接到达终态，没有残留的半透明。

## 6. 拆分建议

**hub.go（约 3661 行）**：按现有的分节注释切成以下文件：
- `proc.go`、`dispatch.go`、`devin_in.go`
- `sessconfig.go`、`gateway.go`
- `session.go` 和 `journal.go`、`delivery.go`
- `frames.go`、`fs.go`、`git.go`

另外，"投递对象是 loaders 还是 subs"的选择逻辑写了三遍（`hub.go:1176-1182`、`1254-1260` 和 broadcast*），可以合并成 `s.audienceLocked()`；main.go 里每个 handler 都重复写 method、auth、origin 检查，可以抽成 `withGuards` 中间件。

**SessionStore.kt（约 3770 行）**：
- `TurnState`：纯状态机，可以单独写单测，第 1、17 条都在这里修。
- `JournalCursor` 和 `ReplayCoordinator`。
- `TranscriptBuffer`、`PromptRunner` 和 `PromptEncoder`。
- `AgentRequestBroker`、`SessionConfig`。
- `SubagentTracker` 和 `ShellTracker`。
- `WorkspaceOps` 接口：替代构造函数里那十几个 git/fs lambda。
- `TranscriptCodec`。

## 7. 未覆盖或需要你补充的
- `bridge/mcp.go`、`bridge/pty.go` 没有逐行审。
- 多会话聚合通知（`notification/SessionActivity.kt`、`ActivityPresentation`）没有细看；第 4 节只基于 `SessionService`、`LiveStatus`、`MainActivity`。
- 空态、错误态、断网态的呈现没有专门审，目前只覆盖了断线横幅的动效（M6）。
- 和 t3code 的交互对比只做了活动行、计划卡片、实时活动三处。
- Markdown 解析在外部库 BetterMarkdown 里，仓库里没有源码，"每次重新解析"这一点无法核实。
- 所有性能和动效结论都是读代码推断，没有实测；"疑似"条目需要真机或 `go test -race` 验证，动效条目建议用 5× 动画缩放录屏复核（方法见 5.6）。

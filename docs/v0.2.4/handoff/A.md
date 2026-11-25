# 角色 A 交接（阶段 1）

- 分支：v024/a-bridge    最后提交：ba4493e

## 完成

- T2.1：`devin acp` 子进程管道重建为 os.Pipe，drain 有序的 teardown——watcher 先等 stdout/stderr 排空再宣布死亡，尾部帧（常含最后一个 prompt 的真实结果）不再丢失；Windows 下 taskkill /T /F 杀整棵树。测试：`TestOrphanGrandchildReaped` 等（commit 8694d87）。**可选项 Job Object 未做**（见下）。
- T2.2：elicitation/secret 类"需要用户回答"的请求离线挂起（permTTL），广播给所有订阅者（first reply wins），无人在线时推送 elicitation 文案"Devin 有问题需要你回答"。超时取消形状按方法区分：elicitation 用 `{"action":"cancel"}`，permission 用 outcome 形状。测试：`TestElicitationPendsOfflineAndRedelivers`、`TestElicitationBroadcastAndTimeoutShape`（commit a2c219c）。
- T2.3：prompt stall 看门狗。`-prompt-stall` flag（默认见 main.go），每会话一个定时器、重叠 prompt 共享；窗口内有 devin 活动则 re-arm；真卡住先发 `session/cancel`（notification，无 id），`stallCancelGrace` 后合成错误帧收尾，running 不再永远不归零。测试：stall/LATE 行为用例（commit 934a30a）。
- T2.4：已托管会话再次 `session/load` 时 journal 重置为新 epoch（seq 继续攀升不回 1，epochStart 记录当前 epoch 起点），resync 带 reset 语义。连锁修复：`TestSessionLoadResyncsSubscribers` 改为扫描至静默找 `_devingo/session_resync`（commit 92e074d）。
- T2.5+T2.6：journal 单帧超限不再清空整个 journal（最新一条永远保留）；`_seq` 帧与 jResp 包装帧在 appendLocked 时预渲染进 journalEntry，attach 回放不再每条两次 Marshal——**benchmark 5000 条（30% jResp）回放从 ~34ms 降到 ~0.57ms**（数字在 commit 信息里；progress.txt 由主代理填写）。测试：journal 驱逐/回放用例 + `BenchmarkAttachReplay`（commit 76e5361）。
- T6.2（bridge 部分 C1）：`turn_running`、attach 结果、needLoad 均下发 `turnStartedAt`（commit d03c523）。
- T2.7：**bug 已复现确认**——慢消费者以 afterSeq=0 重连 attach 多个会话时，回放溢出条数型队列（5512 条）被踢。改为按字节限流：每客户端 64MiB（`clientSendByteCap`），`deliverLocked` 入队累计字节、超限才踢并打日志，writeLoop 出队扣减；条数上限保留为兜底。测试：`TestSlowReattachNotKicked`（修复前 FAIL、修复后 PASS）、`TestSendByteCapKicks`（反向：超字节上限仍踢）（commit ba4493e）。
- T2.8 八项小修复（commit ba4493e）：
  1. spawn 窗口内（p.cmd==nil）reap 不再空转：先把 alive 置 false 并移出 h.procs，再 kill——晚起步的进程首个网关写失败、经 failInit 自行拆除。测试：`TestReapDuringSpawnDropsProc`。
  2. idle 驱逐日志打印实际 TTL（不再固定打 `*idleTTL`）；计时器在跑时更短的 TTL（orphan reap）Reset 提前、更长的不延长。测试：`TestIdleTTLShorterRearmWins`。
  3. `c.id` 数据竞争：改 atomic.Value + `idStr()`，所有读点（writeLoop/ping/disconnect 日志）不再裸读。**`-race` 无法验证，见下**。
  4. `procDied` 清 `lastPrompter`。测试：`TestProcDiedClearsLastPrompter`。
  5. unscoped agent 请求路由确定性：优先任一会话的 live lastPrompter，其次最近连接的客户端（client.connSeq）。测试：`TestUnscopedRoutingPrefersLastPrompter`。
  6. readLoop 32MiB 单行上限（maxDevinLine），超限整行丢弃记日志且 reader 不卡死；`bytes.TrimRight` 零拷贝，去掉 string/[]byte 两次复制。测试：`TestOversizedDevinLineDropped`。
  7. rewriteID 改 `json.Encoder` + `SetEscapeHTML(false)`，`<>&` 不再转义成 `\u003c`；`session/update` 配置检测加 `bytes.Contains` 预筛（config_option_update/current_mode_update），流式热路径不再每条全量解析。测试：`TestRewriteIDKeepsHTMLBytes`。
  8. loaders/subs 投递池选择三处合并为 `s.audienceLocked()`。测试：`TestAudienceLockedPoolSelection`。

## 跳过 / 未复现

- T2.1 的 **Job Object 可选项未做**：Windows 上 `taskkill /T /F` 已覆盖杀树需求，Job Object 属锦上添花（spec 标注为可选）。如主代理认为必要，需另起任务。
- 无其他跳过项；T2.7 为"疑似"任务，已复现并确认。

## 契约变化

- **T2.7 行为变化**：发送队列从条数上限（journalMaxEntries+512=5512 条）改为字节上限 64MiB 为主、条数兜底。踢人日志从 "send queue full; kicking" 变为 "queued bytes … exceed the … cap; kicking"。对 App 无契约影响（被踢后重连 attach 回放语义不变）。
- **T6.2 C1**：`turn_running`/attach/needLoad 新增 `turnStartedAt`（unix nano，0 表示无进行中间合）。App 侧消费是 B/C 的任务。
- T2.2：elicitation 超时取消形状为 `{"action":"cancel"}`（与 permission 的 outcome 形状不同），与 App 侧 handleElicitation 的 cancel/accept/decline 契约一致。
- 其余实现与 2.5 无出入。

## 需要主代理处理

1. **环境限制：Go 工具链是 windows/386（32 位），`-race` 不支持、无 gcc。** T2.8.3 的 c.id 竞争修复（atomic.Value）无法用 `go test -race` 验证——spec 要求 race 验证，实际只能做到"读点全部走 atomic/锁"的静态保证。如主代理有 amd64 工具链，建议补跑一次 `go test -race ./bridge/...`。
2. **T2.1 Job Object 可选项未做**（见上），如需请另派。
3. **T2.6 benchmark 数字需写入 progress.txt**：5000 条回放（30% jResp）34ms → 0.57ms（数字见 commit 76e5361 信息）。
4. **行为变化提醒**：T2.7 字节上限、T2.8.6 超大行丢弃（>32MiB 的单行会被静默丢弃只记日志）——手测时如遇巨型帧缺失属预期。
5. 无新增依赖、无 Gradle 改动、无需手测的 bridge 启动项（按要求未启动 :8790/模拟器/真机）。

## 验证

- `go build ./...` 通过；`go vet ./...` 通过。
- `go test -count=1 .`（bridge 全量）：**ok，59.5s**（最后一次全量，含全部 T2.7/T2.8 新测试）。此前各任务提交时全量分别为 75.9s/79.2s/93.3s 绿。
- 工作区 git status 干净，分支 v024/a-bridge 共 7 个任务提交（76e5361、d03c523、8694d87、a2c219c、934a30a、92e074d、ba4493e）。

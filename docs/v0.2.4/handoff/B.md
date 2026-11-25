# 角色 B 交接（阶段 1）
- 分支：v024/b-core    最后提交：8006cc6

## 完成
- T1.1：`canDrain = attached && client.socketOpen`；断线下降沿不再逐条发死队列，`markAttached`/`finishLoad` 后补 drain；测试：`Queue_BTest`。
- T1.2：`request()` 先把 `TimeoutCancellationException` 译成 `AcpException` 再处理普通取消；测试：`AcpClient_BTest.request timeout...`。
- T1.3：每个 WebSocket listener 局部 `AtomicBoolean` 去重 `Disconnected`，覆盖 `onClosing`/`onClosed`/`onFailure`。
- T1.4：dispatch 入口统一解析 `_seq`；无事件帧、agent 请求、`_devingo/event` 等提前返回路径都通过 `trackSeq` 记账且不重复；测试：`AcpClient_BTest.eventless journaled frames...`。
- T1.5 + C3：`UiState.cancelling` 入 store；看门狗覆盖 `promptJob ?: steerJob`，超时置 `forcedEnd`、清 hub/remote 状态并追加“已强制结束本轮，等待 Devin 确认”；测试：`Cancel_BTest`。
- T1.6：Composer 删除本地 `stopping`，只消费 `ui.cancelling`； cancelling 只禁用 Stop，发送/排队不被禁用。发送菜单按 `activeTurnStartMs` 关闭；`steer()` 在非 running 时退化为普通发送且不打 steered。
- T1.7：`drainDeferred` 保留 `seq > replayBaseSeq` 并按 seq 去重；attach 窗口内已见 `turn_running` 时快照不再覆盖 `hubTurnRunning`；测试：`Replay_BTest`。
- T1.8：实时活动 combine/map/flowOn/distinct/debounce 管线迁入幂等的 `ConnectionManager.startLiveActivityPipeline()`，`SessionService.onCreate` 启动；删除 MainActivity collector，并在 `onDestroy` 清空通知 lambda。
- T1.9：`buildBlocks` 在 prompt/steer 协程的 Default dispatcher 执行；AcpClient 请求序列化移到 Default；发送前按最终 UTF-8 帧长 enforcing 3.75 MiB；App 侧用 Base64 后估算提前拦截并保留输入；附件预检改按 Base64 膨胀；测试：`PromptSize_BTest`。
- T3.7：staged 热路径原地修改，流式 flush/append 不再每次整表复制；裁剪改成 1500+200 滞后批量裁剪并统一清理 `_turnTimes`。
- T3.10：流式快速路径把 `subagentTurnIds` 纳入相等判断。
- T8.1.1：elicitation/secret 应答回跳 store dispatcher 时 `minusKey(Job)`，store drop 不再吞掉已回答的响应。
- T8.1.3：Tailnet 生命周期加 generation，stop/logout 使跨期的 start/poll 失效。
- T8.1.4（SessionStore 侧）：steer 前给上一用户段补 end；新增 `UiState.activeTurnStartMs`（整轮开始，不随 steer 重置）供胶囊和菜单使用。

## 跳过 / 未复现
- 无。T1.6/T1.7 按代码路径确认可复现后实施；未做真机/模拟器手测。

## 契约变化
- C3 已实现；另新增 `UiState.activeTurnStartMs: Long`（默认 0，running 上升沿为整轮开始，steer 不重置，下降沿归 0）。这不是新 wire 契约，只供 App UI。

## 需要主代理处理
- T8.1.4 的 UI 侧未完成：`ChatScreen.kt` 浮动胶囊现在仍读 `turnTimes[model.lastUserId]?.start`，应改读 `ui.activeTurnStartMs`；`Transcript.kt` 还无法显示前一段 “Continued for …” 标题。这两个文件不在 B 的可编辑范围内。
- 手测：T1.1 排队后重启 bridge；T1.2 bridge 挂起 initialize；T1.8 划掉 Activity 后通知仍更新；T1.9 3 张原图 + 长中文不触发 1009。
- T3.7 未加入可靠的 5000 帧耗时回归测试（单测耗时受机器影响大）；实现已按批 3 方向完成，建议主代理在真机/profile 构建里记录帧耗时基线。

## 验证
- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --console=plain --no-daemon`：BUILD SUCCESSFUL，20 个单测全部通过。

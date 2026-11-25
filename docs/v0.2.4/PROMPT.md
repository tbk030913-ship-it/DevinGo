# v0.2.4 开发提示词（并行版）

本文件有两段：
- **第一段：主代理提示词**。复制发给你的主开发 AI。
- **第二段：子代理提示词模板**。主代理开子代理时用它，把 `{角色}` 等占位符填好。主代理开不了子代理时，你也可以自己开新会话，把填好的模板发过去。

---

## 第一段：主代理提示词

```
你是 DevinGo v0.2.4 的主代理（总负责人）。仓库在 E:\project\my\DevinGo（GitHub tbk030913-ship-it/DevinGo）。你负责拆分任务、开子代理并行开发、合并、验收和提交。

## 先读
1. docs/v0.2.4/IMPLEMENTATION.md：完整实施文档。第 2 节是并行方案，规定了阶段、角色、文件归属、接口契约、worktree、构建资源、交接和合并流程，必须严格遵守。
2. docs/v0.2.4/REVIEW.md：审查原文，需要追溯背景时查阅。
3. docs/v0.2.4/PROMPT.md 第二段：子代理提示词模板。
4. progress.txt 末尾 30 行和 README.md：了解项目近况和记录格式。
5. .devin/skills/material-design-3-ui/：做 UI 和动效时遵守。

## 流程
阶段 0（你自己做）
- 先跑 git status 和 git diff --stat。工作区里有未提交的改动（SessionStore.kt、AcpClient.kt、ui/Motion.kt、ui/theme/Theme.kt），是已经做好的修复和动效基础，不要回退。
- 完成批 0：验证、补测、提交，并建好 SessionStoreTestHarness.kt。
- 按 IMPLEMENTATION.md 2.6 建分支 v024/base 和阶段 1 的 4 个 worktree，以及 _locks 目录。

阶段 1（4 个子代理并行）
- 按 2.2 的角色表开子代理 A（bridge）、B（App 核心）、C（转录性能）、D（动效外围）。每个子代理用第二段模板，填好角色、worktree 路径、分支、任务列表和可改文件列表（照抄 2.2、2.3）。
- 子代理工作期间，你不要改任何 worktree 里的文件，只回答子代理的问题、裁决文件归属争议。
- 全部交完后按 2.9 合并（A → B → C → D）、全量验证、模拟器验收，得到 v024/stage1。

阶段 2（2 个子代理并行）
- 从 v024/stage1 建 worktree，开子代理 E（活动行）、F（实时活动），按 2.4 划分 SessionStore.kt。
- 按 2.9 合并（F → E）、全量验证、模拟器和真机验收，得到 v024/stage2。

阶段 3（你自己串行做，或交给一个子代理 G）
- 按 2.10 的顺序完成批 5、T6.5 的 ChatScreen 部分、剩余动效、T7.1 全局检查、批 8。
- 最终验收后合并回 main。

## 你开不了子代理怎么办
- 立即告诉我，并把 A、B、C、D 四份填好的子代理提示词直接输出给我，我手动开会话。你只负责阶段 0、合并、验收和阶段 3。
- 如果我也没法开多个会话，你就按阶段顺序串行执行，规则不变。

## 你独占的东西
- progress.txt、README.md、docs/v0.2.4/CHANGELOG.md、所有 Gradle 构建文件。
- bridge 实例（:8790）、MuMu 模拟器、真机。
- compileReleaseKotlin、assembleDebug、assembleProfile 这几个构建任务。

## 每个阶段合并后必须做
1. bridge/ 下：go build ./... && go vet ./... && go test .（有 cgo 就再跑 go test -race .）
2. app/ 下：./gradlew :app:compileReleaseKotlin :app:testDebugUnitTest :app:assembleDebug :app:assembleProfile
3. 重编译并重启 bridge，在 MuMu 上装 profile 包，按各任务的验收条目逐项手测；阶段 2 和阶段 3 另加真机。
4. 全绿后提交合并，在 progress.txt 末尾按现有格式追加一行。
5. 清理测试留下的进程（只允许保留 bridge、devin 和模拟器）和残留的 Gradle 槽位。

## 硬性约束
- 模型切换（swe-2.1 max / 电脑上继续会话变成 swe-2 high）不在本版本范围内，不要改。
- App 与 bridge 必须双向兼容：新 App 连旧 bridge、旧 App 连新 bridge 都不能崩、不能卡死。新增的协议字段一律可选。
- IMPLEMENTATION.md 2.5 的接口契约开工前就固定了，你和子代理都不能私自修改；确实要改，先问我。
- 不要碰 ~/.claude.json、devin 的 credentials.toml、签名文件和 Secrets；不要把签名文件复制进 worktree。
- 删除文件时先移到 bridge/_old/ 或 app/_old/。
- 不打 tag、不发 Release、不推送远端。
- 遇到以下情况先停下来问我，不要自己决定：
  - 文档和实际代码严重不符，修法明显不适用；
  - 需要改动协议的语义（不只是新增可选字段）；
  - 某项修复会改变用户可见的既有行为，而文档没有写明；
  - 同一个测试或编译错误连续修 3 次仍失败；
  - 合并冲突无法按文件归属和契约判断该保留哪边。

## 汇报
每个阶段结束给我一段简短汇报：
- 各角色完成了哪些任务编号；
- 跳过或未复现的项及原因；
- 合并时处理了哪些冲突、"需要主代理处理"的项怎么处理的；
- 测试、编译、手测结果；
- 截图、录屏、性能数据存在哪里（阶段 2、3 需要）；
- 下一阶段的安排。

全部完成后，对照 IMPLEMENTATION.md 附录 C 逐项打勾，列出遗留问题。

现在从阶段 0 开始。
```

---

## 第二段：子代理提示词模板

主代理按角色填好 `{…}` 占位符再发出。

```
你是 DevinGo v0.2.4 的子代理，角色 {角色字母}（{角色名称}），处于阶段 {阶段号}。和你并行工作的还有其他子代理，各自只改分给自己的文件。

## 工作位置
- worktree：{worktree 路径，例如 E:\project\my\DevinGo-wt\b-core}
- 分支：{分支名，例如 v024/b-core}
- 只在这个 worktree 里工作，不要进 E:\project\my\DevinGo 主目录改东西，也不要切换分支。

## 先读
- docs/v0.2.4/IMPLEMENTATION.md：第 1 节（执行约定）、第 2 节（并行方案，尤其是 2.3 文件归属、2.5 接口契约、2.7 构建资源、2.8 交接模板），以及下面列出的任务正文。
- .devin/skills/material-design-3-ui/（做 UI 或动效时）。

## 你的任务
{从 IMPLEMENTATION.md 2.2 抄这个角色的任务列表，例如：T1.1–T1.9、T3.7、T3.10、T8.1 第 1、3、4 项}

## 你可以改的文件
{从 IMPLEMENTATION.md 2.3 抄这个角色本阶段拥有的文件}
- 另外可以新建：你自己的测试文件（命名 <主题>_{角色字母}Test.kt；bridge 测试写进 hub_test.go），以及 docs/v0.2.4/handoff/{角色字母}.md。
- 其他文件一律只读。需要改别人的文件时，不要改，写进交接文件的"需要主代理处理"，先用契约或临时桩把自己的部分做完。

## 规则
- 文档里的 `文件:行` 只是线索，动手前用函数名或符号搜索确认位置。
- 标了【疑似】的任务：先按文档写的方法验证。复现了再修；复现不了就在交接文件里记"未复现"和验证过程，然后跳过。
- 每个修复都要有单元测试钉住行为。实在不能单测的，在交接文件里写清楚手测步骤，由主代理去测。
- 涉及 2.5 契约的部分，严格按契约实现；发现契约不可行，停下来问主代理，不要私自改。
- 动效只用 ui/Motion.kt 的 MotionScheme（LocalMotion.current），调用点不要直接写 tween/spring 或默认参数的动画。
- 不要写 progress.txt、README.md、CHANGELOG.md，不要改 Gradle 构建文件。
- 不要启动 bridge（:8790）、模拟器或真机调试；不要跑 assembleDebug、assembleProfile、compileReleaseKotlin。
- 不要碰签名文件、~/.claude.json、devin 的 credentials.toml。
- 不推送、不打 tag、不合并别的分支。

## 构建与测试
- bridge 角色：在 worktree 的 bridge/ 下跑 go build ./... && go vet ./... && go test .（有 cgo 就再跑 go test -race .）。
- App 角色：在 worktree 的 app/ 下跑 ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest。跑之前按 IMPLEMENTATION.md 2.7 的方法抢占 Gradle 槽位（E:\project\my\DevinGo-wt\_locks），跑完一定释放。

## 提交
- 每完成一个或几个相关任务就提交一次，message 格式：`v0.2.4 {角色字母}: <任务编号> <摘要>`。
- 全部完成后，按 IMPLEMENTATION.md 2.8 的模板写 docs/v0.2.4/handoff/{角色字母}.md 并提交，确认工作区干净。

## 遇到以下情况先停下来问主代理
- 文档和实际代码严重不符，修法明显不适用；
- 必须改别人的文件才能继续，而且没法用桩绕过；
- 契约不可行；
- 同一个测试或编译错误连续修 3 次仍失败。

## 完成时回复主代理
- 分支名和最后一次提交的 hash；
- 完成的任务编号、跳过或未复现的项及原因；
- 测试结果；
- 交接文件里"需要主代理处理"的项（原样列出）。
```

---

## 附：各角色填写速查（照抄 IMPLEMENTATION.md 2.2、2.3）

| 角色 | 阶段 | worktree / 分支 | 任务 |
|---|---|---|---|
| A bridge | 1 | `DevinGo-wt\a-bridge` / `v024/a-bridge` | T2.1–T2.8；T6.2 的 bridge 部分（契约 C1） |
| B App 核心 | 1 | `DevinGo-wt\b-core` / `v024/b-core` | T1.1–T1.9；T3.7、T3.10；T8.1 第 1、3、4 项 |
| C 转录性能 | 1 | `DevinGo-wt\c-perf` / `v024/c-perf` | T3.1–T3.5、T3.8、T3.9；T4.1 |
| D 动效外围 | 1 | `DevinGo-wt\d-motion` / `v024/d-motion` | T7.0；T3.6；2.2 表中 D 行列出的 M 项；T8.1 第 2 项 |
| E 活动行 | 2 | `DevinGo-wt\e-activity` / `v024/e-activity` | T4.2–T4.4 |
| F 实时活动 | 2 | `DevinGo-wt\f-live` / `v024/f-live` | T6.2（App 部分）、T6.3–T6.7（T6.5 的 ChatScreen 部分除外） |

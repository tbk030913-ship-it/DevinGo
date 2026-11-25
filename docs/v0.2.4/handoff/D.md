# 角色 D 交接（阶段 1）
- 分支：v024/d-motion    最后提交：见下方"验证"（提交哈希以分支头为准）

## 完成

- **T7.0 减少动态效果**：`rememberSystemReducedMotion()`（Workbench.kt）用 ContentObserver 同时监听 `ANIMATOR_DURATION_SCALE` 与 `TRANSITION_ANIMATION_SCALE`，任一为 0 即 true，开发者选项改动**无需重启**即时生效；`Prefs.reduceMotion`（默认 false）+ `reduceMotionFlow` 实时镜像（沿用 host 的监听模式，跨 Prefs 实例同步）；设置页新增"外观"分组与"减少动态效果"开关；`DevinGoTheme` 用 `systemReduced || prefReduced` 构造 `MotionScheme`；reduced 下 fast/spatial/slow→snap、enter/exit→80/60ms 短淡变（iOS 语义，Motion.kt 顶部注释已同步改写）；`isReducedMotion()` 改读 `LocalMotion.current.reduced`，调用点零改动；无手动乘 animator scale（Compose 已乘过）。
  测试：`Motion_DTest`（5 个用例：弹簧参数、时长、reduced snap、reduced 短淡变、`reducedFromScales` 双开关逻辑——纯逻辑已抽为 `internal fun reducedFromScales`）。
- **T3.6 / M18 状态六边形**：新增共享 `rememberPulseAlpha(active)`（Workbench.kt）——Animatable 驱动，alpha 在 **draw 阶段**读取（Canvas draw lambda / drawBehind），脉冲不再触发逐帧重组；停止脉冲时以 `motion.fast()` 滑回不透明，不再跳变；reduced 下脉冲不起。`StatusHexagon` 与 `SubagentStatusDot`（ThreadSubagentGroupCard，原 rememberInfiniteTransition 实现已删）共用这一个脉冲实现。
- **M17 骨架 shimmer**：`Workbench.shimmer` 已删除；HomeScreen 骨架两块改 `steppedShimmer(highlight = Color.White)`；全项目骨架现在只有 steppedShimmer 一种扫光。rerere 的图片加载 shimmer（`ui/modifier/Shimmer.kt`，ZoomableAsyncImage 用于 Markdown 图片）语义不同（DstIn 混合揭示占位图、仅在加载期间运行），保留未统一，但已加 `!isReducedMotion()` 门控（T7.0 循环动画禁令）。
- **M5 权限/提问/密钥卡片**：进出改为新增 token `motion.bottomCardIn()/bottomCardOut()`（= `expandVertically(spatial, Bottom) + riseIn()`，退出对称 shrink+sink，MotionScheme 新增方法，C6 允许）——转录区随卡片高度增长平滑让位，不再首帧跳变、退出不再占位；连续请求（A→B 无 null 间隔）用 `AnimatedContent(targetState = 请求对象, swap())` 交叉替换。**实现说明**：targetState 用请求对象而非文档写的 `p.requestId`——对象含 CompletableDeferred 引用相等、每请求唯一，语义与 requestId 完全等价，且能让过渡两侧各自渲染各自的卡片（requestId 作 key 无法还原 outgoing 卡片对象）。`showDetails` 已按 `remember(p.requestId)`  keyed；详情展开由裸 `animateContentSize()` 改 `AnimatedVisibility(expandIn/collapseOut)`。
- **M20 按压反馈**：PermissionCard 选项行 / PendingUserInputCard 选项行 ripple 由近不可见的 `surfaceContainer` 改 `LocalIndication.current`（主题默认 ripple）；PermissionCard 选项行、FWC 胶囊分段、停止块、重连标签、↓ 按钮加 `pressScale`（0.96 fast）。**判断说明**：提问卡的选择行未加 pressScale——勾选反馈已由 checkbox/radio 状态承担；SessionList 会话行未加——全宽滑动删除行与 swipe 手势冲突，ripple 即正确反馈。
- **M7 DevinSheet closeSignal**：`DevinSheet` 新增可选参数 `closeSignal: Int = 0`——父级改变该值（如递增）即请求关闭，sheet 先 `hide()` 滑出再回调 `onDismiss`；首次组合不算信号，默认行为完全不变。内部三处 hide+onDismiss 复制粘贴合并为一个 `dismiss`。调用点改造（ChatScreen 约 536/573/693/713/732/736）属阶段 3。
- **M10 FWC 胶囊**：胶囊本体和各分段全部套 `AnimatedVisibility(fadeIn(enter)+expandHorizontally(spatial) / fadeOut(exit)+shrinkHorizontally(spatial))`——回合结束但 ↓ 还在时胶囊平滑缩出，按钮不再跳位；首次出现时内部分段初始即 visible 不重复播动画；detail 文案拆出独立 `AnimatedContent(swap())` 并定宽上限 180dp（与计时分离，长文案不会吃掉时钟），删掉嵌套的 `animateContentSize`（双时钟呼吸感消除）；status 段保留最后非空值防退出空壳；240ms easeOutCubic 自造曲线全部删除，分离动画/淡入统一 `spatial()/enter()`；reduced 分支全删（scheme 内部 snap）。t3code 原版用逐段测宽+剩余宽度分给 label 的复杂机制防呼吸，此处按 M10 文档指定的简版修法实现。
- **M16 FWC 数字**：排队数/子代理数改 `RollingNumber`（新增 `CapsuleCount` 助手，数字滚动、单位标签不动）；计时器与倒计时遵守"只 tnum 不滚动"。
- **M11 方向性转场（D 部分）**：AppShell Home↔Chat 按方向区分——push（进 Chat）新页右滑入 `slow() { it/4 }`+enter 淡入、旧页左移 `-it/10` 视差淡出；pop 完全镜像；会话切换仍按 boolean key 不重排。HomeScreen 设置页改同一套水平 push（原全高垂直滑入违反"内部页面不做全距滑动"）。ChatScreen 的 PredictiveBackHandler 属阶段 3。
- **M12 RevertSheet**：`selected` 退出期间保留最后非空值，容器不再空收起；进出顺手换 `expandIn()/collapseOut()` token。
- **M23 小项**：ChatSheets 勾选 `scaleIn()+fadeIn()` → `popIn()/popOut()`；MaterialMarkdown details chevron 默认 spring → `fast()`、正文裸 AnimatedVisibility → `expandIn()/collapseOut()`；chevron 全统一为**右指基形 + 0→90° + fast()**（PermissionCard 详情、SessionList 项目组头原 ChevronDown -90→0，视觉等价但路径不同，已连同 tween(200) 一并替换）；Home 列表 animateItem 三处（组头/会话行/更多行）统一为 `homeListItem(motion)`（enter/spatial/exit token）。
- **T8.1 第 2 项**：设置页"保持后台连接"副标题补"会增加耗电"。
- **T7.1 零散写法替换（D 全部归属文件）**：按文档 rg 模式全量清扫，含 `ui/diff/*`、`ui/terminal/*`、rerere richtext。替换点：PillButton 加载 swap、FWC 全部自造曲线、卡片进出、Home 搜索栏展开/状态页 crossfade/animateItem、SessionList chevron、ThreadSubagentGroupCard chevron tween(200)+animateColorAsState 无 spec（→enter()）+呼吸点、MaterialMarkdown 两处。**例外清单**（有注释说明理由，需主代理誊入 progress.txt）：① Workbench.kt `rememberPulseAlpha` 内 `tween(900)`——脉冲是规范循环动画；② rerere `ui/modifier/Shimmer.kt` Linear 1200ms——图片加载揭示动效，语义与骨架扫光不同（见 M17）；③ FWC `delay(500/1000)` 计时循环——非动画。
- **M2（D 归属文件部分）**：嵌套尺寸动画在 D 文件中仅存于 FWC（animateContentSize×AnimatedContent SizeTransform）与 PermissionCard 详情（animateContentSize 包条件块），均已随 M10/M5 消除；其余位置（WorkLog/Transcript/Composer）非 D 文件。

## 跳过 / 未复现

- **M22 TerminalSheet imePadding【疑似】**：无法静态定论，需模拟器实测，未改代码。分析：sheet 对 dialog window 设 `SOFT_INPUT_ADJUST_RESIZE` 且内容 Column 加 `imePadding()`。若 floating dialog 在该设备上真的 resize（material3 1.4 sheet 为 edge-to-edge，insets 直达内容），则 imeInsets 未被窗口 resize 消费、`imePadding` 会**重复叠加**（键盘上方多出一段空白）；若 floating window 忽略 resize（多数设备），则 imePadding 本就独自承担、无重复。**验证步骤**：MuMu 打开终端 sheet，点 canvas 弹出键盘，观察输入区上方是否多出空白。若有空白：删掉 `TerminalSheet.kt` 约 153 行 Column 的 `.imePadding()`；更彻底的正解是改 `SOFT_INPUT_ADJUST_NOTHING` + 保留 imePadding（单一机制、任何设备都正确），建议实测后二选一。
- **PendingUserInputCard 折叠 pill↔展开卡片**：目前瞬切。评估后未改：swap() 会对最高 55% 屏高的表单做尺寸动画，引发上方转录区逐帧重排，收益存疑；该切换是用户主动发起的低频操作，瞬切可辩护。如主代理认为应统一，建议用 `motion.slow()` 的 AnimatedContent 并实测帧耗时。

## 契约变化

- **C6 遵守**：MotionScheme 只增不减——新增 `bottomCardIn()/bottomCardOut()`（底部钉住卡片的专用进出，M5 三卡片共用）；新增常量 `REDUCED_ENTER_MS=80`/`REDUCED_EXIT_MS=60`。`DevinSheet.closeSignal` 按契约新增、默认行为不变。`isReducedMotion()` 签名不变。
- **新增共享 API**（非契约要求，但阶段 3 可直接用）：`rememberPulseAlpha(active): State<Float>`（Workbench.kt）——任何需要脉冲的元素在 draw 阶段读 alpha。
- M5 的 AnimatedContent targetState 用请求对象而非 requestId，语义等价（见"完成"M5 条）。

## 需要主代理处理

1. **M22 实测**（步骤见上"跳过/未复现"）。
2. **动效验收录屏**（7.3 验收，需模拟器 animation scale 5x/0）：重点条目——
   - **T7.0**：开发者选项动画缩放关→**不重启 App** 所有动画立即直达终态（页面转场/卡片进出/胶囊均 snap+极短淡变）；再开应用内"减少动态效果"开关（设置→外观），动画缩放正常时也应只剩短淡变；脉冲、扫光、数字滚动全部停止。
   - **M5**：连续触发两个权限请求（A 未答时 B 到达）观察交叉替换；卡片出现时转录区平滑让位。
   - **M10**：回合进行中上滑出 ↓，再停止回合——胶囊应平滑缩出、↓ 不跳位；换工具时胶囊宽度单次弹性变化、无双倍回弹。
   - **M11**：Home↔Chat 往返，方向感应明确（右进左退）。
   - **M16**：排队数增减时数字滚动。
   - **M12**：RevertSheet 选中步骤后取消选中，容器应收起时仍带内容。
   - **M7**：阶段 3 改造调用点后验证 sheet 不再闪消。
   - **M18/T3.6**：回合开始→六边形呼吸、回合结束→alpha 滑回不透明不跳变。
3. **T7.1 例外清单誊入 progress.txt**（见上）。
4. **M20 全局面**：发送钮（Composer）、MetaAction（Transcript/WorkLog）非 D 文件，阶段 3 按同一模式补 pressScale。
5. 无新增依赖、无 Gradle 改动、无签名文件接触。

## 验证

- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest`——BUILD SUCCESSFUL（共跑 3 轮，含中途纠错）。
- `Motion_DTest`：5 tests, 0 failures（`TEST-com.devingo.app.Motion_DTest.xml`）。
- 其余既有测试（SessionStoreBaseline/TranscriptModel/AppUpdate）同轮全绿。
- 纯 UI/动效无法单测，手测步骤已全部列入上方"需要主代理处理"第 2 条。

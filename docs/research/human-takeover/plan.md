# 人接管：实施方案（定稿 27）

2026-10-30。设计已定稿：Figma 定稿页「27 · 人接管」，候选页「候选 · 人接管（已定稿 1-1 + 2-1 + 3-3）」，规范 `docs/DESIGN_SYSTEM.md` 8.1「人接管 · 你一碰屏幕就停手」、8.5、8.12、9.5。本文只写怎么实现，等 review 通过再改代码。

一句话：Agent 在别的 App 里操作（边缘光晕亮着）时你一碰屏幕，Movo 就停手；动了 App 里的东西，要你点「继续」交回；只拉下通知栏看一眼、收起后还在原来的页面，就自动接着做。交回时（含手动暂停后继续）先看屏幕，不执行暂停前想好的那一步。

## 1. 真机探针结论（10-29）

设备：Dora 小米 256b30f0（24122RKC7C，Android 15，HyperOS OS2.0.206.0）。原始证据在 `.docs/takeover-probe/`（不入库），探针代码已删。

探针是一个 1×1 的 `TYPE_ACCESSIBILITY_OVERLAY` 窗口，带 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_WATCH_OUTSIDE_TOUCH`。

| 现象 | 结果 |
|---|---|
| 在别的 App 里点、滑，拉下通知栏、在通知栏上点 | 每次按下都会收到一条 `ACTION_OUTSIDE`。raw 坐标恒为 0,0，只知道「有人按了」，不知道按在哪 |
| Agent 自己注入的手势（无障碍 `dispatchGesture`） | 也会收到。全部落在 `AgentTouchInjection.active` 区间内（start 后 3–15ms 到），`toolType=0`、`flags=0x800`（`FLAG_IS_ACCESSIBILITY_EVENT`）。19/19 判对 |
| 模拟人手（`adb shell input tap/swipe`、Dora 控制台） | `toolType=1`、`flags=0`，不在注入区间内。21/21 判对 |
| `deviceId` | 恒为 -1，不能用来区分 |
| 点 Movo 自己的悬浮球 | 探针收不到。`ACTION_OUTSIDE` 只发给被按窗口**之上**的窗口，悬浮球在探针之上 |
| 真手指 | 没验证。`sendevent` 没权限（SELinux），云真机只能模拟输入；做完后要在用户手机上实测 |

Dora 上的坑：`com.bytest.uispy` 占着 UiAutomation 时，Movo 无障碍开了也不绑定，要先 kill 掉它。

**10-30 实现后真机验收的新发现**（小米 24129PN74C，d474e7cc，Android 16，证据 `.docs/takeover-device/`）：Agent 用无障碍**节点点击**（`ACTION_CLICK`，`ui_tap` 的首选方式）时，HyperOS 会先模拟一次按下（system_server 打出 `onPointerDownOutsideFocusLocked`，随后目标 App 才处理这次点击），不带无障碍标志，也不在手势注入期间，于是被认成人手，每次 `ui_tap` 后 70–130ms 停手（3 次任务里 11 次）。另一个放大因素：节点操作是在 Movo 主线程上同步做的，这期间 `ACTION_OUTSIDE` 排队，收到时操作已结束（例：按下 12:33:58.802，Movo 收到 .888）。原探针只测了手势，没覆盖节点操作。

## 2. 现状（代码核实）

- 暂停：`AgentRunController.pause()` 只设标志。工作线程在下一个检查点 `throwIfCancelled()` 处阻塞，检查点有 3 个：`AgentLoop.run` 每轮开头、模型返回之后、`executeTool` 开头。
- 继续：`resume()` 唤醒线程，从挂起点接着跑。模型在暂停前（或暂停期间还在请求中）决定的工具调用会**原样执行**。按 index 点击会核对节点身份；按坐标点击（`UiScreen.coordinateError`）只在方向、尺寸或前台窗口 / 应用变了时才判过期，同一页里滑动过也照样点下去。
- 打字补充：`setBubbleInputMode(focusable = true)` 自动暂停（`pausedForTyping`），发送或取消后自动继续。
- 暂停事件：`AgentEvent.RunPaused / RunResumed`，没有原因字段。悬浮球、展开卡、App 执行卡都按 `AgentOverlayPhase.PAUSED` 显示。
- 语音口令（`VoiceTurnCoordinator.commit`）：有「取消任务」等，**没有「暂停」「继续」**。规范 8.5 和 Figma 展开卡语音提示「继续说，或说「暂停」「取消任务」」早写了「暂停」，代码一直没有。
- 拉下系统界面：`AgentAccessibilityService.systemSurfaceOpen`（定稿 26 的 `SystemSurfacePolicy`）已在真机验证过，悬浮层据此藏起。

## 3. 方案

### 3.1 认出是你碰的：`HumanTouchWatcher`

新文件 `agent/overlay/HumanTouchWatcher.kt`（main 源集，只有手机 flavor 会挂）。

- **窗口**：1×1、透明，放在左上角（落在状态栏里）。类型 `TYPE_ACCESSIBILITY_OVERLAY`，flags 为 `NOT_FOCUSABLE | NOT_TOUCH_MODAL | WATCH_OUTSIDE_TOUCH | LAYOUT_IN_SCREEN`。用和悬浮球同一个无障碍 context 的 `WindowManager` 添加。不受 `SystemSurfacePolicy` 的藏起影响：它本来就看不见，而且 `NOT_TOUCHABLE` 后可能收不到 `ACTION_OUTSIDE`。
- **何时挂上**：「armed」= 边缘光晕在显示（`showGlow` 之后、退场之前）、`phase == RUNNING`、Movo 自己的界面不在前台、没在打字补充。不满足就移除窗口，不常驻，避免没任务时也收事件。
- **层级**：`ACTION_OUTSIDE` 只发给被按窗口之上的窗口，所以 watcher 要在 Movo 自己的浮窗之下。实现：watcher 跟悬浮层一起建，在 `showOverlay` 新建悬浮层时先于光晕、悬浮球添加，随悬浮层撤掉（`removeAmbientWindows`、重建、服务销毁）；悬浮球只在这一处添加，展开卡、补充输入框、审批卡、移除区都更晚加，都在它之上。没有 arm 时收到的按下直接忽略。
- **排除 Movo 自己的窗口**：靠上面的层级保证，按在它们上面时系统本来就不发（10-29 探针 P7）。原计划的 `downTime` 认领兜底没有做，真机用例 D6 验证；不通过再加。
- **排除 Agent 自己的**（10-30 真机后修订）：`AgentTouchInjection` 记三种 Agent 操作——无障碍手势、Root `input`、无障碍节点操作（点击、长按、滚动、聚焦、写字、输入法回车、系统返回等，`performNodeAction` / `runNodeActionOnMainSync` / `writeText`）。判定按按下事件**自己的时刻**（`MotionEvent.eventTime`），不按收到的时刻：
  - 带 `0x800`（无障碍注入标志）的一律是 Agent；
  - 不带标志的，落在 Root `input` 或节点操作期间、或结束后 250ms 内，算 Agent（HyperOS 点击时模拟的按下就是这种）；
  - 手势注入期间不带标志的，是人手打断了注入，算你碰的；
  - 代价：Root 注入、节点操作期间及之后 250ms 内的人手会漏判。这一小段之后再碰就会停手。
- 判为你碰的 → 调 `AgentRuntimeService.onHumanTouch()`。

### 3.2 停手 = 暂停 + 原因

- `AgentRuntimeService` 新增 `PauseReason { MANUAL, TYPING, TOUCH, SHADE }`，记在 `AgentOverlayState.pauseReason`。
- `onHumanTouch()`：只在 `RUNNING` 时生效。
  1. 走 `requestPause(reason = TOUCH)`，并记下停手时刻和停手时的前台快照（包名 + 无障碍窗口 id）。
  2. 1 秒内 `systemSurfaceOpen` 变成 true，就改记为 `SHADE`。
  3. 停手后 250ms 内没变成 `SHADE` 才弹球旁提示（避免拉通知栏时提示闪一下，球那时已藏起）。
- 事件：`RunPaused` 加 `reason`，`RunResumed` 加 `lookFirst` 与 `takeoverMs`。wire 序列化跟着加字段，旧值默认 `MANUAL / false / null`。
- 表现（规范 8.1）：
  - 悬浮球 ‖、光晕 40%，沿用暂停。
  - 展开卡右上 `reason in (TOUCH, SHADE)` 时写「已停手」，否则「已暂停」，同一格交叉淡化。
  - 最近 3 步末尾加「你在操作」行。
  - 常驻通知见 3.5。

### 3.3 只看通知栏：自动继续

- 停在 `SHADE` 时，`systemSurfaceOpen` 变回 false 后等 300ms（让窗口稳定），然后检查两件事：
  - 前台包名和窗口 id 跟停手快照一致；
  - 这 300ms 里没有新的你碰的事件。系统界面开着时收到的按下都算在系统界面上，不计入。
- 两项都满足 → `requestResume(lookFirst = false)`，接着做原来那一步，不插「你在操作」。
- 任一不满足（点了通知去了别的 App、收起后又碰了 App）→ 改记为 `TOUCH`，此时才插「你在操作」行、弹提示，等你点继续。
- 前台快照用 `rootInActiveWindow` 的 `windowId` + `packageName`。HyperOS 收起通知栏后，这个 id 是否不变要真机确认（测试用例 D4）；如果会变，退到「包名 + 最近一次 `TYPE_WINDOW_STATE_CHANGED` 的 className」。

### 3.4 交回先看屏幕（运行时）

- `AgentRunController.resume(lookFirst: Boolean, note: ResumeNote?)`：
  - `lookFirst = true` 时设 `decisionStale = true`；每次发起模型请求前（`run` 循环开头）清掉。
  - 同时把 `SteeringItem.Resumed(note)` 放到补充队列**最前面**，下一轮开头随补充一起进历史。
- `AgentLoop.executeTool` 开头检查 `decisionStale`：为 true 时这次调用不执行。
  - 不发 `ToolStarted`，界面不出现失败步骤。
  - 历史里补一条 tool result：`{"ok":false,"code":"NOT_EXECUTED_AFTER_PAUSE","message":"没有执行：任务暂停期间用户可能操作过手机，这一步作废。"}`。协议要求每个 tool_call 都有结果。
  - 运行日志记原始调用。
  - 同一批里剩下的调用一样作废。模型在暂停期间才返回的决定（请求发出时屏幕还是旧的），也会因为 `decisionStale` 没清而作废。
- 给模型的话**不另加一条用户消息**：编辑、重新生成按「历史里第几条用户消息」对应界面上的用户消息（`AgentConversationRevisionReducer`），多一条会错位。放法：
  - 本批还有没执行的调用：写在第一条作废结果的 `message` 里；
  - 本批都执行完才交回（停在两轮之间）：下一次请求前附在最后一条工具结果上（JSON 加字段 `after_pause`，不是 JSON 就追加一段）。这条结果还没发给模型，不改模型看过的东西；暂停前的截图观察一起丢掉。最后一条不是工具结果（还没看过屏幕）时不说。
  - 文案：停手「用户刚才操作过手机约 N 秒，屏幕可能变了：先看当前屏幕再决定下一步；用户改过的按用户的来，不要改回去。」；手动暂停且这一轮在操作屏幕（有光晕）「任务暂停了约 N 秒，期间用户可能操作过手机：……」；没在操作屏幕「任务暂停了约 N 秒：按当前情况重新决定下一步。」
- 不先看屏幕（`lookFirst = false`）的只有两种：打字补充引起的暂停（发送或取消后照旧自动继续），以及 3.3 的自动继续。

### 3.5 界面

| 位置 | 改动 | 文件 |
|---|---|---|
| 球旁提示 `Overlay/OrbHint` | 单独一个 `NOT_TOUCHABLE` 无障碍窗口，按展开卡同一套规则摆在球朝屏幕中心一侧、距球 8、与球垂直居中。从球心长出 / 缩回球里 `standard`，停留 2 秒。拉下系统界面时跟着藏，球拖动时直接收起 | `PhoneRunSurfaceRenderer.kt`、`AgentRuntimeService.kt`、`AgentOverlayContent.kt` |
| 展开卡 | 右上「已停手」；最近 3 步末尾「你在操作」（`icon/hand`，当前行主色），交回后「你操作了 N 秒」（已完成行次要色） | `AgentOverlayContent.kt`、`AgentOverlayState.kt` |
| App 执行卡 | 时间线插同一行，样式同 `Work/Step`，图标换 hand，不计步数、不可点开。存成 `SystemNoticeMessageUi(code = Takeover)`：`running` 时是「你在操作」，`detail` 存操作了多少毫秒；沿用通知行的落库，不改数据库。停手时任务被结束，按 App 记的开始时刻补上时长 | `AgentChatUiState.kt`、`AgentAppState.kt`、`AgentChatBody.kt`、`ChatMessageItem.kt`、新文件 `TakeoverStep.kt` |
| 作废的调用 | 投影时跳过 `NOT_EXECUTED_AFTER_PAUSE` 的结果，重载后也不出现 | `AgentRunMessageProjector.kt` |
| `icon/hand` | Lucide `hand`，加进 `MovoIcons` | `MovoIcons.kt` |
| 常驻通知 | `Mode.TAKEN_OVER`：标题「已停手，你来操作」，正文「点悬浮球里的「继续」交回」；`SHADE` 时正文「收起后还在原来的页面，就接着做」；按钮仍「结束任务」 | `AgentExecutionService.kt`、`execution_service.xml` ×3 |
| 文案 | 简体、繁体、英文三套 | `strings_movo.xml`、`execution_service.xml` |

App 内输入框上方的「任务已暂停」提示条不改。打开 Movo 时 watcher 已撤，停手状态照常按暂停显示，点 ▶ 就是交回（`lookFirst = true`）。

### 3.6 语音口令

`VoiceTurnCoordinator` 新增 `taskPaused: () -> Boolean`，口令 Action 加两个：

- 「继续」「继续吧」「接着做」：任务处于暂停或停手时 → `Action.ResumeTask`，等同点「继续」（`lookFirst = true`）。其他时候照常当一句话发出。
- 「暂停」「暂停一下」：任务在执行时 → `Action.PauseTask`。其他时候照常当一句话发出（比如没任务时说「暂停」可能是想停音乐）。这条是规范 8.5 早写了、代码没做的，这次顺带补上。

`VoiceConversationController` 把两个 Action 接到 `host.resumeTask()` / `host.pauseTask()`。暂停时说别的照旧算补充，不恢复（规范 8.4）。

### 3.7 运行日志

只记原始事件，不额外截屏：

- `takeover_start trigger=touch|shade`
- `takeover_shade_to_touch`
- `takeover_end ms=… how=button|voice|app|auto_shade`
- 每条作废调用：`tool_voided name=… args=…`，原样记录

`RunLog.pause/resume` 加原因字段。

## 4. 测试

单测（JVM）：

- `HumanTouchWatcher` 判定：无障碍注入区间内带 / 不带 `0x800`、Root 注入、区间外、Movo 窗口认领同一 `downTime`、未 arm。
- 停手状态机：TOUCH；SHADE → 收起同页自动继续；SHADE → 点通知换 App 转 TOUCH；SHADE → 收起后 300ms 内碰 App 转 TOUCH；打字补充期间不触发。
- `AgentRunController` + `AgentLoop`（假 provider）：
  - 暂停在模型请求中、继续后整批调用作废，下一轮历史里有 resume 消息；
  - `lookFirst = false` 照常执行；
  - 一批 3 个调用、第 1 个执行中暂停，后 2 个作废。
- `VoiceTurnCoordinator`：「继续」「暂停」在各状态下的 Action。
- wire 往返、通知文案、投影（停手行显示、手动暂停行不显示、作废调用不显示、重载一致）。
- 全量单测 0 失败。

真机（Dora 小米 Android 14+，独占、续借；跑前 kill uispy；验动效时动画缩放改 1，测完改回）：

| # | 用例 | 预期 |
|---|---|---|
| D1 | 任务在美团 / 设置里点按中，`input tap` 点一下 App | 立即停手：球 ‖、光晕 40%、球旁提示 2 秒；展开卡「已停手」+「你在操作」；通知标题「已停手，你来操作」 |
| D2 | D1 后点展开卡「继续」 | 不执行旧那一步，下一步是看屏幕；步骤留「你操作了 N 秒」；App 里执行卡同样一行 |
| D3 | D1 后说「继续」 | 同 D2 |
| D4 | 下拉通知栏，停留 3 秒，上滑收起 | 停手、悬浮层全藏、不弹提示；收起后自动继续，原那一步照做，无「你在操作」 |
| D5 | 下拉通知栏，点一条通知进别的 App | 不自动继续，插「你在操作」，等你点继续 |
| D6 | 点 / 拖悬浮球、展开卡按钮、审批卡 | 不触发停手 |
| D7 | 打字补充：打开输入框、打字、发送 | 照旧暂停 → 自动继续，不触发停手 |
| D8 | Agent 连续点按、滑动 20 次 | 0 次误判停手 |
| D9 | 手动暂停 → 期间在 App 里滑动 → 继续 | 旧那一步作废，先看屏幕 |
| D10 | 打开 Movo App 时（watcher 已撤）点 ▶ | 交回，先看屏幕 |
| D11 | 停手后说「暂停」/ 执行中说「暂停」 | 前者算补充，后者暂停 |

真手指：装到用户手机上实测 D1、D4、D6、D8，以及误触的感受。

## 5. 风险与取舍

- **真手指未验证**：判定依赖 `flags` 里的 `0x800`。真手指没有这个标志，理论上和 `adb input` 一样，但需要实测。
- **误触**：一碰就停是定稿的取舍。交回只要一下（点继续或说继续），并有提示说明发生了什么。
- **Root `input` 注入区间内的人手会漏判**：Root 很少用，区间通常不到 1 秒，接受。
- **打字补充期间不检测**：分不清是在打字还是在点 App。发送或取消后照旧自动继续（定稿固定方案 4）。
- **同页判断**依赖无障碍窗口 id，HyperOS 上要真机确认（D4），不行就退到 className。
- **每次交回多一轮看屏幕**：每次手动继续或停手后交回，都要多一次模型请求（约几秒）。这是用正确性换时间，定稿已认可。

## 6. 提交

10-30 用户同意本方案（含顺带补上口令「暂停」）。能力卡、定稿 26 两组改动已先提交成 #41、#42；本次在分支 `feat/human-takeover` 上做，从 `fix/review-1028`（#42）切出，等 #41、#42 合入后 rebase 到 main。

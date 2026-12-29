# AudioEnhancer 架构规范与演进契约 (Architecture Contract)

本文档定义 AudioEnhancer（`com.excent.audioenhancer`）的长期模块边界、状态机设计准则、历史事故反模式清单与渐进重构规约。
本规范与根目录 `AGENTS.md`、`CLAUDE.md` 以及自动化字节码门禁 `tests/arch_checks.py`（已接入 `tests/run.py`）共同构成强制约束：**任何违反本契约的改动均无法通过测试门禁。**

---

## 1. 背景：为什么需要硬性架构门禁（1.6.5–1.6.10 复盘）

在 1.6.5 至 1.6.10 的多轮迭代中，尽管自动化检查从 2,717 项增长到 4,915 项，仍然反复出现“修复一个边界 Bug、下一轮复查又暴露 3～5 个新边界 Bug”的循环。根本原因归纳为四类架构反模式：

| 反模式 | 历史真实案例 | 导致的典型故障 | 强制替代方案 |
| :--- | :--- | :--- | :--- |
| **在上帝类上继续堆布尔标志与分支** | `UsbAudioDeviceController` 膨胀至 2,398 行 / 40+ 可变字段；`UsbExclusiveOutput` 叠加 `pendingPlay`、`verifyDrain`、`requireBoundary`、`alias` 等标志 | 修插拔误伤音量租约或排空屏障；线程交错时状态组合爆炸 | **棘轮锁死遗留大类体积与可变字段数**；新增状态必须拆入独立、单一所有权的小状态机（≤500 行、≤10 个可变实例字段） |
| **边沿触发（Edge-Triggered）的跨模块回调乒乓** | `QualityPlugin` 通过 `previouslySystem`、`externalChange`、`wasDolby` 在 USB ↔ SE ↔ `StreamSelection` ↔ `Menu` 间链式回调 | 拔出广播、SE 通知、切歌、用户点击的到达顺序稍有变化就进入未覆盖分支 | **电平触发（Level-Triggered）单向派生**：收集各域不可变 `Facts`，由纯函数 `Reducer` 计算 `EffectivePolicy`，输出与事件到达顺序无关 |
| **靠启发式特征猜测资源/缓冲区归属** | 用 DAC 产品名匹配新旧端口、用路由查询次数清理隔离名单、用 `ByteBuffer.equals` 内容相等判断续写 | 同名双 DAC 误放行、Android 8–12L 相同静音帧误判同源导致漏音、`duplicate()` 无法恢复 | **票据（Ticket）+ 世代（Generation）+ 真实平台/原生回执（Receipt）**：绝不用内容相等、名称或固定睡眠超时放行受保护资源 |
| **多模块直接争抢同一宿主 UI 槽位或计时器** | `PlayerBadgeBinder`、`SingPipelineHooks`、`SingBadgeSlot`、`MenuIntegration`、`LyricsControls` 各自改写徽标显隐与播控淡出计时 | 唱歌辉光未结束切页再返回时音质徽标提前漏出，或关菜单误恢复唱歌期间的自动隐藏 | **唯一槽位仲裁器（Arbitrator）+ 租约集合（`Set<HoldToken>`）**：单一优先级栈决定显示内容，集合非空即保持 Hold |

---

## 2. 目标分包拓扑与单向依赖矩阵

原有的扁平包 `src/com/excent/audioenhancer/`（72 个遗留文件）**已冻结为遗留迁移区，严禁直接新增任何顶层源文件**。
所有新提取或新开发的类必须放入以下 7 个职责子包（R8 发布构建开启 `-allowaccessmodification -repackageclasses 'c'`，子包划分在最终 DEX 中**零体积与性能开销**）：

```text
src/com/excent/audioenhancer/
├── core/         # 基础纯值对象、通用小工具、无副作用数据结构（零业务域依赖、零反射、零 Android UI）
├── host/         # 宿主防腐层 (Anti-Corruption Layer)：唯一允许新增 Apple Music / ExoPlayer 混淆反射与 Hook 适配的包
├── coordinator/  # 顶层跨模块协调：不可变 Facts 快照与纯函数 PolicyReducer（电平触发、无锁、无 I/O）
├── usb/          # USB 音频域（进一步按状态所有权细分为 attachment / route / session / volume / model）
├── selection/    # 音质选轨域（选轨纯状态机 model 与宿主重载执行器）
├── sing/         # 人声分离域（DSP/推理引擎、音频管线代理、模型目录管理）
└── ui/           # 界面与宿主控件仲裁域（如 ui/chrome 徽标与歌词播控唯一仲裁器、菜单、设置页）
```

### 2.1 编译后字节码（`.class` 常量池）依赖矩阵

`tests/arch_checks.py` 直接解析编译产出的 `.class` 常量池引用（彻底封堵 Kotlin `internal` 跨子包裸调或全限定名绕过）：

| 调用方子包 \ 被引用目标 | `core` | `host` | `usb` | `selection` | `sing` | `ui` | `coordinator` |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **`core`** | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ |
| **`host`** | ✅ | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| **`usb`** | ✅ | ✅（仅契约） | ✅ | ❌ | ❌ | ❌ | ❌ |
| **`selection`** | ✅ | ✅（仅契约） | ❌ | ✅ | ❌ | ❌ | ❌ |
| **`sing`** | ✅ | ✅（仅契约） | ❌ | ❌ | ✅ | ❌ | ❌ |
| **`ui`** | ✅ | ✅（仅契约） | ❌ | ❌ | ❌ | ✅ | ❌ |
| **`coordinator`** | ✅ | ❌ | ✅（仅只读快照/契约） | ✅（仅只读快照/契约） | ✅（仅只读快照/契约） | ✅（仅只读快照/契约） | ✅ |

> **迁移期说明**：遗留根包类（`com.excent.audioenhancer.QualityPlugin` 等）在渐进拆解期间允许调用新子包中的组件，但**新子包中的纯模型/仲裁器严禁反向依赖遗留根包中的上帝类**（仅允许引用已声明为稳定值类型的枚举/配置，如 `Mode`、`Settings`）。

---

## 3. 纯状态机与副作用剥离铁律

凡满足以下任一条件的类，均被字节码门禁识别为 **纯状态机 / 纯策略类（Pure Domain Class）**：
1. 位于 `com.excent.audioenhancer.coordinator.**` 或 `com.excent.audioenhancer.**.model.**`；
2. 类名以 `StateMachine`、`Reducer`、`Arbitrator`、`Policy` 结尾（遗留白名单除外）。

**纯状态机类的字节码常量池严禁出现以下任何引用**：
- Android 视图与弹窗：`android.view.*`、`android.widget.*`（如 `View`、`Toast`）
- Android 音频与硬件：`android.media.AudioTrack`、`android.media.AudioManager`、`android.hardware.usb.*`
- 异步线程与计时器：`android.os.Handler`、`android.os.Looper`、`java.lang.Thread`、`java.util.concurrent.Executor*`
- 反射：`java.lang.reflect.*`、`Class.forName`

**正确写法**：将外部时间（`nowMs` / `nowNs`）和外部观察到的事实作为方法参数传入纯状态机，由状态机返回**不可变决策结果（Decision / NextState + Effect 枚举）**，再由外层薄壳 Adapter 执行实际的 `Handler.postDelayed`、`AudioTrack` 或 `View` 操作。

---

### 3.1 一次切歌的决策与执行

从 `coordinator/PluginPolicyReducer.plan` 查看 AE 对当前播放的决定。它接收曲目、路由能力、分离或过渡状态以及预加载是否过期，返回空间音频和 USB 策略与一个纠正动作。每次提交只选择一个动作，后续回执可能产生下一轮决定。

| 当前事实，按优先级排列 | 动作 | 执行与确认 |
| --- | --- | --- |
| 已有切换或已观察到歌曲过渡 | NONE | 等对应回执。过渡结束后重新计算 |
| 正在分离，当前音轨需要切成立体声 | SING | Sing 管理每首歌的尝试次数，选轨模块核对会话和版本后申请切换 |
| 活动窗口沿用过期的预加载策略 | PRELOAD | 重新检查窗口、用户选择和纠正次数 |
| 实际音轨与 USB 输出策略冲突 | USB | 复核设备策略版本、曲目、窗口及已有请求 |
| 其余情况 | NONE | 只发布当前结果 |

`PlaybackSession.commitLocked` 在提交时记录 SE 命令号、失败事实和当前窗口状态，并按顺序入队。`core/OrderedPublisher` 在锁外逐条通知，重入时追加到队尾。订阅解除后跳过尚未开始的回调。菜单只消费当前绑定的快照。发布版本用于判断观察是否过期，已发出的重载仍由原有会话、队列项、请求令牌和宿主回执确认。

开麦与宿主过渡使用 `SingFadeGateStateMachine`。模型准备就绪后，开麦先短暂占用准入，再申请立体声。可控的新计划只有在优先开关开启且归属明确时才尝试拒绝。宿主启动方法执行期间拦住新开麦，实际混音开始会使未完成的开麦失效。拖动和跳歌只复核结束事实。AE 不能通过资格查询保证外部插件撤销预定位或跳过混音。

定位问题时可分别重放 `StreamSelectionChecks` 的预加载、过渡和 USB 交错场景，`SingChecks` 的宿主过渡场景，以及 `ArchitectureInvariantChecks` 的会话通知与准入序列。真机验收需比较下一首起点、实际分离输出、歌词正文和设备交接。USB 关闭屏障、音量安全及逐帧处理仍由各自资源所有者执行。

## 4. 棘轮机制（Ratchet）：如何修改遗留大类中的 Bug

`tests/arch_baseline.json` 记录了 `v1.6.10` 所有超标遗留文件的 **行数上限**、**可变实例字段数上限**、**可变静态字段数上限** 与 **反射调用点上限**，并与 Git `HEAD` 进行单调性校验：

1. **严禁调高基线**：`tests/arch_checks.py` 会比对 `HEAD:tests/arch_baseline.json`。任何调高上限数值或向遗留豁免列表新增条目的行为都会直接导致门禁失败。
2. **修复遗留类 Bug 的标准外科手术流程**：
   - 第一步：定位 Bug 所在的状态耦合点（例如端口匹配、排空屏障、徽标显隐或超时恢复）；
   - 第二步：在对应子包（如 `usb/model/`、`ui/chrome/`、`coordinator/`）新建一个 **<300 行、零副作用的纯状态机/仲裁器类**；
   - 第三步：使用 `tests/InvariantFuzzRunner.java` 为该纯状态机编写 **≥2,000 组随机动作序列的不变量模糊测试**（验证安全性、无死锁活性、事件乱序一致性）；
   - 第四步：将遗留大类中的内联分支与零散布尔字段替换为对该子组件的委托，使遗留大类的行数和可变字段数**净减少**；
   - 第五步：运行 `python tests/arch_checks.py --tighten` 自动收紧棘轮水位线，永久锁住瘦身成果。

---

## 5. 状态机不变量测试（Invariant Fuzzing）标准

针对任何有状态的路由、交接、音量、选轨或 UI 仲裁逻辑，**仅编写 1～2 条固定顺序的回归用例是不够的**，必须建立基于随机种子（Seeded PRNG）的动作序列不变量测试：

- **安全性不变量（Safety）**：例如“任何曾绑定独占保护的会话，在未收到真实 `Released` / `Drained` 回执前，非目标路由写入字节数恒等于 `0`”；“排空期间软件增益满足 `gain(t+1) <= gain(t)`”。
- **活性/无死锁不变量（Liveness）**：在任意随机乱序动作序列结束后，若输入收敛到“设备已拔出 + 宿主重建新轨 / 用户主动恢复”，系统必须在有限步内到达稳定可播放态，不得永久滞留在 `QUIESCING` 或阻塞态。
- **幂等与顺序无关性（Order-Independence）**：对于纯策略派生器（`Reducer` / `Arbitrator`），同一组最终事实快照无论以何种事件顺序先后送达，最终派生的策略与 UI 状态必须 100% 相同。

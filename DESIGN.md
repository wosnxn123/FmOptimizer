# FmOptimizer 设计方案 v1.0（与实现对齐）

> 纯净优化：不清理实体、不修改红石时序、不降低刷怪上限，只做调度、读取、限速与安全卸载。
> 目标平台：Folia / Paper 26.1+（实测 Folia 26.2 与 Paper 26.2），编译目标 Java 21。

## 1. 定位

| 项 | 决定 |
| --- | --- |
| 形态 | 单插件，无依赖，一个 jar |
| 平台 | Folia 原生线程模型；Paper 经同名回退调度器（主线程执行）运行同一份代码 |
| 优化边界 | 只做不影响机制语义的优化：只读监控、安全卸载、预生成、视距 / 模拟距离、任务降频 |
| 实体策略 | 默认零移除；合并模块默认关闭且受红线门控 |
| 配置 | 单文件 `plugins/FmOptimizer/config.yml`，`/fmopt reload` 全热重载 |
| 命令 | 仅一条 `/fmopt`，权限分层 |
| 许可 | GPL-3.0 |

本插件由一个单平台优化插件重写而来。重写目标不是加功能，而是把全部任务搬进 Folia 调度器并补齐安全护栏：卸载有延迟与保护清单、预生成有限速、监控有限速、危险配置有钳制、实体移除有门控。

## 2. 红线原则

硬红线为不可协商的设计约束，由 `safety/SafetyGuard.java` 以文档式标记类固化（无开关可关闭）：

1. **不清理实体**——由 `safety.forbid-entity-removal` 门控（默认 `true`）。门控开启时，即使 `item-merge` / `xp-merge` 被开启，也会在启动时被强制禁用并输出告警日志；
2. **不降低刷怪上限 / 收紧 despawn**——本插件不写入任何 spawn 配置；
3. **不修改红石 / 漏斗 / 活塞时序**——不监听 `BlockRedstoneEvent` / `Piston*`，不触碰 `redstone-implementation`、`ticks-per.hopper-*` 等；
4. **不破坏区块加载器 / 刷怪塔**——卸载前检查强制加载与玩家距离，预生成永远跳过强制加载区块；
5. **不修改村民 / 农场机制**——不触碰 `randomTickSpeed`、村民 tick 频率、铁傀儡生成条件等。

监控模块「只采样、只告警、绝不清理」；唯一会移除实体的代码路径（合并模块）默认关闭，且必须显式解锁门控才能生效。

## 3. 功能总览

```
                        ┌────────────────────────────┐
                        │      只读监控（默认开）      │
                        │  TPS / 实体数 / 掉落物采样   │
                        │  告警限速 + 可选管理员广播   │
                        └──────────────┬─────────────┘
                                       │ 低 TPS
                                       ▼
                        ┌────────────────────────────┐
                        │     任务动态降频（默认开）   │
                        │  ≥18 不降 / 16~18 ×2 / <16 ×4 │
                        │  只影响本插件任务周期        │
                        └──────────────┬─────────────┘
                                       ▼
  ┌──────────────┐      ┌────────────────────────────┐      ┌──────────────┐
  │ 预生成辅助    │ ───► │      智能卸载（默认开）      │ ◄─── │ 出生点 / 玩家 │
  │ 方形区域      │ 完成 │ 延迟 + 保护清单 + 限速       │      │ 视距保护      │
  │ 逐 tick 限速  │ 可卸 │ 60s 空闲 + 全部检查通过      │      └──────────────┘
  └──────────────┘      └────────────────────────────┘
                                       ▲
  ┌──────────────┐      ┌────────────────────────────┐
  │ 玩家侧        │      │ 实体合并（默认关 + 红线门控） │
  │ 模拟距离/视距  │      │ 掉落物 / 经验球，可选解锁    │
  └──────────────┘      └────────────────────────────┘
```

## 4. 线程模型

所有周期任务注册在 Folia 调度器上；Paper 提供同名回退调度器（主线程执行），代码不分叉。

| 任务 | 调度器 | 执行线程 |
| --- | --- | --- |
| MonitoringTask | 全局区域调度器 | 全局区域线程 |
| SmartUnloadTask | 全局区域调度器 | 全局区域线程（卸载按区块派发到区域线程） |
| PregenTask | 全局区域调度器 | 全局区域线程（生成请求为异步） |
| AdaptiveSimulationTask | 玩家所属线程（逐玩家调度） | 各玩家线程 |
| MergeTask | 全局区域调度器 | 全局区域线程 |

约束：

- Folia 全局区域线程上 `Bukkit.getCurrentTick()` 抛异常——插件内部一律用单调毫秒时钟计时；
- 方块实体只能在区块所属区域线程读取——report 与卸载保护检查均按区块派发，不在全局线程直接读；
- 卸载经 `unloadChunkRequest` 提交，返回 `false`（仍被引用 / 有玩家）时不计为已卸载，下一周期重试。

## 5. 智能卸载

每 100 tick 一轮，对已加载区块逐一检查；区块需**连续**满足全部条件达到 `delay-ticks`（默认 1200 = 60 秒）才进入卸载队列，每轮最多卸载 `max-unloads-per-run`（默认 16）个。

永不卸载清单（任一命中即跳过并重置计时）：

| 保护项 | 说明 |
| --- | --- |
| 强制加载区块 | 区块加载器（`isForceLoaded`） |
| 插件 ticket | 其它插件持有加载票据的区块 |
| 出生点 3×3 | 世界出生点所在及相邻共 9 个区块 |
| 玩家保护范围 | 距最近玩家不足 `max(视距+2 区块, min-distance-blocks 换算)` |
| ticking 方块实体 | 含 21 类方块实体之一（见下） |

21 类 ticking 方块实体：漏斗、刷怪笼、试炼刷怪笼、宝库、活塞（含粘性 / 活塞头）、发射器、投掷器、熔炉 / 高炉 / 烟熏炉、酿造台、信标、潮涌核心、末地折跃门、结构方块、拼图、命令方块（含连锁 / 循环）。

**箱子等容器不在清单内**：含箱子的区块可以卸载，`unloadChunkRequest` 正常保存数据，重新加载后内容完整。

**去重**：记录已派发卸载的区块坐标；服务器设置 `delay-chunk-unloads-by > 0` 时，同一区块在真正卸载前可能多次进入扫描，去重保证每个加载周期只卸载一次、不重复日志。

**卸载日志与计数**：卸载确认（`unloadChunkRequest` 返回 `true`）后统一走一处记账——累计卸载数恒累加（原子计数器，可能来自任意区域线程），`/fmopt status` 展示；每条卸载日志由 `log-unloads` 门控，默认关闭，避免高卸载量时刷屏。

## 6. 预生成辅助

以世界出生点为中心的方形区域，半径单位区块，范围 1～512（命令钳制；自动模式的 `radius-blocks` 钳制 16～8192 后换算）。

两阶段流程：

```
生成阶段：逐 tick 提交 ≤ blocks-per-tick（默认 1）个异步生成请求
          跳过强制加载区块（可配）、玩家 2 区块内（可配）
          每完成 10% 输出一次进度日志
              │ 全部完成
              ▼
卸载阶段（unload-after: true）：对预生成区块套用智能卸载同款安全检查
          跳过加载器 / 插件 ticket / 玩家附近 / 含 ticking 方块实体的区块
```

约束：任务单例——同一时间只运行一个世界的预生成；配置多个世界时只启动第一个，其余在日志中显式告警。手动 `/fmopt pregen` 与自动模式共用同一任务，进行中再次触发会被拒绝。

## 7. 只读监控

每 `sample-interval-ticks`（默认 200 = 10 秒）采样一次：1 分钟 TPS、平均 tick 耗时、内存、每世界实体数。

| 告警 | 阈值默认 | 行为 |
| --- | --- | --- |
| TPS 偏低 | 18.0 | 首次立即输出，超阈值期间每 10 个采样一次；恢复后输出一次恢复提示 |
| 单世界实体过多 | 5000 | 附该世界实体构成 Top 5 |
| 掉落物品过多 | 1500（0=禁用） | 每 6× 采样间隔扫描一次，避免全量遍历 |

`broadcast-to-admins: true` 时，告警同时广播给持有 `fmopt.alerts` 权限的在线玩家；控制台日志始终输出。监控任务**没有任何移除 / 清理动作**。

## 8. 玩家侧

| 模块 | 默认 | 语义 |
| --- | --- | --- |
| 自适应模拟距离 | 关 | 按 1 分钟 TPS 在 `min`～`max` 间线性取值（20 → max，每掉 0.5 减 1），逐玩家设置 |
| 视距上限 | 开，10 | 客户端视距超过上限的玩家被压回；纯客户端加载范围，不影响 tick |

**生电警告**：自适应模拟距离会缩小玩家周围实体 tick 范围，可能暂停依赖模拟范围的刷怪塔 / 实体农场，故默认关闭。强制加载区块不受模拟距离影响（仍正常 tick），区块加载器农场安全。

## 9. 实体合并（门控模块）

默认关闭。开启还需 `safety.forbid-entity-removal: false`，否则启动时被强制禁用并告警。

| 模块 | 默认半径 | 跳过条件 |
| --- | --- | --- |
| 掉落物合并 | 2.5 格 | 水流中的物品；漏斗正上方的物品（均可配） |
| 经验球合并 | 3.0 格 | 无 |

合并语义：目标必须与源物品 `isSimilar`（同物品、同 NBT），数量相加不超过堆叠上限；经验球合并后单球价值不超过 247（原版上限）。已知影响：分类机 / 水流计时、经验吸收节奏——这是它被门控的原因。

## 10. 游戏规则白名单

仅暴露三个开关：`do-fire-tick`、`do-weather-cycle`、`do-daylight-cycle`。`true` = 保持原版（不修改）；`false` = 关闭。

- 只在本插件首次接管时备份世界原值；配置改回 `true` 时恢复备份的原值，而不是强写 `true`；从未接管过的规则不干预；
- **`randomTickSpeed` 永不暴露、永不修改**（红线，影响作物 / 刷怪）；
- 应用时机：启动、世界加载（监听器）、`/fmopt reload`。

## 11. 指令与权限

统一命令 `/fmopt`，伞权限 `fmopt.use`（默认 op）门控；无伞权限的玩家看不到命令（`/help` 不列出、补全为空）。

| 指令 | 权限 | 说明 |
| --- | --- | --- |
| `/fmopt status` | `fmopt.status` | TPS / tick 耗时 / 内存 / 每世界实体与区块数 / 智能卸载开关与累计卸载区块数 |
| `/fmopt reload` | `fmopt.reload` | 重载配置、重启任务、重新应用规则与视距上限 |
| `/fmopt pregen <world> [radius]` | `fmopt.pregen` | 预生成（半径单位区块，默认 500，最大 512） |
| `/fmopt pregen stop` / `status` | `fmopt.pregen` | 停止 / 查看进度 |
| `/fmopt report` | `fmopt.report` | 诊断报告（实体构成 Top 5、方块实体数） |
| `/fmopt help` | 伞权限即可 | 帮助 |
| （告警接收） | `fmopt.alerts` | 接收监控广播 |

补全按权限过滤。report 的方块实体数据按区块派发到区域线程采集，全部完成后统一渲染，60 tick 超时兜底（个别区域被卸载时按已有数据渲染）。

## 12. config.yml（完整草案）

```yaml
# ============================================================
# FmOptimizer 配置文件
# 纯净优化插件：不清理实体、不修改红石时序、不降低刷怪上限。
# 修改后执行 /fmopt reload 重载。
# ============================================================

# 说明：本插件没有全局总开关；各模块由各自的 enabled 键控制
# （monitoring.enabled、optimizations.*.enabled 等）。safety.forbid-entity-removal 是唯一的红线门控键。

# ---------- 只读监控 ----------
# 仅采样与告警，绝不清理任何实体。
monitoring:
  enabled: true
  tps-warn-threshold: 18.0        # 1 分钟 TPS 低于此值告警
  entity-warn-threshold: 5000     # 单世界实体数超过此值告警（只读，不清理）
  item-entity-warn-threshold: 1500 # 掉落物品实体超过此值告警（0=禁用）；每 6× 采样间隔扫描一次
  broadcast-to-admins: true       # 告警同时广播给持有 fmopt.alerts 权限的在线玩家（控制台日志始终输出）
  sample-interval-ticks: 200      # 采样间隔（tick，20 tick = 1 秒）

# ---------- 主动优化模块 ----------
optimizations:
  chunk:
    # 预生成辅助：默认手动触发（/fmopt pregen <world> [radius]）。
    # 也可将 enabled 设为 true，在启动时按下方 worlds/radius-blocks 自动预生成。
    pregen:
      enabled: false              # 是否在启动时自动预生成
      worlds: [ "world" ]         # 自动预生成的世界
      radius-blocks: 5000         # 自动预生成半径（方块，最多 8192）
      blocks-per-tick: 1          # 每 tick 提交的异步生成区块数上限（保守限速）
      skip-force-loaded: true     # 永远跳过强制加载（区块加载器）区块
      skip-with-players: true     # 跳过玩家附近区块
      unload-after: true          # 完成后安全卸载（跳过加载器、插件 ticket、玩家附近及 tick 方块实体区块）
    # 智能卸载：仅在绝对安全的条件下卸载空区块。
    # 永不卸载：强制加载区块、出生点区块、玩家视距内区块、含漏斗/刷怪笼/活塞等 tick 方块实体的区块。
    smart-unload:
      enabled: true
      delay-ticks: 1200           # 区块满足条件后延迟 60 秒再卸载（1200 tick = 60 秒）
      min-distance-blocks: 96     # 距最近玩家至少 96 格（实际按玩家视距+2 区块保护）
      never-unload-force-loaded: true                  # 永不卸载强制加载区块
      never-unload-ticking-block-entities: true        # 永不卸载含 tick 方块实体的区块
      max-unloads-per-run: 16     # 每轮最多卸载数（限速，防止本任务拖慢服务器）
      log-unloads: false          # 每次卸载写一行控制台日志（默认关，避免刷屏；/fmopt status 始终显示累计卸载数）
  player:
    # 按 TPS 动态调整模拟距离（默认关闭）。开启会缩小玩家周围实体 tick 范围，
    # 可能暂停依赖玩家模拟范围的刷怪塔、实体农场或其他机器；生电服应保持关闭，
    # 除非已在独立副本完成代表性农场回归测试。强制加载区块不受该玩家距离设置影响。
    adaptive-simulation-distance:
      enabled: false              # 生电保护默认关闭
      min: 4                       # 仍可能低于某些机器所需范围，请按机器实测
      max: 8
    # 视距上限（纯客户端加载范围，不影响 tick 与机制）
    view-distance-cap:
      enabled: true
      max: 10
  entity:
    # 掉落物合并（默认关！会合并物品实体，可能影响分类机/水流；且受下方红线门控）
    item-merge:
      enabled: false
      radius: 2.5                 # 合并半径（格）
      skip-in-water: true         # 跳过水流中的物品
      skip-above-hopper: true     # 跳过漏斗上方的物品
    # 经验球合并（默认关，影响经验吸收节奏）
    xp-merge:
      enabled: false
      radius: 3.0
  gamerules:
    # 特性开关白名单：true = 保持原版（不修改）；false = 关闭。
    # 注意：random-tick-speed 永不暴露（红线，影响作物/刷怪）。
    do-fire-tick: true
    do-weather-cycle: true
    do-daylight-cycle: true
  tasks:
    # TPS 低时自动拉长插件自身任务周期（只影响本插件任务，不影响原版 tick）
    dynamic-period: true

# ---------- 红线保护 ----------
# 默认全部开启。forbid-entity-removal=true 时，即使上面开启 item-merge/xp-merge 也会被强制禁用。
# 只有在明确知晓后果（例如完全不用物品分类机）时才应改为 false 来解锁合并模块。
safety:
  forbid-entity-removal: true        # 禁止任何实体移除（含合并模块）；false 解锁 item-merge/xp-merge（需知晓后果）
  # 以下红线为硬编码保证（无可配置键，注释仅为说明）：
  # - 禁止降低刷怪上限（本插件不写入 spawn 配置）
  # - 禁止修改红石/漏斗时序（本插件不触碰 redstone-implementation、ticks-per.hopper-* 等）
```

## 13. 项目结构

```
FmOptimizer/
├── build.ps1                    # 构建脚本（免 Maven，javac 直编）
├── pom.xml                      # Maven 构建（方式二）
├── LICENSE                      # GPL-3.0
├── README.md
├── DESIGN.md                    # 本文件
├── docs/
│   ├── 配置指南.md
│   ├── 指令手册.md
│   └── 构建与测试.md
└── src/main/
    ├── java/dev/fm/optimizer/
    │   ├── FmOptimizerPlugin.java          # 主类：配置、任务与预生成管理
    │   ├── command/FmOptCommand.java       # 统一命令 /fmopt
    │   ├── config/PluginConfig.java        # 配置读取、钳制与红线门控
    │   ├── listener/WorldListener.java     # 视距上限 / 游戏规则白名单 / 卸载事件转发
    │   ├── papi/FmOptimizerPlaceholders.java # PlaceholderAPI 占位符扩展（软依赖）
    │   ├── safety/SafetyGuard.java         # 红线保证（硬编码文档式标记类）
    │   ├── task/
    │   │   ├── MonitoringTask.java         # 只读监控（TPS / 实体 / 物品告警）
    │   │   ├── SmartUnloadTask.java        # 智能卸载
    │   │   ├── PregenTask.java             # 预生成辅助（生成 + 安全卸载两阶段）
    │   │   ├── AdaptiveSimulationTask.java # 自适应模拟距离（默认关）
    │   │   └── MergeTask.java              # 掉落物 / 经验球合并（默认关 + 红线门控）
    │   └── util/
    │       ├── Tps.java                    # TPS 读取与插件任务降频
    │       ├── EntityCensus.java           # 实体构成统计 / ticking 方块实体判定
    │       └── FmText.java                 # MiniMessage 文本工具
    └── resources/
        ├── plugin.yml
        └── config.yml
```

## 14. 边界规则汇总

| 场景 | 处理 |
| --- | --- |
| 合并模块开启但红线门控开启 | 启动时强制禁用合并并告警日志 |
| 预生成进行中再次触发 | 拒绝并提示先 `stop` |
| 预生成半径越界 | 命令钳制 1～512，自动模式钳制 16～8192 方块 |
| 配置多个预生成世界 | 只启动第一个，其余日志告警 |
| `delay-chunk-unloads-by > 0` | 卸载去重：每个加载周期只卸载一次 |
| 含箱子的区块 | 允许卸载（数据正常保存）；含 21 类 ticking 方块实体则永不卸载 |
| 强制加载 / 插件 ticket 区块 | 永不卸载、预生成跳过 |
| 玩家视距超过上限 | 压回 `view-distance-cap.max` |
| TPS 跌破 18 / 16 | 插件任务周期 ×2 / ×4（不影响原版 tick） |
| report 区域线程超时 | 60 tick 兜底，按已收集数据渲染 |
| 无伞权限玩家 | 命令不可见（不列出、不补全、按未知命令处理） |

## 15. 验证

无自动化测试套件；核心行为依赖真实服务端的时序与线程模型，验证方式为双平台实测（Folia 26.2 与 Paper 26.2），验证点矩阵见[构建与测试](docs/构建与测试.md#测试)。

## 16. PlaceholderAPI 占位符

软依赖集成：检测到 PlaceholderAPI 才注册 `dev.fm.optimizer.papi.FmOptimizerPlaceholders`
（identifier `fmoptimizer`，`persist() = true`），未安装时插件照常启用；`onDisable` 注销。

**异步安全约束**：TAB 在异步线程刷新占位符，因此 `onRequest(OfflinePlayer, String)` 只读
主类中的 `volatile` 快照字段（MSPT、区块总数、实体总数、降频倍率、模拟距离目标）、
`AtomicLong` 累计卸载计数与 `PregenTask` 的原子进度——绝不访问世界 / 实体 / 背包 API、
不做 IO、不阻塞、不调用 `Bukkit.getOnlinePlayers()`。快照由全局区域线程上的定时任务
每 100 tick（5 秒）刷新一次，只用监控任务已长期使用的线程安全只读统计 API
（`getAverageTickTime` / `getTPS` / `getEntityCount` / `getLoadedChunks`）；注册成功才启动该任务。

占位符一览（全部服务器作用域，未知参数返回 `null`，异常兜底返回 `null`）：

| 占位符 | 含义 | 来源 |
| --- | --- | --- |
| `%fmoptimizer_mspt%` / `%fmoptimizer_mspt_colored%` | 平均 tick 耗时（彩色变体 ≤40 绿 / ≤50 黄 / 更高红） | 快照 `getAverageTickTime` |
| `%fmoptimizer_mode%` | 优化档位（正常 / 节能 / 高负载） | 快照 `Tps.runInterval` 倍率 |
| `%fmoptimizer_chunks%` / `%fmoptimizer_entities%` | 全服已加载区块 / 实体总数 | 快照逐世界求和 |
| `%fmoptimizer_unloaded_chunks%` | 累计安全卸载区块数 | `AtomicLong` 直读（非快照） |
| `%fmoptimizer_simulation_distance%` | 自适应模拟距离目标（未启用 `-`） | `AdaptiveSimulationTask` 每轮写入的 volatile |
| `%fmoptimizer_pregen_percent%` / `%fmoptimizer_pregen_world%` | 预生成进度 / 世界（无任务 `-`） | `PregenTask` 原子进度直读（非快照） |

**以上为与实现对齐的方案基线。**

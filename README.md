# FmOptimizer

> 纯净优化 —— 不清理实体、不改红石时序、不降刷怪上限，只做调度、读取、限速与安全卸载。

FmOptimizer 是 Paper / Folia 服务端的纯净优化插件。它由一个单平台优化插件重写而来：在保留「不碰机制」底线的同时，把所有任务搬进 Folia 调度器，让同一份代码在两个平台上运行。默认配置下它不移除任何实体、不修改红石 / 漏斗时序、不降低刷怪上限；优化只发生在不影响机制语义的层面：只读监控、安全区块卸载、区块预生成，以及玩家侧的视距 / 模拟距离控制。

## 特性

- **默认纯净**：红线门控 `safety.forbid-entity-removal` 下没有任何模块会移除实体；唯一例外（掉落物 / 经验球合并）默认关闭，且必须显式解锁；
- **Folia 原生线程**：全部任务经 Folia 调度器（全局区域线程 / 区块所属区域线程 / 玩家所属线程）执行，Paper 提供同名回退调度器（主线程执行），代码不分叉；
- **智能卸载**：仅卸载连续空闲达到 `delay-ticks`（默认 60 秒）且通过全部保护检查的区块；强制加载（区块加载器）、其它插件 ticket、出生点、玩家视距内、含漏斗 / 刷怪笼 / 活塞等 ticking 方块实体的区块永不卸载；
- **预生成辅助**：以出生点为中心预生成方形区域，逐 tick 限速（异步生成请求，不阻塞区域线程），完成后可自动安全卸载；
- **只读监控**：TPS / 实体数 / 掉落物数采样与告警，告警限速不刷屏、附实体构成 Top 5，可选广播给在线管理员；
- **动态降频**：TPS 偏低时自动拉长插件自身任务周期（只影响本插件任务，不影响原版 tick）；
- **全热重载**：`/fmopt reload` 重读配置、重启任务、重新应用游戏规则与视距上限，无需重启服务器。

## 版本要求

| 项 | 要求 |
| --- | --- |
| 服务端 | Paper / Folia 26.1+（实测 Folia 26.2 与 Paper 26.2） |
| Java | 21 |

## 安装

1. 将 `FmOptimizer-1.2.0.jar` 放入服务端 `plugins/` 目录；
2. 首次启动自动生成 `plugins/FmOptimizer/config.yml`；
3. 管理员在游戏内或控制台执行 `/fmopt status` 即可查看当前状态。

> 各模块的开关、默认值与红线门控见[配置指南](docs/配置指南.md)。

## 快速上手

| 你想 | 操作 |
| --- | --- |
| 看 TPS / 内存 / 各世界负载 / 累计卸载区块数 | `/fmopt status` |
| 出一份完整诊断报告 | `/fmopt report` |
| 预生成出生点周围区域 | `/fmopt pregen world 500`（半径单位：区块，默认 500，最大 512） |
| 查看 / 停止预生成 | `/fmopt pregen status` / `/fmopt pregen stop` |
| 应用配置修改 | `/fmopt reload` |
| 在线接收监控告警 | 给管理员 `fmopt.alerts` 权限 |
## PlaceholderAPI 占位符

安装 PlaceholderAPI 后自动注册（软依赖，未安装时插件照常工作），identifier 为 `fmoptimizer`，可直接用于 TAB 的 tablist / 侧边栏 / BossBar。全部为服务器作用域，数据来自每 100 tick（5 秒）刷新一次的只读快照，异步刷新安全。

| 占位符 | 含义 | 作用域 | 示例值 |
| --- | --- | --- | --- |
| `%fmoptimizer_mspt%` | 平均 tick 耗时（毫秒，两位小数） | 服务器 | `12.34` |
| `%fmoptimizer_mspt_colored%` | 带颜色 MSPT（≤40 绿 / ≤50 黄 / 更高红） | 服务器 | `§a12.34` |
| `%fmoptimizer_mode%` | 当前优化档位（随 TPS 动态降频：正常 / 节能 / 高负载） | 服务器 | `正常` |
| `%fmoptimizer_chunks%` | 全服已加载区块总数 | 服务器 | `8642` |
| `%fmoptimizer_entities%` | 全服实体总数 | 服务器 | `5310` |
| `%fmoptimizer_unloaded_chunks%` | 累计安全卸载区块数（自插件启用以来） | 服务器 | `12893` |
| `%fmoptimizer_simulation_distance%` | 自适应模拟距离当前目标值（模块未启用显示 `-`） | 服务器 | `8` |
| `%fmoptimizer_pregen_percent%` | 预生成进度百分比（无任务显示 `-`） | 服务器 | `63` |
| `%fmoptimizer_pregen_world%` | 正在预生成的世界名（无任务显示 `-`） | 服务器 | `world` |

## 文档

| 文档 | 内容 |
| --- | --- |
| [配置指南](docs/配置指南.md) | config.yml 全部键位、默认值、钳制规则与红线门控 |
| [指令手册](docs/指令手册.md) | /fmopt 子命令与权限分层 |
| [构建与测试](docs/构建与测试.md) | build.ps1 / Maven 构建、部署与实测方法 |
| [DESIGN.md](DESIGN.md) | 与实现对齐的设计方案 |

## 目录结构

```
FmOptimizer/
├── build.ps1                    # 构建脚本（免 Maven，javac 直编）
├── pom.xml                      # Maven 构建（方式二）
├── LICENSE                      # GPL-3.0
├── README.md
├── DESIGN.md                    # 设计方案（与实现对齐）
├── docs/
│   ├── 配置指南.md
│   ├── 指令手册.md
│   └── 构建与测试.md
└── src/main/
    ├── java/dev/fm/optimizer/
    │   ├── FmOptimizerPlugin.java          # 主类：配置、任务与预生成管理
    │   ├── command/
    │   │   └── FmOptCommand.java           # 统一命令 /fmopt
    │   ├── papi/
    │   │   └── FmOptimizerPlaceholders.java # PlaceholderAPI 占位符扩展（软依赖）
    │   ├── config/
    │   │   └── PluginConfig.java           # 配置读取、钳制与红线门控
    │   ├── listener/
    │   │   └── WorldListener.java          # 视距上限 / 游戏规则白名单 / 卸载事件转发
    │   ├── safety/
    │   │   └── SafetyGuard.java            # 红线保证（硬编码文档式标记类）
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

## 许可证

[GPL-3.0](LICENSE)

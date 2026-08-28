package dev.fm.optimizer;

import dev.fm.optimizer.command.FmOptCommand;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.listener.WorldListener;
import dev.fm.optimizer.papi.FmOptimizerPlaceholders;
import dev.fm.optimizer.task.AdaptiveSimulationTask;
import dev.fm.optimizer.task.MergeTask;
import dev.fm.optimizer.task.MonitoringTask;
import dev.fm.optimizer.task.PregenTask;
import dev.fm.optimizer.task.SmartUnloadTask;
import dev.fm.optimizer.util.Tps;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.atomic.AtomicLong;

/**
 * FmOptimizer 主类（Paper / Folia 双兼容）。
 *
 * <p>纯净优化插件：不清理实体、不修改红石时序、不降低刷怪上限。
 * 所有逻辑只做「调度 + 读取 + 限速 + 安全卸载」等不影响机制语义的优化。</p>
 *
 * <p>调度层：统一使用 Folia 调度器 API（{@code Bukkit.getGlobalRegionScheduler()} /
 * {@code Bukkit.getRegionScheduler()} / {@code Player.getScheduler()}）。Paper 提供同名
 * Fallback 调度器（主线程单线程执行），因此同一份代码在 Paper 与 Folia 上均可运行。</p>
 */
public final class FmOptimizerPlugin extends JavaPlugin {

    private static FmOptimizerPlugin instance;

    private PluginConfig pluginConfig;
    private WorldListener worldListener;
    private ScheduledTask monitoringHandle;
    private ScheduledTask smartUnloadHandle;
    private volatile SmartUnloadTask smartUnloadTask;
    /** 自插件启用以来确认卸载的区块数（reload 不清零）；区域线程并发累加。 */
    private final AtomicLong unloadedChunks = new AtomicLong();
    private ScheduledTask adaptiveSimulationHandle;
    private ScheduledTask mergeHandle;
    /** 进行中的预生成任务；PlaceholderAPI 异步线程经 getActivePregen 读取，故 volatile。 */
    private volatile PregenTask pregenTask;
    // ---------- PlaceholderAPI 快照（异步线程只读这些字段，绝不直接碰世界 API） ----------
    /** 平均 tick 耗时（毫秒）；-1 表示快照尚未刷新。 */
    private volatile double papiMspt = -1.0;
    private volatile long papiLoadedChunks = 0L;
    private volatile long papiEntities = 0L;
    /** 插件任务降频倍率快照（1/2/4），与 {@link Tps#runInterval(boolean)} 一致。 */
    private volatile int papiRunInterval = 1;
    /** 自适应模拟距离当前目标值（区块）；模块未启用时为 -1。 */
    private volatile int simDistanceTarget = -1;
    private ScheduledTask papiSnapshotHandle;
    private FmOptimizerPlaceholders placeholders;

    public static FmOptimizerPlugin getInstance() {
        return instance;
    }

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();
        this.pluginConfig = new PluginConfig(this);

        this.worldListener = new WorldListener(this);
        getServer().getPluginManager().registerEvents(worldListener, this);
        // 启动时立即应用 gamerule 白名单（否则 config.yml 中的 do-fire-tick=false 等
        // 只在 /fmopt reload 或世界重载后才生效）。
        worldListener.applyToAllWorlds();

        FmOptCommand userCommand = new FmOptCommand(this);
        if (getCommand("fmopt") != null) {
            getCommand("fmopt").setExecutor(userCommand);
            getCommand("fmopt").setTabCompleter(userCommand);
        }

        startTasks();

        getLogger().info("=== FmOptimizer 已启用 ===");
        getLogger().info("纯净优化模式：不清理实体、不修改红石时序、不降低刷怪上限。");
        getLogger().info("命令：/fmopt（status/reload/pregen/report/help，管理员专用，无权限玩家不可见）。");
        registerPlaceholders();
    }

    @Override
    public void onDisable() {
        stopTasks();
        stopPregen();
        unregisterPlaceholders();
        instance = null;
        getLogger().info("FmOptimizer 已禁用。");
    }

    public PluginConfig cfg() {
        return pluginConfig;
    }

    /**
     * 重载配置并重启任务（由 /fmopt reload 触发）。
     *
     * <p>Folia 上命令在全局区域线程执行、Paper 上在主线程执行，两者均等价于
     * 全局调度线程，可直接重启任务与改写 gamerule；玩家侧视距上限由各玩家
     * 自己的调度器分发（见 {@link WorldListener#applyViewCapToAll()}）。</p>
     */
    public void reload() {
        reloadConfig();
        pluginConfig.reload();
        stopTasks();
        startTasks();
        worldListener.applyToAllWorlds();
        worldListener.applyViewCapToAll();
        getLogger().info("配置已重载。");
    }

    // ---------- 任务管理 ----------

    private void startTasks() {
        if (pluginConfig.isMonitoringEnabled()) {
            MonitoringTask task = new MonitoringTask(this);
            long interval = pluginConfig.getSampleIntervalTicks();
            monitoringHandle = Bukkit.getGlobalRegionScheduler()
                    .runAtFixedRate(this, t -> task.run(), interval, interval);
        }
        if (pluginConfig.isSmartUnloadEnabled()) {
            SmartUnloadTask task = new SmartUnloadTask(this);
            smartUnloadTask = task;
            smartUnloadHandle = Bukkit.getGlobalRegionScheduler()
                    .runAtFixedRate(this, t -> task.run(), 100L, 100L);
        }
        if (pluginConfig.isAdaptiveSimulationEnabled()) {
            AdaptiveSimulationTask task = new AdaptiveSimulationTask(this);
            adaptiveSimulationHandle = Bukkit.getGlobalRegionScheduler()
                    .runAtFixedRate(this, t -> task.run(), 100L, 100L);
        }
        if (pluginConfig.isItemMergeEnabled() || pluginConfig.isXpMergeEnabled()) {
            MergeTask task = new MergeTask(this);
            mergeHandle = Bukkit.getGlobalRegionScheduler()
                    .runAtFixedRate(this, t -> task.run(), 200L, 200L);
        }
        if (pluginConfig.isPregenAutoEnabled()) {
            startConfiguredPregen();
        }
    }

    private void stopTasks() {
        if (monitoringHandle != null) {
            monitoringHandle.cancel();
            monitoringHandle = null;
        }
        if (smartUnloadHandle != null) {
            smartUnloadHandle.cancel();
            smartUnloadHandle = null;
        }
        smartUnloadTask = null;
        simDistanceTarget = -1;
        if (adaptiveSimulationHandle != null) {
            adaptiveSimulationHandle.cancel();
            adaptiveSimulationHandle = null;
        }
        if (mergeHandle != null) {
            mergeHandle.cancel();
            mergeHandle = null;
        }
    }

    /** 当前智能卸载任务实例（未启用时为 null）；供 WorldListener 转发卸载事件。 */
    public SmartUnloadTask getSmartUnloadTask() {
        return smartUnloadTask;
    }

    /** 由 {@link SmartUnloadTask} 在卸载确认后调用；可能来自任意区域线程。 */
    public void noteChunkUnloaded() {
        unloadedChunks.incrementAndGet();
    }

    /** 累计卸载区块数，供 /fmopt status 展示。 */
    public long getUnloadedChunks() {
        return unloadedChunks.get();
    }
    // ---------- PlaceholderAPI 集成 ----------

    /**
     * PlaceholderAPI 软注册：未安装 PlaceholderAPI 时插件照常启用。
     * 占位符求值只读 volatile 快照，因此注册成功后才启动快照刷新任务。
     */
    private void registerPlaceholders() {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            return;
        }
        try {
            placeholders = new FmOptimizerPlaceholders(this);
            placeholders.register();
            // 快照刷新：全局区域线程，每 100 tick（5 秒）一次；只用线程安全的只读统计 API
            // （getAverageTickTime / getTPS / getEntityCount / getLoadedChunks，监控任务已在用）。
            papiSnapshotHandle = Bukkit.getGlobalRegionScheduler()
                    .runAtFixedRate(this, t -> refreshPapiSnapshot(), 20L, 100L);
            getLogger().info("已注册 PlaceholderAPI 占位符（%fmoptimizer_*%）。");
        } catch (Throwable t) {
            placeholders = null;
            getLogger().warning("注册 PlaceholderAPI 占位符失败：" + t.getMessage());
        }
    }

    private void unregisterPlaceholders() {
        if (papiSnapshotHandle != null) {
            papiSnapshotHandle.cancel();
            papiSnapshotHandle = null;
        }
        if (placeholders != null) {
            try {
                placeholders.unregister();
            } catch (Throwable t) {
                getLogger().warning("注销 PlaceholderAPI 占位符失败：" + t.getMessage());
            }
            placeholders = null;
        }
    }

    /** 刷新 PlaceholderAPI 快照（全局区域线程）：只做线程安全的只读统计，Folia / Paper 通用。 */
    private void refreshPapiSnapshot() {
        papiMspt = Bukkit.getServer().getAverageTickTime();
        papiRunInterval = Tps.runInterval(pluginConfig.isDynamicPeriod());
        long chunks = 0L;
        long entities = 0L;
        for (World world : Bukkit.getWorlds()) {
            entities += world.getEntityCount();
            chunks += world.getLoadedChunks().length;
        }
        papiLoadedChunks = chunks;
        papiEntities = entities;
    }

    /** 快照：平均 tick 耗时（毫秒）；负值表示尚未刷新。 */
    public double getPapiMspt() {
        return papiMspt;
    }

    /** 快照：全服已加载区块总数。 */
    public long getPapiLoadedChunks() {
        return papiLoadedChunks;
    }

    /** 快照：全服实体总数。 */
    public long getPapiEntities() {
        return papiEntities;
    }

    /** 快照：插件任务降频倍率（1/2/4）。 */
    public int getPapiRunInterval() {
        return papiRunInterval;
    }

    /** 自适应模拟距离当前目标值（区块）；模块未启用时为 -1。 */
    public int getSimDistanceTarget() {
        return simDistanceTarget;
    }

    /** 由 {@link AdaptiveSimulationTask} 每轮写入当前模拟距离目标（全局区域线程）。 */
    public void noteSimDistanceTarget(int target) {
        simDistanceTarget = target;
    }

    // ---------- 预生成管理 ----------

    /**
     * 启动自动预生成。预生成任务使用单例且逐 tick 限速，因此一次只启动一个世界；
     * 其余配置世界显式告警，避免看似执行而实际静默忽略。
     */
    private void startConfiguredPregen() {
        World selected = null;
        String selectedName = null;
        for (String worldName : pluginConfig.getPregenWorlds()) {
            World world = getServer().getWorld(worldName);
            if (world == null) {
                getLogger().warning("预生成：找不到世界 " + worldName + "，跳过。");
                continue;
            }
            if (selected == null) {
                selected = world;
                selectedName = worldName;
            } else {
                getLogger().warning("预生成：自动模式当前只支持一个进行中的任务，忽略配置世界 "
                        + worldName + "（已启动 " + selectedName + "）。");
            }
        }
        if (selected != null) {
            int radiusChunks = Math.max(1, pluginConfig.getPregenRadiusBlocks() / 16);
            startPregen(selected, radiusChunks);
        }
    }

    public PregenTask getActivePregen() {
        return pregenTask;
    }

    public void startPregen(World world, int radiusChunks) {
        if (pregenTask != null) {
            getLogger().warning("已有进行中的预生成任务，忽略新请求。");
            return;
        }
        PregenTask task = new PregenTask(this, world, radiusChunks);
        pregenTask = task;
        // 首次执行延迟 1 秒，此后逐 tick 执行（全局区域线程；任务内部只做线程安全读取
        // 与异步生成请求，实体/方块级检查均使用不要求区域线程的 API）。
        task.setHandle(Bukkit.getGlobalRegionScheduler()
                .runAtFixedRate(this, t -> task.run(), 20L, 1L));
    }

    public void stopPregen() {
        if (pregenTask != null) {
            pregenTask.cancelTask();
            getLogger().info("预生成任务已停止（已完成 " + pregenTask.getDone() + "/" + pregenTask.getTotal()
                    + " 区块）。");
            pregenTask = null;
        }
    }

    public void onPregenFinished(PregenTask task) {
        if (pregenTask == task) {
            pregenTask = null;
        }
    }
}

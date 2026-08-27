package dev.fm.optimizer.config;

import dev.fm.optimizer.FmOptimizerPlugin;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.List;

/**
 * 配置加载器。所有键均有安全默认值；读取时对危险值做钳制，
 * 并执行红线门控（默认禁止一切实体移除）。
 */
public final class PluginConfig {

    private final FmOptimizerPlugin plugin;

    // monitoring
    private boolean monitoringEnabled;
    private double tpsWarnThreshold;
    private long entityWarnThreshold;
    private long sampleIntervalTicks;
    private long itemEntityWarnThreshold;
    private boolean broadcastToAdmins;

    // chunk / smart unload
    private boolean smartUnloadEnabled;
    private long smartUnloadDelayTicks;
    private int smartUnloadMinDistanceBlocks;
    private boolean neverUnloadForceLoaded;
    private boolean neverUnloadTickingBlockEntities;
    private int maxUnloadsPerRun;
    private boolean logUnloads;

    // chunk / pregen
    private boolean pregenAutoEnabled;
    private List<String> pregenWorlds;
    private int pregenRadiusBlocks;
    private int pregenBlocksPerTick;
    private boolean pregenSkipForceLoaded;
    private boolean pregenSkipWithPlayers;
    private boolean pregenUnloadAfter;

    // player
    private boolean adaptiveSimulationEnabled;
    private int adaptiveSimulationMin;
    private int adaptiveSimulationMax;
    private boolean viewDistanceCapEnabled;
    private int viewDistanceCapMax;

    // entity merge
    private boolean itemMergeEnabled;
    private double itemMergeRadius;
    private boolean itemMergeSkipInWater;
    private boolean itemMergeSkipAboveHopper;
    private boolean xpMergeEnabled;
    private double xpMergeRadius;

    // gamerules
    private boolean doFireTick;
    private boolean doWeatherCycle;
    private boolean doDaylightCycle;

    // tasks
    private boolean dynamicPeriod;

    // safety
    private boolean safetyForbidEntityRemoval;

    public PluginConfig(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        FileConfiguration c = plugin.getConfig();

        monitoringEnabled = c.getBoolean("monitoring.enabled", true);
        tpsWarnThreshold = Math.max(1.0, c.getDouble("monitoring.tps-warn-threshold", 18.0));
        entityWarnThreshold = Math.max(1L, c.getLong("monitoring.entity-warn-threshold", 5000L));
        sampleIntervalTicks = Math.max(20L, c.getLong("monitoring.sample-interval-ticks", 200L));
        itemEntityWarnThreshold = Math.max(0L, c.getLong("monitoring.item-entity-warn-threshold", 1500L));
        broadcastToAdmins = c.getBoolean("monitoring.broadcast-to-admins", true);

        smartUnloadEnabled = c.getBoolean("optimizations.chunk.smart-unload.enabled", true);
        smartUnloadDelayTicks = Math.max(20L, c.getLong("optimizations.chunk.smart-unload.delay-ticks", 1200L));
        smartUnloadMinDistanceBlocks = Math.max(32, c.getInt("optimizations.chunk.smart-unload.min-distance-blocks", 96));
        neverUnloadForceLoaded = c.getBoolean("optimizations.chunk.smart-unload.never-unload-force-loaded", true);
        neverUnloadTickingBlockEntities = c.getBoolean(
                "optimizations.chunk.smart-unload.never-unload-ticking-block-entities", true);
        maxUnloadsPerRun = Math.max(1, c.getInt("optimizations.chunk.smart-unload.max-unloads-per-run", 16));
        logUnloads = c.getBoolean("optimizations.chunk.smart-unload.log-unloads", false);

        pregenAutoEnabled = c.getBoolean("optimizations.chunk.pregen.enabled", false);
        pregenWorlds = c.getStringList("optimizations.chunk.pregen.worlds");
        pregenRadiusBlocks = Math.min(8192, Math.max(16, c.getInt("optimizations.chunk.pregen.radius-blocks", 5000)));
        pregenBlocksPerTick = Math.min(4, Math.max(1, c.getInt("optimizations.chunk.pregen.blocks-per-tick", 1)));
        pregenSkipForceLoaded = c.getBoolean("optimizations.chunk.pregen.skip-force-loaded", true);
        pregenSkipWithPlayers = c.getBoolean("optimizations.chunk.pregen.skip-with-players", true);
        pregenUnloadAfter = c.getBoolean("optimizations.chunk.pregen.unload-after", true);

        adaptiveSimulationEnabled = c.getBoolean(
                "optimizations.player.adaptive-simulation-distance.enabled", false);
        adaptiveSimulationMin = Math.max(2, c.getInt(
                "optimizations.player.adaptive-simulation-distance.min", 4));
        adaptiveSimulationMax = Math.min(32, Math.max(adaptiveSimulationMin, c.getInt(
                "optimizations.player.adaptive-simulation-distance.max", 8)));
        viewDistanceCapEnabled = c.getBoolean("optimizations.player.view-distance-cap.enabled", true);
        viewDistanceCapMax = Math.max(2, c.getInt("optimizations.player.view-distance-cap.max", 10));

        itemMergeEnabled = c.getBoolean("optimizations.entity.item-merge.enabled", false);
        itemMergeRadius = Math.max(0.5, c.getDouble("optimizations.entity.item-merge.radius", 2.5));
        itemMergeSkipInWater = c.getBoolean("optimizations.entity.item-merge.skip-in-water", true);
        itemMergeSkipAboveHopper = c.getBoolean("optimizations.entity.item-merge.skip-above-hopper", true);
        xpMergeEnabled = c.getBoolean("optimizations.entity.xp-merge.enabled", false);
        xpMergeRadius = Math.max(0.5, c.getDouble("optimizations.entity.xp-merge.radius", 3.0));

        doFireTick = c.getBoolean("optimizations.gamerules.do-fire-tick", true);
        doWeatherCycle = c.getBoolean("optimizations.gamerules.do-weather-cycle", true);
        doDaylightCycle = c.getBoolean("optimizations.gamerules.do-daylight-cycle", true);

        dynamicPeriod = c.getBoolean("optimizations.tasks.dynamic-period", true);

        safetyForbidEntityRemoval = c.getBoolean("safety.forbid-entity-removal", true);

        // 红线门控：默认禁止一切实体移除 → 强制禁用合并模块
        if (safetyForbidEntityRemoval && (itemMergeEnabled || xpMergeEnabled)) {
            plugin.getLogger().warning(
                    "safety.forbid-entity-removal=true（红线保护开启），item-merge / xp-merge 已被强制禁用。"
                            + " 如需使用合并模块，请显式将 safety.forbid-entity-removal 设为 false 并确认后果。");
            itemMergeEnabled = false;
            xpMergeEnabled = false;
        }
    }

    // ---------- getters ----------

    public boolean isMonitoringEnabled() {
        return monitoringEnabled;
    }

    public double getTpsWarnThreshold() {
        return tpsWarnThreshold;
    }

    public long getEntityWarnThreshold() {
        return entityWarnThreshold;
    }

    public long getSampleIntervalTicks() {
        return sampleIntervalTicks;
    }

    public long getItemEntityWarnThreshold() {
        return itemEntityWarnThreshold;
    }

    public boolean isBroadcastToAdmins() {
        return broadcastToAdmins;
    }

    public boolean isSmartUnloadEnabled() {
        return smartUnloadEnabled;
    }

    public long getSmartUnloadDelayTicks() {
        return smartUnloadDelayTicks;
    }

    public int getSmartUnloadMinDistanceBlocks() {
        return smartUnloadMinDistanceBlocks;
    }

    public boolean isNeverUnloadForceLoaded() {
        return neverUnloadForceLoaded;
    }

    public boolean isNeverUnloadTickingBlockEntities() {
        return neverUnloadTickingBlockEntities;
    }

    public int getMaxUnloadsPerRun() {
        return maxUnloadsPerRun;
    }

    /** 每次卸载是否写一行控制台日志（默认关，避免刷屏；计数始终统计）。 */
    public boolean isLogUnloads() {
        return logUnloads;
    }

    public boolean isPregenAutoEnabled() {
        return pregenAutoEnabled;
    }

    public List<String> getPregenWorlds() {
        return pregenWorlds;
    }

    public int getPregenRadiusBlocks() {
        return pregenRadiusBlocks;
    }

    public int getPregenBlocksPerTick() {
        return pregenBlocksPerTick;
    }

    public boolean isPregenSkipForceLoaded() {
        return pregenSkipForceLoaded;
    }

    public boolean isPregenSkipWithPlayers() {
        return pregenSkipWithPlayers;
    }

    public boolean isPregenUnloadAfter() {
        return pregenUnloadAfter;
    }

    public boolean isAdaptiveSimulationEnabled() {
        return adaptiveSimulationEnabled;
    }

    public int getAdaptiveSimulationMin() {
        return adaptiveSimulationMin;
    }

    public int getAdaptiveSimulationMax() {
        return adaptiveSimulationMax;
    }

    public boolean isViewDistanceCapEnabled() {
        return viewDistanceCapEnabled;
    }

    public int getViewDistanceCapMax() {
        return viewDistanceCapMax;
    }

    public boolean isItemMergeEnabled() {
        return itemMergeEnabled;
    }

    public double getItemMergeRadius() {
        return itemMergeRadius;
    }

    public boolean isItemMergeSkipInWater() {
        return itemMergeSkipInWater;
    }

    public boolean isItemMergeSkipAboveHopper() {
        return itemMergeSkipAboveHopper;
    }

    public boolean isXpMergeEnabled() {
        return xpMergeEnabled;
    }

    public double getXpMergeRadius() {
        return xpMergeRadius;
    }

    public boolean isDoFireTick() {
        return doFireTick;
    }

    public boolean isDoWeatherCycle() {
        return doWeatherCycle;
    }

    public boolean isDoDaylightCycle() {
        return doDaylightCycle;
    }

    public boolean isDynamicPeriod() {
        return dynamicPeriod;
    }

    public boolean isSafetyForbidEntityRemoval() {
        return safetyForbidEntityRemoval;
    }
}

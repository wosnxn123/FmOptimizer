package dev.fm.optimizer.listener;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.task.SmartUnloadTask;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameRule;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldLoadEvent;

import java.util.HashMap;
import java.util.Map;

/**
 * 世界/玩家事件监听：
 * <ul>
 *   <li>视距上限（纯网络侧）；</li>
 *   <li>Gamerule 白名单（仅可关闭火蔓延/天气/昼夜，绝不触碰 random-tick-speed）；</li>
 *   <li>区块实际卸载事件转发：清理 SmartUnloadTask 跟踪状态。</li>
 * </ul>
 *
 * <p>线程模型：gamerule 读写被全局区域线程门控，统一经 {@link #onGlobal(Runnable)}
 * 归集（已在该线程则立即执行）；视距上限改写玩家实体状态，经玩家自己的调度器
 * 分发（{@code player.getScheduler().run}，在所属线程上立即执行）。</p>
 */
public final class WorldListener implements Listener {

    private final FmOptimizerPlugin plugin;
    /** 本插件首次修改每个世界规则前保存的原始值；仅用于恢复本插件改动。仅全局区域线程访问。 */
    private final Map<String, Boolean> originalRules = new HashMap<>();

    public WorldListener(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        applyViewCap(event.getPlayer());
    }

    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        applyViewCap(event.getPlayer());
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        World world = event.getWorld();
        onGlobal(() -> applyGamerules(world));
    }

    /**
     * 区块已实际卸载：通知 SmartUnloadTask 清除该区块跟踪状态。
     * 在区块所属区域线程触发（SmartUnloadTask 内部为线程安全集合）；
     * 智能卸载未启用时任务为 null，此处空操作。
     */
    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent event) {
        SmartUnloadTask task = plugin.getSmartUnloadTask();
        if (task == null) {
            return;
        }
        Chunk chunk = event.getChunk();
        task.onChunkUnloaded(chunk.getWorld().getName(), chunk.getX(), chunk.getZ());
    }

    public void applyToAllWorlds() {
        onGlobal(() -> {
            for (World world : plugin.getServer().getWorlds()) {
                applyGamerules(world);
            }
        });
    }

    /** 对当前在线的所有玩家重新应用视距上限（重载时使用）。 */
    public void applyViewCapToAll() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            applyViewCap(player);
        }
    }

    /** 在全局区域线程上执行（已在该线程则立即执行；Paper 主线程同样视为全局线程）。 */
    private void onGlobal(Runnable task) {
        if (Bukkit.isGlobalTickThread()) {
            task.run();
        } else {
            Bukkit.getGlobalRegionScheduler().run(plugin, t -> task.run());
        }
    }

    private void applyGamerules(World world) {
        PluginConfig c = plugin.cfg();
        applyRule(world, GameRule.DO_FIRE_TICK, c.isDoFireTick());
        applyRule(world, GameRule.DO_WEATHER_CYCLE, c.isDoWeatherCycle());
        applyRule(world, GameRule.DO_DAYLIGHT_CYCLE, c.isDoDaylightCycle());
        // randomTickSpeed 永不修改（红线）。
    }

    private void applyRule(World world, GameRule<Boolean> rule, boolean configValue) {
        String key = world.getName() + ":" + rule.getName();
        if (!configValue) {
            // 只在首次由本插件接管时保存外部原值，避免 reload 覆盖备份。
            originalRules.putIfAbsent(key, world.getGameRuleValue(rule));
            if (!Boolean.FALSE.equals(world.getGameRuleValue(rule))) {
                world.setGameRule(rule, false);
            }
        } else {
            Boolean original = originalRules.remove(key);
            if (original != null) {
                // 配置改回 true 时恢复插件接管前的实际值，而不是强行写 true。
                world.setGameRule(rule, original);
            }
        }
        // configValue=true 且本插件从未修改过 → 保持原版，不干预
    }

    private void applyViewCap(Player player) {
        // 视距属于玩家实体状态：读写分发到玩家所属区域线程
        // （EntityScheduler.run 在已处于所属线程时立即执行）。
        player.getScheduler().run(plugin, task -> applyViewCapDirect(player), null);
    }

    private void applyViewCapDirect(Player player) {
        PluginConfig c = plugin.cfg();
        if (!c.isViewDistanceCapEnabled()) {
            return;
        }
        int cap = c.getViewDistanceCapMax();
        if (player.getClientViewDistance() > cap) {
            player.setViewDistance(cap);
        }
    }
}

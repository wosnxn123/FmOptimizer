package dev.fm.optimizer.task;

import java.util.HashMap;
import java.util.Map;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.util.EntityCensus;
import dev.fm.optimizer.util.Tps;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

/**
 * 只读监控任务：TPS / 世界实体数采样与告警，绝不清理任何东西。
 *
 * <p>Folia / Paper 双兼容：只用全局线程安全的 API，不读 currentTick、不传送、不碰区域 / 实体。</p>
 *
 * <p>告警限速：每类告警首次触发立即输出，之后在超阈值期间每 10 个采样一次，避免刷屏。
 * 实体告警附带实体构成 Top 5；物品实体按 {@code monitoring.item-entity-warn-threshold}
 * 独立阈值周期性扫描（每 6 个采样一次，避免每采样都全量遍历）。</p>
 *
 * <p>当 {@code monitoring.broadcast-to-admins} 开启时，告警会同时广播给持有
 * {@code fmopt.alerts} 权限的在线玩家（经各玩家自己的调度器分发，Folia 安全）。</p>
 */
public final class MonitoringTask implements Runnable {

    /** 物品实体周期全扫描间隔（采样次数）：6 × 采样间隔 ≈ 默认 60 秒。 */
    private static final int ITEM_SCAN_EVERY_SAMPLES = 6;

    private final FmOptimizerPlugin plugin;
    private int lowTpsStreak = 0;
    private int itemScanCountdown = ITEM_SCAN_EVERY_SAMPLES;
    /** 每世界告警连续采样计数（键："世界名/entity" 或 "世界名/item"），用于限速。 */
    private final Map<String, Integer> alertStreaks = new HashMap<>();

    public MonitoringTask(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void run() {
        PluginConfig c = plugin.cfg();

        // TPS 告警：首次立即提示，之后在低于阈值期间每 10 个采样提示一次（避免日志刷屏）
        double tps1m = Tps.tps1m();
        if (tps1m < c.getTpsWarnThreshold()) {
            lowTpsStreak++;
            if (lowTpsStreak == 1 || lowTpsStreak % 10 == 0) {
                warn("TPS 告警：1 分钟 TPS " + Tps.fmt(tps1m)
                        + " 低于阈值 " + Tps.fmt(c.getTpsWarnThreshold()));
            }
        } else {
            if (lowTpsStreak >= 3) {
                plugin.getLogger().info("TPS 恢复：1 分钟 TPS " + Tps.fmt(tps1m)
                        + " 已回到 " + Tps.fmt(c.getTpsWarnThreshold()) + " 以上。");
            }
            lowTpsStreak = 0;
        }

        // 世界实体告警 + 周期性物品实体扫描
        itemScanCountdown--;
        boolean itemScanDue = itemScanCountdown <= 0;
        if (itemScanDue) {
            itemScanCountdown = ITEM_SCAN_EVERY_SAMPLES;
        }

        for (World world : Bukkit.getWorlds()) {
            long entities = world.getEntityCount();
            boolean entityOver = entities > c.getEntityWarnThreshold();
            boolean itemScan = itemScanDue && c.getItemEntityWarnThreshold() > 0;

            Map<EntityType, Integer> byType = (entityOver || itemScan)
                    ? EntityCensus.countByType(world) : null;

            if (entityOver) {
                String key = world.getName() + "/entity";
                int streak = alertStreaks.merge(key, 1, Integer::sum);
                if (streak == 1 || streak % 10 == 0) {
                    warn("实体数告警：世界 " + world.getName() + " 实体数 " + entities
                            + " 超过阈值 " + c.getEntityWarnThreshold()
                            + "，主要构成：" + EntityCensus.topTypes(byType, 5));
                }
            } else {
                alertStreaks.remove(world.getName() + "/entity");
            }

            if (itemScan) {
                int items = byType.getOrDefault(EntityType.ITEM, 0);
                if (items > c.getItemEntityWarnThreshold()) {
                    String key = world.getName() + "/item";
                    int streak = alertStreaks.merge(key, 1, Integer::sum);
                    if (streak == 1 || streak % 10 == 0) {
                        warn("物品实体告警：世界 " + world.getName() + " 掉落物品实体 " + items
                                + " 超过阈值 " + c.getItemEntityWarnThreshold()
                                + "（检查大量掉落 / 漏斗溢出 / 自动收集装置）");
                    }
                } else {
                    alertStreaks.remove(world.getName() + "/item");
                }
            }
        }
    }

    /** 控制台告警 + 可选的管理员在线广播。 */
    private void warn(String message) {
        plugin.getLogger().warning(message);
        if (!plugin.cfg().isBroadcastToAdmins()) {
            return;
        }
        Component alert = Component.text("⚠ [FmOptimizer] " + message, NamedTextColor.RED);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("fmopt.alerts")) {
                player.getScheduler().run(plugin, t -> player.sendMessage(alert), null);
            }
        }
    }
}

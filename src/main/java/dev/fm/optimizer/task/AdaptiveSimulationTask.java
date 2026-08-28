package dev.fm.optimizer.task;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.util.Tps;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * 按 TPS 动态调整玩家模拟距离（默认关闭）。
 *
 * <p>仅影响玩家周围实体 tick 范围；强制加载区块不受影响（仍正常 tick），
 * 因此对区块加载器农场安全。目标值始终钳制在配置的 [min, max] 内。</p>
 *
 * <p>线程模型：任务本体运行在全局区域线程；模拟距离属于玩家实体状态，
 * 读写必须在该玩家所属区域线程执行，因此对每个玩家通过
 * {@code player.getScheduler().run(...)} 分发（已在其所属线程时立即执行）。</p>
 */
public final class AdaptiveSimulationTask {

    private final FmOptimizerPlugin plugin;
    private int runCount = 0;

    public AdaptiveSimulationTask(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
    }

    public void run() {
        PluginConfig c = plugin.cfg();

        double tps = Tps.tps1m();
        int min = c.getAdaptiveSimulationMin();
        int max = c.getAdaptiveSimulationMax();
        // TPS 20 → max；每掉 0.5 TPS 减 1 格；下限 min
        int target = Math.max(min, Math.min(max, max - (int) Math.round((20.0 - tps) * 2)));
        // 目标值缓存为 volatile 快照，供 PlaceholderAPI 异步线程读取（在降频跳帧之前更新）。
        plugin.noteSimDistanceTarget(target);

        if (++runCount % Tps.runInterval(c.isDynamicPeriod()) != 0) {
            return;
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            // 玩家实体状态只能在其所属区域线程修改；
            // EntityScheduler.run 在已处于所属线程时会立即执行。
            player.getScheduler().run(plugin, task -> adjust(player, target), null);
        }
    }

    private void adjust(Player player, int target) {
        try {
            if (player.getSimulationDistance() != target) {
                player.setSimulationDistance(target);
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 玩家正在登出、或目标距离超出该玩家视距/服务器上限等竞态：跳过该玩家，
            // 不让异常中断整个任务。
            plugin.getLogger().fine("调整模拟距离失败（玩家可能正在登出或距离超限）：" + e.getMessage());
        }
    }
}

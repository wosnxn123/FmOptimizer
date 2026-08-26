package dev.fm.optimizer.task;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.util.Tps;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Item;
import org.bukkit.inventory.ItemStack;

import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 掉落物 / 经验球合并（默认关闭，且受红线门控）。
 *
 * <p>这是本插件唯一可能「移除实体」的模块，因此：</p>
 * <ul>
 *   <li>默认关闭；</li>
 *   <li>必须显式将 {@code safety.forbid-entity-removal} 设为 false 才能启用；</li>
 *   <li>跳过水流中 / 漏斗上方的物品，跳过实体过多的区块（安全阀）。</li>
 * </ul>
 *
 * <p>线程模型：全局区域线程只做无门控的只读扫描（世界列表、已加载区块、
 * 区块实体数）；真正的实体读写（含方块读取的漏斗检查）按区块分发到
 * 该区块所属区域线程执行。合并目标用 {@code isOwnedByCurrentRegion} 过滤，
 * 保证从不在非所属线程修改其它区域的实体。</p>
 */
public final class MergeTask {

    /** 经验球单球价值上限（原版经验球合并上限，避免生成超大经验球）。 */
    private static final int XP_ORB_MAX_VALUE = 247;
    /** 安全阀：实体过多的区块跳过，避免本任务自身造成压力。 */
    private static final int CHUNK_ENTITY_CAP = 400;
    /** 合并模块即使显式开启，也限制每轮扫描与写入预算。 */
    private static final int MAX_CHUNKS_PER_RUN = 64;
    private static final int MAX_MERGES_PER_RUN = 128;

    private final FmOptimizerPlugin plugin;
    private int runCount = 0;
    /** 跨区域任务共享的合并预算（区域任务并发扣减）。 */
    private final AtomicInteger mergesRemaining = new AtomicInteger();

    public MergeTask(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
    }

    public void run() {
        PluginConfig c = plugin.cfg();
        if (++runCount % Tps.runInterval(c.isDynamicPeriod()) != 0) {
            return;
        }
        boolean itemMerge = c.isItemMergeEnabled();
        boolean xpMerge = c.isXpMergeEnabled();
        if (!itemMerge && !xpMerge) {
            return;
        }
        int chunksRemaining = MAX_CHUNKS_PER_RUN;
        mergesRemaining.set(MAX_MERGES_PER_RUN);
        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                if (chunksRemaining-- <= 0 || mergesRemaining.get() <= 0) {
                    return;
                }
                if (chunk.getEntities().length > CHUNK_ENTITY_CAP) {
                    continue;
                }
                // 实体读写必须在该区块所属区域线程执行（Folia）；Paper 上为立即执行。
                Bukkit.getRegionScheduler().run(plugin, chunkCenter(world, chunk),
                        task -> mergeChunk(chunk, c, itemMerge, xpMerge));
            }
        }
    }

    private static Location chunkCenter(World world, Chunk chunk) {
        return new Location(world, (chunk.getX() << 4) + 8, 0.0, (chunk.getZ() << 4) + 8);
    }

    private void mergeChunk(Chunk chunk, PluginConfig c, boolean itemMerge, boolean xpMerge) {
        if (itemMerge) {
            mergeItems(chunk, c);
        }
        if (xpMerge && mergesRemaining.get() > 0) {
            mergeXp(chunk, c);
        }
    }

    private void mergeItems(Chunk chunk, PluginConfig c) {
        double radius = c.getItemMergeRadius();
        boolean skipWater = c.isItemMergeSkipInWater();
        boolean skipHopper = c.isItemMergeSkipAboveHopper();

        for (Entity entity : chunk.getEntities()) {
            if (!(entity instanceof Item item)) {
                continue;
            }
            // 本轮循环里被合并移除的实体仍留在 chunk.getEntities() 快照中，
            // 若继续用已移除实体去吸收其它物品，会把后者的掉落物凭空吞掉（数据丢失）。
            if (!item.isValid()) {
                continue;
            }
            // 区块处于区域边界时，个别实体可能属于相邻区域：跳过，
            // 等下一轮由其所属区域处理（绝不在非所属线程修改实体）。
            if (!Bukkit.isOwnedByCurrentRegion(item)) {
                continue;
            }
            if (skipWater && item.isInWater()) {
                continue;
            }
            if (skipHopper && isAboveHopper(item)) {
                continue;
            }
            Collection<Entity> nearby = item.getWorld().getNearbyEntities(
                    item.getLocation(), radius, radius, radius,
                    e -> e instanceof Item other
                            && !other.equals(item)
                            && other.isValid()
                            && Bukkit.isOwnedByCurrentRegion(other)
                            && (!skipWater || !other.isInWater())
                            && (!skipHopper || !isAboveHopper(other)));
            if (nearby.isEmpty()) {
                continue;
            }
            Entity targetEntity = nearby.iterator().next();
            if (!(targetEntity instanceof Item target)) {
                continue;
            }
            ItemStack a = item.getItemStack();
            ItemStack b = target.getItemStack();
            if (!a.isSimilar(b)) {
                continue;
            }
            int max = a.getMaxStackSize();
            if (a.getAmount() >= max) {
                continue;
            }
            int add = Math.min(b.getAmount(), max - a.getAmount());
            if (add <= 0) {
                continue;
            }
            a.setAmount(a.getAmount() + add);
            item.setItemStack(a);
            if (b.getAmount() - add <= 0) {
                target.remove();
            } else {
                b.setAmount(b.getAmount() - add);
                target.setItemStack(b);
            }
            if (mergesRemaining.decrementAndGet() <= 0) {
                return;
            }
        }
    }

    private void mergeXp(Chunk chunk, PluginConfig c) {
        double radius = c.getXpMergeRadius();
        for (Entity entity : chunk.getEntities()) {
            if (!(entity instanceof ExperienceOrb orb)) {
                continue;
            }
            // 同 mergeItems：跳过本轮已移除的经验球，避免吞掉其它经验球（数据丢失）。
            if (!orb.isValid()) {
                continue;
            }
            // 同 mergeItems：不跨所属区域修改实体。
            if (!Bukkit.isOwnedByCurrentRegion(orb)) {
                continue;
            }
            Collection<Entity> nearby = orb.getWorld().getNearbyEntities(
                    orb.getLocation(), radius, radius, radius,
                    e -> e instanceof ExperienceOrb other
                            && !other.equals(orb)
                            && other.isValid()
                            && Bukkit.isOwnedByCurrentRegion(other));
            if (nearby.isEmpty()) {
                continue;
            }
            if (!(nearby.iterator().next() instanceof ExperienceOrb target)) {
                continue;
            }
            int sum = orb.getExperience() + target.getExperience();
            if (sum > XP_ORB_MAX_VALUE) {
                continue;
            }
            orb.setExperience(sum);
            target.remove();
            if (mergesRemaining.decrementAndGet() <= 0) {
                return;
            }
        }
    }

    private boolean isAboveHopper(Item item) {
        return item.getLocation().getBlock().getRelative(BlockFace.DOWN).getType() == Material.HOPPER;
    }
}

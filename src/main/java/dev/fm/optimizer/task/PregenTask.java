package dev.fm.optimizer.task;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.util.EntityCensus;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 预生成辅助：以 spawn 为中心，逐 tick 限速生成区块。
 *
 * <p>永远跳过强制加载（区块加载器）区块与玩家附近区块；完成后按配置
 * 安全卸载（同样跳过加载器/玩家附近，且卸载阶段也分 tick 限速，
 * 避免大半径时单 tick 冻结）。不改任何机制语义，只是把区块生成提前做好，
 * 减少玩家探索时的卡顿。</p>
 *
 * <p>线程模型：任务本体运行在全局区域线程（Paper 上为主线程），因此：</p>
 * <ul>
 *   <li>生成不使用阻塞式 {@code loadChunk} / {@code isChunkGenerated}（二者内部都会对区块
 *       任务 {@code join()}：在全局区域线程上调用，前者抛异常、后者永久阻塞），改为
 *       {@code getChunkAtAsync} 异步生成请求（对已生成区块立即完成，无需预检）；
 *       {@code inflight} 归零后才允许进入卸载阶段，保证语义与阻塞版一致。</li>
 *   <li>卸载阶段用 {@code getChunkAt(x, z, false)}（懒取，不做区域门控）获取区块句柄，
 *       强加载检查用全局线程安全的 {@code isChunkForceLoaded(x, z)}；方块实体检查与最终卸载
 *       决策派发到所属区域线程执行（{@code getTileEntities} 要求所属区域线程，调度器入队
 *       挂 task_queue_ticket 保证执行）。</li>
 *   <li>{@code done}/{@code inflight}/{@code unloaded}/{@code unloadInflight} 为原子量：回调运行在
 *       所属区域线程，与全局线程的进度读取并发。</li>
 * </ul>
 */
public final class PregenTask {

    /** 卸载阶段每 tick 处理的区块数上限，避免大半径时单 tick 冻结。 */
    private static final long UNLOAD_CHECKS_PER_TICK = 128;

    /** 生电相关方块实体所在区块永不由预生成任务主动卸载。 */
    private static final Set<Material> TICKING_TILE_TYPES = new HashSet<>();

    static {
        TICKING_TILE_TYPES.add(Material.HOPPER);
        TICKING_TILE_TYPES.add(Material.SPAWNER);
        TICKING_TILE_TYPES.add(Material.TRIAL_SPAWNER);
        TICKING_TILE_TYPES.add(Material.VAULT);
        TICKING_TILE_TYPES.add(Material.PISTON);
        TICKING_TILE_TYPES.add(Material.STICKY_PISTON);
        TICKING_TILE_TYPES.add(Material.PISTON_HEAD);
        TICKING_TILE_TYPES.add(Material.DISPENSER);
        TICKING_TILE_TYPES.add(Material.DROPPER);
        TICKING_TILE_TYPES.add(Material.FURNACE);
        TICKING_TILE_TYPES.add(Material.BLAST_FURNACE);
        TICKING_TILE_TYPES.add(Material.SMOKER);
        TICKING_TILE_TYPES.add(Material.BREWING_STAND);
        TICKING_TILE_TYPES.add(Material.BEACON);
        TICKING_TILE_TYPES.add(Material.CONDUIT);
    }

    private final FmOptimizerPlugin plugin;
    private final World world;
    private final int centerX;
    private final int centerZ;
    private final int radiusChunks;
    private final int blocksPerTick;
    private final long side;
    private final long total;

    /** 仅在所属区域线程写入、全局线程读取的游标（任务体本身由全局调度器串行执行）。 */
    private long index = 0;
    private final AtomicLong done = new AtomicLong();
    /** 已提交但尚未完成的异步生成请求数；归零后才进入卸载阶段。 */
    private final AtomicInteger inflight = new AtomicInteger();
    private int lastReportedPercent = -1;

    /** 任务是否完全结束（含卸载阶段）。 */
    private boolean finished = false;
    /** 是否正在执行卸载阶段。 */
    private boolean unloading = false;
    /** 卸载阶段线性游标。 */
    private long unloadIndex = 0;
    /** 已卸载区块数（所属区域线程回调写入，全局线程读取）。 */
    private final AtomicLong unloaded = new AtomicLong();
    /** 已派发所属区域线程但未完成的卸载决策数；为零且游标耗尽才可收尾。 */
    private final AtomicInteger unloadInflight = new AtomicInteger();

    /** 调度句柄：由插件在 runAtFixedRate 之后注入，用于任务自取消。 */
    private ScheduledTask handle;

    public PregenTask(FmOptimizerPlugin plugin, World world, int radiusChunks) {
        this.plugin = plugin;
        this.world = world;
        this.centerX = world.getSpawnLocation().getBlockX() >> 4;
        this.centerZ = world.getSpawnLocation().getBlockZ() >> 4;
        this.radiusChunks = Math.max(1, radiusChunks);
        this.blocksPerTick = Math.max(1, plugin.cfg().getPregenBlocksPerTick());
        this.side = (long) this.radiusChunks * 2 + 1;
        this.total = this.side * this.side;
    }

    public void setHandle(ScheduledTask handle) {
        this.handle = handle;
    }

    /** 取消本任务的调度（首次执行有 1 秒延迟，注入句柄必定早于首次运行）。 */
    public void cancelTask() {
        if (handle != null) {
            handle.cancel();
        }
    }

    public World getWorld() {
        return world;
    }

    public long getTotal() {
        return total;
    }

    public long getDone() {
        return done.get();
    }

    public long getIndex() {
        return index;
    }

    public void run() {
        if (finished && !unloading) {
            return;
        }
        // 世界被卸载等异常情况：直接终止（不执行卸载阶段）
        if (Bukkit.getWorld(world.getUID()) == null) {
            plugin.getLogger().warning("预生成：世界 " + world.getName() + " 已不可用，任务终止。");
            finished = true;
            plugin.onPregenFinished(this);
            cancelTask();
            return;
        }

        if (unloading) {
            runUnloadPhase();
            return;
        }

        // ========== 生成阶段 ==========
        PluginConfig c = plugin.cfg();
        boolean skipPlayers = c.isPregenSkipWithPlayers();
        boolean skipForce = c.isPregenSkipForceLoaded();
        long side = this.side;

        for (int i = 0; i < blocksPerTick && index < total; i++, index++) {
            int dx = (int) (index % side) - radiusChunks;
            int dz = (int) (index / side) - radiusChunks;
            int x = centerX + dx;
            int z = centerZ + dz;

            if (skipForce && isForceLoaded(x, z)) {
                done.incrementAndGet();
                continue;
            }
            if (skipPlayers && hasPlayerNear(x, z)) {
                done.incrementAndGet();
                continue;
            }
            // 异步生成（Folia 安全）：绝不用阻塞式 loadChunk / isChunkGenerated——二者内部都会
            // join() 区块任务，在全局区域线程上调用会永久阻塞（触发 Folia watchdog）。
            // getChunkAtAsync 对已生成区块会立即完成，重复提交无害，故无需预检是否已生成。
            // 完成回调在该区块所属区域线程执行，仅扣减计数器。
            inflight.incrementAndGet();
            try {
                world.getChunkAtAsync(x, z, true, false).whenComplete((chunk, ex) -> {
                    inflight.decrementAndGet();
                    if (ex != null) {
                        plugin.getLogger().fine("预生成：区块 [" + x + ", " + z + "] 异步生成失败：" + ex);
                    }
                });
            } catch (RuntimeException ex) {
                inflight.decrementAndGet();
                plugin.getLogger().warning("预生成：提交区块 [" + x + ", " + z + "] 生成请求失败：" + ex);
            }
            done.incrementAndGet();
        }

        int percent = (int) (done.get() * 100 / total);
        if (percent >= 0 && percent != lastReportedPercent && percent % 10 == 0) {
            plugin.getLogger().info(String.format(
                    "预生成 %s：%d / %d 区块 (%d%%)", world.getName(), done.get(), total, percent));
            lastReportedPercent = percent;
        }

        // 所有生成请求都已提交且全部完成后，才进入卸载阶段
        // （等价于阻塞式 loadChunk 版本「游标到末尾即全部生成完毕」的语义）。
        if (index >= total && inflight.get() == 0) {
            beginUnloadPhase();
        }
    }

    /** 生成阶段完成，开始卸载阶段（分 tick 执行）。 */
    private void beginUnloadPhase() {
        // 生成游标已到末尾；保留 finished=false 以便后续 tick 执行卸载阶段。
        // 只有卸载完成（或异常终止）后才标记 finished，避免 run() 提前 return。
        plugin.getLogger().info(String.format("预生成完成：%s 共 %d 区块。", world.getName(), total));

        if (!plugin.cfg().isPregenUnloadAfter()) {
            plugin.onPregenFinished(this);
            cancelTask();
            return;
        }

        plugin.getLogger().info("开始安全卸载预生成区块（每 tick 处理 " + UNLOAD_CHECKS_PER_TICK + " 区块，跳过强制加载/玩家附近）...");
        unloading = true;
        unloadIndex = 0;
        unloaded.set(0);
    }

    /** 卸载阶段：每 tick 处理 UNLOAD_CHECKS_PER_TICK 个区块。 */
    private void runUnloadPhase() {
        long limit = Math.min(unloadIndex + UNLOAD_CHECKS_PER_TICK, total);
        for (; unloadIndex < limit; unloadIndex++) {
            int dx = (int) (unloadIndex % side) - radiusChunks;
            int dz = (int) (unloadIndex / side) - radiusChunks;
            int x = centerX + dx;
            int z = centerZ + dz;

            if (!world.isChunkLoaded(x, z)) {
                continue;
            }
            // 全局线程安全的强制加载 / 插件 ticket 检查（不需要区块句柄）
            if (isForceLoaded(x, z) || !world.getPluginChunkTickets(x, z).isEmpty()) {
                continue;
            }
            if (hasPlayerNear(x, z)) {
                continue;
            }
            // 方块实体读取要求区块所属区域线程：检查与最终卸载请求一并派发到区域线程
            Chunk chunk = world.getChunkAt(x, z, false);
            if (chunk == null) {
                continue;
            }
            unloadInflight.incrementAndGet();
            Bukkit.getRegionScheduler().execute(plugin, world, x, z, () -> {
                try {
                    if (!world.isChunkLoaded(x, z) || chunk.getEntities().length > 0) {
                        return;
                    }
                    if (EntityCensus.containsTickingTile(chunk, TICKING_TILE_TYPES)) {
                        return;
                    }
                    world.unloadChunkRequest(x, z);
                    unloaded.incrementAndGet();
                } finally {
                    unloadInflight.decrementAndGet();
                }
            });
        }

        if (unloadIndex >= total && unloadInflight.get() == 0) {
            plugin.getLogger().info("预生成区块安全卸载完成：共卸载 " + unloaded.get() + " 区块（跳过强制加载 / 玩家附近）。");
            plugin.onPregenFinished(this);
            cancelTask();
        }
    }

    private boolean isForceLoaded(int x, int z) {
        // 只有已加载的区块才可能是强制加载的；未生成/未加载的区块不可能被强制加载
        return world.isChunkLoaded(x, z) && world.isChunkForceLoaded(x, z);
    }

    private boolean hasPlayerNear(int x, int z) {
        for (Player player : world.getPlayers()) {
            int dx = (player.getLocation().getBlockX() >> 4) - x;
            int dz = (player.getLocation().getBlockZ() >> 4) - z;
            if (dx * dx + dz * dz <= 4) { // 玩家 2 区块内
                return true;
            }
        }
        return false;
    }
}

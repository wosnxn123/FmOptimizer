package dev.fm.optimizer.task;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.util.EntityCensus;
import dev.fm.optimizer.util.Tps;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 智能卸载：仅在绝对安全的条件下卸载空区块。
 *
 * <p>永不卸载：强制加载（区块加载器）区块、出生点区块、玩家视距内区块、
 * 含漏斗/刷怪笼/活塞等 tick 方块实体的区块。区块需先满足条件并等待
 * {@code delay-ticks} 后才被卸载。使用 Paper 的 {@code unloadChunkRequest}
 * 异步安全卸载，数据始终保存。</p>
 *
 * <p>线程模型：运行于全局区域线程（Paper 上等价主线程）。所用 API 均可在全局
 * 线程安全调用：{@code Chunk.isLoaded()}（委托 isChunkLoaded）、
 * {@code Chunk.isForceLoaded()}（全局线程门控）、{@code getPluginChunkTickets}、
 * {@code getClientViewDistance}、{@code unloadChunkRequest}。方块实体读取
 * （{@code getTileEntities}）要求区块所属区域线程，故最终卸载判定经 RegionScheduler
 * 派发到所属区域线程执行（调度器入队会挂 task_queue_ticket，保证任务执行）。</p>
 */
public final class SmartUnloadTask {

    /** 视为「tick 方块实体」的类型：含这些的区块一律不主动卸载（生电安全）。 */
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
        TICKING_TILE_TYPES.add(Material.END_GATEWAY);
        TICKING_TILE_TYPES.add(Material.STRUCTURE_BLOCK);
        TICKING_TILE_TYPES.add(Material.JIGSAW);
        TICKING_TILE_TYPES.add(Material.COMMAND_BLOCK);
        TICKING_TILE_TYPES.add(Material.CHAIN_COMMAND_BLOCK);
        TICKING_TILE_TYPES.add(Material.REPEATING_COMMAND_BLOCK);
    }

    /** 每轮最多扫描的候选区块数（防止本任务自身拖慢服务器）。 */
    private static final int MAX_SCAN_PER_RUN = 500;

    /** 跟踪表清理间隔（毫秒）：等价 6000 tick（5 分钟）。 */
    private static final long CLEANUP_INTERVAL_MS = 6000L * 50L;

    /** 卸载挂起兜底超时（毫秒）：超过该时长仍未确认卸载则丢弃记录，让区块重新参与评估。 */
    private static final long PENDING_TIMEOUT_MS = 60_000L;

    private final FmOptimizerPlugin plugin;
    /**
     * 区块 → 首次满足卸载条件的时刻。全局区域线程写入，区块所属区域线程在
     * ChunkUnloadEvent 经 {@link #onChunkUnloaded} 移除，故用线程安全集合。
     */
    private final Map<String, Long> eligibleSince = new ConcurrentHashMap<>();
    /**
     * 已派发卸载、但尚未确认实际卸载的区块（值 = 派发时刻）。
     * Paper 的 delay-chunk-unloads-by 窗口内区块仍显示已加载，若无此表会被
     * 每轮重复派发（重复「已卸载」日志）。由 ChunkUnloadEvent 移除，并以
     * {@link #PENDING_TIMEOUT_MS} 超时兜底，防止单次事件缺失导致区块被永久跳过。
     */
    private final Map<String, Long> pendingUnloads = new ConcurrentHashMap<>();
    private int runCount = 0;
    private long lastCleanupMs = 0L;

    public SmartUnloadTask(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * 区块实际卸载后（ChunkUnloadEvent）由监听器回调，清除该区块的跟踪状态。
     * 在区块所属区域线程触发；两张表均为线程安全集合。
     */
    public void onChunkUnloaded(String worldName, int cx, int cz) {
        String key = worldName + "," + cx + "," + cz;
        eligibleSince.remove(key);
        pendingUnloads.remove(key);
    }

    public void run() {
        PluginConfig c = plugin.cfg();
        if (++runCount % Tps.runInterval(c.isDynamicPeriod()) != 0) {
            return;
        }

        int unloadBudget = c.getMaxUnloadsPerRun();
        int scanned = 0;
        // Folia 全局区域线程无「当前 tick 区域」，Bukkit.getCurrentTick() 会抛
        // IllegalStateException；改用单调毫秒时钟，delay（tick 配置）按 50ms/tick 换算。
        long now = System.currentTimeMillis();

        for (World world : Bukkit.getWorlds()) {
            if (unloadBudget <= 0) {
                break;
            }
            for (Chunk chunk : world.getLoadedChunks()) {
                if (unloadBudget <= 0 || scanned >= MAX_SCAN_PER_RUN) {
                    break;
                }
                scanned++;
                if (tryUnload(world, chunk, now, c)) {
                    unloadBudget--;
                }
            }
        }

        // 挂起卸载核对：条目正常由 ChunkUnloadEvent 移除；此处对已卸载或超时
        // 的条目兜底清理，防止残留状态让某个区块被永久跳过。
        for (Map.Entry<String, Long> pending : pendingUnloads.entrySet()) {
            String key = pending.getKey();
            int ci = key.lastIndexOf(',');
            int wi = key.lastIndexOf(',', ci - 1);
            World pendingWorld = Bukkit.getWorld(key.substring(0, wi));
            if (pendingWorld == null
                    || !pendingWorld.isChunkLoaded(
                            Integer.parseInt(key.substring(wi + 1, ci)),
                            Integer.parseInt(key.substring(ci + 1)))) {
                pendingUnloads.remove(key);
            } else if (now - pending.getValue() > PENDING_TIMEOUT_MS) {
                pendingUnloads.remove(key);
                eligibleSince.remove(key);
            }
        }

        // 跟踪表防膨胀：超限且距上次清理足够久时清空重建（仅影响卸载延迟记忆，无副作用）
        if (eligibleSince.size() > 4096 && now - lastCleanupMs > CLEANUP_INTERVAL_MS) {
            eligibleSince.clear();
            lastCleanupMs = now;
        }
    }

    private boolean tryUnload(World world, Chunk chunk, long now, PluginConfig c) {
        if (!chunk.isLoaded()) {
            return false;
        }
        int cx = chunk.getX();
        int cz = chunk.getZ();
        String key = world.getName() + "," + cx + "," + cz;

        // 任一保护条件不满足 → 清除资格记忆，保证 delay 统计的是「连续满足」时长
        boolean protectedChunk =
                // 1) 强制加载（区块加载器）→ 永不卸载
                (c.isNeverUnloadForceLoaded() && chunk.isForceLoaded())
                // 1.5) 其它插件持有的区块 ticket（addPluginChunkTicket，区块加载器）→ 永不卸载。
                //      isForceLoaded() 不覆盖 plugin ticket，但 unloadChunkRequest 对带 ticket 的
                //      区块实际无效；这里显式跳过，避免与其它插件的区块加载器冲突。
                || !chunk.getPluginChunkTickets().isEmpty()
                // 2) 出生点区块保护（防止与服务器出生点加载逻辑冲突）
                || isNearSpawn(world, cx, cz)
                // 3) 玩家视距内 → 不卸载
                || hasPlayerNear(world, cx, cz, c);
        // 4) 方块实体判定下放到所属区域线程的最终决策（见下方）
        if (protectedChunk) {
            eligibleSince.remove(key);
            pendingUnloads.remove(key);
            return false;
        }

        // 已派发卸载、等待完成：不重复派发（延迟卸载窗口内区块仍显示已加载）
        if (pendingUnloads.containsKey(key)) {
            return false;
        }

        // 该区块当前满足卸载条件：记录首次满足时间，连续满足 delay 后再卸载
        Long since = eligibleSince.get(key);
        if (since == null) {
            eligibleSince.put(key, now);
            return false;
        }
        if (now - since < c.getSmartUnloadDelayTicks() * 50L) {
            return false;
        }


        long idleMs = now - since;
        eligibleSince.remove(key);
        pendingUnloads.put(key, now);
        if (c.isNeverUnloadTickingBlockEntities()) {
            // 方块实体读取要求区块所属区域线程：最终判定派发到区域线程。
            // unloadChunkRequest 本身尊重玩家 / 强制加载票，派发到执行之间的状态漂移不会误卸载。
            Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
                if (chunk.isLoaded() && !EntityCensus.containsTickingTile(chunk, TICKING_TILE_TYPES)) {
                    if (world.unloadChunkRequest(cx, cz)) {
                        noteUnloaded(world, cx, cz, idleMs, c);
                    }
                }
            });
            return true;
        }
        // Paper 异步安全卸载（默认保存数据）；失败也无害（下轮扫描重新评估）
        if (world.unloadChunkRequest(cx, cz)) {
            noteUnloaded(world, cx, cz, idleMs, c);
        }
        return true;
    }

    /**
     * 卸载确认后的统一记账：计数恒累加（供 status 展示），日志按 {@code log-unloads} 开关输出。
     *
     * <p>可能在全局区域线程或区块所属区域线程被调用（见 {@link #tryUnload}），
     * 故计数落在插件侧的原子计数器上。</p>
     */
    private void noteUnloaded(World world, int cx, int cz, long idleMs, PluginConfig c) {
        plugin.noteChunkUnloaded();
        if (!c.isLogUnloads()) {
            return;
        }
        plugin.getLogger().info(String.format(
                "SmartUnload：已卸载区块 [%d, %d]（世界 %s，连续空闲 %.1f 秒）",
                cx, cz, world.getName(), idleMs / 1000.0));
    }

    private boolean hasPlayerNear(World world, int cx, int cz, PluginConfig c) {
        int minChunks = Math.max(2, c.getSmartUnloadMinDistanceBlocks() / 16);
        for (Player player : world.getPlayers()) {
            int viewChunks = Math.max(2, player.getClientViewDistance());
            int dist = Math.max(minChunks, viewChunks + 2);
            int dx = (player.getLocation().getBlockX() >> 4) - cx;
            int dz = (player.getLocation().getBlockZ() >> 4) - cz;
            if (dx * dx + dz * dz <= dist * dist) {
                return true;
            }
        }
        return false;
    }

    private boolean isNearSpawn(World world, int cx, int cz) {
        Location spawn = world.getSpawnLocation();
        int sx = spawn.getBlockX() >> 4;
        int sz = spawn.getBlockZ() >> 4;
        int dx = cx - sx;
        int dz = cz - sz;
        return dx * dx + dz * dz <= 9; // 出生点 3x3 区块
    }
}

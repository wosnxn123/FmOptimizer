package dev.fm.optimizer.util;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;

/**
 * 实体 / 方块实体统计（Folia 线程规则见各方法注释）。
 *
 * <p>实体聚合走 {@link Chunk#getEntities()}——任意线程可调用
 * （预生成卸载阶段、监控任务已在全局线程长期使用，零异常）；
 * {@link World#getEntities()} 的底层实现遍历全局实体索引，弃用。
 * 方块实体读取走 {@link Chunk#getTileEntities()}，其内部会材质化
 * {@code CraftBlockState} 并做 tick 线程断言，<b>只能在区块所属区域线程调用</b>，
 * 在全局区域线程调用会抛 {@code IllegalStateException}（2026-08-26 实测）。</p>
 */
public final class EntityCensus {

    private EntityCensus() {
    }

    /** 按类型统计世界全部已加载区块的实体（任意线程）。 */
    public static Map<EntityType, Integer> countByType(World world) {
        return countByType(world.getLoadedChunks());
    }

    /** 按实体类型统计给定区块集合（任意线程）。 */
    public static Map<EntityType, Integer> countByType(Chunk[] chunks) {
        Map<EntityType, Integer> counts = new EnumMap<>(EntityType.class);
        for (Chunk chunk : chunks) {
            mergeChunkEntities(chunk, counts);
        }
        return counts;
    }

    /** 将单个区块的实体并入给定计数表（任意线程）。 */
    public static void mergeChunkEntities(Chunk chunk, Map<EntityType, Integer> sink) {
        for (Entity entity : chunk.getEntities()) {
            sink.merge(entity.getType(), 1, Integer::sum);
        }
    }

    /**
     * 单个区块的方块实体数（useSnapshot=false，不做快照拷贝）。
     * <p><b>仅可在区块所属区域线程调用</b>，见类注释。</p>
     */
    public static int tileCount(Chunk chunk) {
        return chunk.getTileEntities(false).length;
    }

    /**
     * 区块是否含给定类型（tick 方块实体等）的方块实体。
     * <p><b>仅可在区块所属区域线程调用</b>，见类注释。</p>
     */
    public static boolean containsTickingTile(Chunk chunk, Set<Material> types) {
        for (BlockState state : chunk.getTileEntities(false)) {
            if (types.contains(state.getType())) {
                return true;
            }
        }
        return false;
    }

    /** 前 N 位实体类型字符串，如 "ITEM×502 ZOMBIE×120 PLAYER×3"。 */
    public static String topTypes(Map<EntityType, Integer> counts, int limit) {
        return counts.entrySet().stream()
                .sorted(Map.Entry.<EntityType, Integer>comparingByValue().reversed())
                .limit(limit)
                .map(e -> e.getKey().name() + "×" + e.getValue())
                .collect(Collectors.joining(" "));
    }
}

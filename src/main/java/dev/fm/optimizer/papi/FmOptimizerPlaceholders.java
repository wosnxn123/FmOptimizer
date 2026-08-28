package dev.fm.optimizer.papi;

import java.util.Locale;

import org.bukkit.OfflinePlayer;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.task.PregenTask;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;

/**
 * PlaceholderAPI 扩展：{@code %fmoptimizer_*%}，供 TAB 等插件直接显示
 * 插件的运行数据（MSPT / 优化档位 / 区块与实体总量 / 累计卸载 / 预生成进度等）。
 *
 * <p>异步安全：TAB 在异步线程刷新占位符，因此 {@link #onRequest} 只读
 * {@link FmOptimizerPlugin} 的 volatile 快照、{@code AtomicLong} 计数与
 * {@link PregenTask} 的原子进度，绝不触碰世界 / 实体 / 背包 API、不做 IO、不阻塞。
 * 快照由全局区域线程每 100 tick（5 秒）刷新
 * （见 {@code FmOptimizerPlugin#refreshPapiSnapshot()}）。</p>
 *
 * <p>未知参数返回 {@code null}（PAPI 约定）；任何异常兜底返回 {@code null}，
 * 绝不让占位符求值抛出异常。</p>
 */
public final class FmOptimizerPlaceholders extends PlaceholderExpansion {

    private final FmOptimizerPlugin plugin;

    public FmOptimizerPlaceholders(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String getIdentifier() {
        return "fmoptimizer";
    }

    @Override
    public String getAuthor() {
        return "Fm";
    }

    @Override
    public String getVersion() {
        return plugin.getDescription().getVersion();
    }

    /** /fmopt reload 与插件重载后保持注册，无需 PAPI 重新挂载。 */
    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        try {
            return switch (params.toLowerCase(Locale.ROOT)) {
                case "mspt" -> fmtMspt(plugin.getPapiMspt(), false);
                case "mspt_colored" -> fmtMspt(plugin.getPapiMspt(), true);
                case "mode" -> modeName(plugin.getPapiRunInterval());
                case "chunks" -> String.valueOf(plugin.getPapiLoadedChunks());
                case "entities" -> String.valueOf(plugin.getPapiEntities());
                case "unloaded_chunks" -> String.valueOf(plugin.getUnloadedChunks());
                case "simulation_distance" -> {
                    int target = plugin.getSimDistanceTarget();
                    yield target < 0 ? "-" : String.valueOf(target);
                }
                case "pregen_percent" -> pregenPercent();
                case "pregen_world" -> pregenWorld();
                default -> null;
            };
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * MSPT 文本：未采样（快照尚未刷新）返回 "-"。
     * 彩色变体按健康度着色：≤40ms 绿（满 TPS 有余量）、≤50ms 黄（满 TPS 临界）、更高红。
     */
    private static String fmtMspt(double mspt, boolean colored) {
        if (mspt < 0) {
            return "-";
        }
        String text = String.format(Locale.ROOT, "%.2f", mspt);
        if (!colored) {
            return text;
        }
        String color = mspt <= 40.0 ? "§a" : mspt <= 50.0 ? "§e" : "§c";
        return color + text;
    }

    /** 优化档位：与 {@code Tps.runInterval} 降频倍率一致（1 正常 / 2 节能 / 4 高负载）。 */
    private static String modeName(int runInterval) {
        return switch (runInterval) {
            case 2 -> "节能";
            case 4 -> "高负载";
            default -> "正常";
        };
    }

    private String pregenPercent() {
        PregenTask task = plugin.getActivePregen();
        if (task == null || task.getTotal() <= 0) {
            return "-";
        }
        return String.valueOf(task.getDone() * 100 / task.getTotal());
    }

    private String pregenWorld() {
        PregenTask task = plugin.getActivePregen();
        return task == null ? "-" : task.getWorld().getName();
    }
}

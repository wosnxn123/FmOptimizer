package dev.fm.optimizer.util;

import org.bukkit.Bukkit;

import java.util.Locale;

/**
 * TPS 读取与插件任务降频工具（仅影响本插件自身任务，不影响原版 tick）。
 */
public final class Tps {

    private Tps() {
    }

    /** 1 分钟 TPS（Paper API）。 */
    public static double tps1m() {
        double[] tps = Bukkit.getTPS();
        return tps != null && tps.length > 0 ? tps[0] : 20.0;
    }

    /** 1/5/15 分钟 TPS 数组（Paper API）。 */
    public static double[] tpsAll() {
        double[] tps = Bukkit.getTPS();
        return tps != null ? tps : new double[]{20.0, 20.0, 20.0};
    }

    /**
     * 插件任务降频倍率：TPS 健康(≥18)时 1，偏低(<18)时 2，很低(<16)时 4。
     * 动态周期开关关闭时恒为 1。
     *
     * @param dynamicPeriod 是否启用动态周期（来自配置 optimizations.tasks.dynamic-period）
     */
    public static int runInterval(boolean dynamicPeriod) {
        if (!dynamicPeriod) {
            return 1;
        }
        double t = tps1m();
        if (t <= 0) {
            return 1;
        }
        if (t >= 18.0) {
            return 1;
        }
        if (t >= 16.0) {
            return 2;
        }
        return 4;
    }

    public static String fmt(double tps) {
        return String.format(Locale.ROOT, "%.2f", tps);
    }
}

package dev.fm.optimizer.util;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;

/**
 * 输出文本工具：MiniMessage 解析 + TPS 着色 + 进度条。
 *
 * <p>MiniMessage 字符串仅用于静态文案；动态内容（世界名、数值）用
 * {@link Component#text} 拼接，避免特殊字符破坏解析。</p>
 */
public final class FmText {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private FmText() {
    }

    /** 解析静态 MiniMessage 文案。 */
    public static Component mm(String miniMessage) {
        return MM.deserialize(miniMessage);
    }

    /** 按健康度着色的 TPS 数值：≥19.5 绿、≥18.0 黄、更低红。 */
    public static Component tps(double value) {
        if (value >= 19.5) {
            return Component.text(Tps.fmt(value), NamedTextColor.GREEN);
        }
        if (value >= 18.0) {
            return Component.text(Tps.fmt(value), NamedTextColor.YELLOW);
        }
        return Component.text(Tps.fmt(value), NamedTextColor.RED);
    }

    /** 文本进度条，如 [██████░░░░]。 */
    public static String progressBar(long done, long total, int width) {
        int filled = total <= 0 ? 0 : (int) (done * width / total);
        filled = Math.max(0, Math.min(width, filled));
        StringBuilder sb = new StringBuilder(width + 2);
        sb.append('[');
        for (int i = 0; i < width; i++) {
            sb.append(i < filled ? '█' : '░');
        }
        return sb.append(']').toString();
    }
}

package dev.fm.optimizer.command;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.util.StringUtil;

import dev.fm.optimizer.FmOptimizerPlugin;
import dev.fm.optimizer.config.PluginConfig;
import dev.fm.optimizer.task.PregenTask;
import dev.fm.optimizer.util.EntityCensus;
import dev.fm.optimizer.util.FmText;
import dev.fm.optimizer.util.Tps;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;

/**
 * 统一命令：/fmopt status | reload | pregen | report | help（管理员专用）。
 *
 * <p>命令本身由伞权限 {@code fmopt.use} 门控（plugin.yml 声明，默认 op）：
 * 无权限的玩家被 Bukkit 视为命令不存在——/help 不列出、补全为空、手打按未知命令处理。
 * 各子命令再各自检查权限：fmopt.status / fmopt.reload / fmopt.pregen / fmopt.report
 * （均默认 op）。</p>
 *
 * <p>只读查询不传送、不加载区块。Folia 上命令在全局区域线程执行、Paper 上在主线程执行，
 * 两者等价，可直接调用。report 的方块实体读取只能在区块所属区域线程：
 * 按区块经 RegionScheduler 派发采集任务，所属区域线程上聚合，完成后统一渲染
 * （60 tick 超时兜底，区域被卸载时按已收集数据渲染）。</p>
 */
public final class FmOptCommand implements TabExecutor {

    /** 预生成半径上限（区块），超出则总区块数可能过大、任务过久。 */
    private static final int MAX_PREGEN_RADIUS_CHUNKS = 512;

    private final FmOptimizerPlugin plugin;

    public FmOptCommand(FmOptimizerPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sendHelp(sender);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "status":
                if (!sender.hasPermission("fmopt.status")) {
                    sender.sendMessage(noPermission("fmopt.status"));
                    return true;
                }
                sendStatus(sender);
                return true;
            case "reload":
                if (!sender.hasPermission("fmopt.reload")) {
                    sender.sendMessage(noPermission("fmopt.reload"));
                    return true;
                }
                plugin.reload();
                sender.sendMessage(FmText.mm("<green>配置已重载。</green>"));
                return true;
            case "pregen":
                return handlePregen(sender, args);
            case "report":
                if (!sender.hasPermission("fmopt.report")) {
                    sender.sendMessage(noPermission("fmopt.report"));
                    return true;
                }
                sendReport(sender);
                return true;
            default:
                sender.sendMessage(FmText.mm("<red>未知子命令：</red>")
                        .append(Component.text(args[0], NamedTextColor.RED)));
                sendHelp(sender);
                return true;
        }
    }

    private boolean handlePregen(CommandSender sender, String[] args) {
        if (!sender.hasPermission("fmopt.pregen")) {
            sender.sendMessage(noPermission("fmopt.pregen"));
            return true;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("stop")) {
            plugin.stopPregen();
            sender.sendMessage(FmText.mm("<green>已停止预生成。</green>"));
            return true;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("status")) {
            PregenTask task = plugin.getActivePregen();
            if (task == null) {
                sender.sendMessage(FmText.mm("<yellow>当前没有进行中的预生成。</yellow>"));
            } else {
                long done = task.getDone();
                long total = task.getTotal();
                sender.sendMessage(FmText.mm("<gold>预生成 </gold>")
                        .append(Component.text(task.getWorld().getName(), NamedTextColor.WHITE))
                        .append(Component.text(" " + FmText.progressBar(done, total, 10), NamedTextColor.GOLD))
                        .append(Component.text(String.format(" %d%% (%d/%d)",
                                total > 0 ? done * 100 / total : 0, done, total), NamedTextColor.GOLD)));
            }
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage(FmText.mm(
                    "<red>用法：/fmopt pregen <world> [radius] 或 /fmopt pregen stop</red>"));
            return true;
        }
        World world = Bukkit.getWorld(args[1]);
        if (world == null) {
            sender.sendMessage(FmText.mm("<red>找不到世界 </red>")
                    .append(Component.text(args[1], NamedTextColor.RED)));
            return true;
        }
        int radius;
        try {
            radius = args.length >= 3 ? Integer.parseInt(args[2]) : 500;
        } catch (NumberFormatException e) {
            sender.sendMessage(FmText.mm("<red>半径必须为正整数（单位：区块）。</red>"));
            return true;
        }
        if (radius <= 0 || radius > MAX_PREGEN_RADIUS_CHUNKS) {
            sender.sendMessage(FmText.mm(
                    "<red>半径必须在 1 到 " + MAX_PREGEN_RADIUS_CHUNKS + " 区块之间。</red>"));
            return true;
        }
        long side = (long) radius * 2L + 1L;
        long total;
        try {
            total = Math.multiplyExact(side, side);
        } catch (ArithmeticException ex) {
            sender.sendMessage(FmText.mm("<red>半径过大，已拒绝该预生成任务。</red>"));
            return true;
        }
        if (plugin.getActivePregen() != null) {
            sender.sendMessage(FmText.mm("<red>已有进行中的预生成，请先 /fmopt pregen stop。</red>"));
            return true;
        }
        plugin.startPregen(world, radius);
        sender.sendMessage(FmText.mm("<green>开始预生成 </green>")
                .append(Component.text(world.getName(), NamedTextColor.WHITE))
                .append(Component.text(String.format("，半径 %d 区块（共 %d 区块）", radius, total),
                        NamedTextColor.GREEN)));
        return true;
    }

    private void sendStatus(CommandSender sender) {
        double[] tps = Tps.tpsAll();
        double avgTickMs = Bukkit.getServer().getAverageTickTime();
        Runtime rt = Runtime.getRuntime();
        double usedGb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0 * 1024.0);
        double maxGb = rt.maxMemory() / (1024.0 * 1024.0 * 1024.0);

        sender.sendMessage(FmText.mm("<green><bold>◆ FmOptimizer 状态</bold></green>")
                .hoverEvent(HoverEvent.showText(FmText.mm(
                        "<gray>纯净优化：不清理实体、不修改红石时序、不降低刷怪上限</gray>"))));

        sender.sendMessage(FmText.mm("<gray>TPS </gray>")
                .append(FmText.tps(tps[0]))
                .append(FmText.mm("<dark_gray>/</dark_gray>"))
                .append(FmText.tps(tps[1]))
                .append(FmText.mm("<dark_gray>/</dark_gray>"))
                .append(FmText.tps(tps[2]))
                .append(FmText.mm("<dark_gray> (1m/5m/15m)</dark_gray>"))
                .append(FmText.mm("<gray> | 平均 tick </gray>"))
                .append(Component.text(String.format("%.2fms", avgTickMs), NamedTextColor.AQUA)));

        sender.sendMessage(FmText.mm("<gray>内存 </gray>")
                .append(Component.text(String.format("%.1fG/%.1fG", usedGb, maxGb), NamedTextColor.YELLOW))
                .append(FmText.mm("<gray> | 在线玩家 </gray>"))
                .append(Component.text(Bukkit.getOnlinePlayers().size(), NamedTextColor.WHITE)));

        for (World world : Bukkit.getWorlds()) {
            sender.sendMessage(FmText.mm("<gray>世界 </gray>")
                    .append(Component.text(world.getName(), NamedTextColor.WHITE))
                    .append(FmText.mm("<gray>: 实体 </gray>"))
                    .append(Component.text(world.getEntityCount(), NamedTextColor.YELLOW))
                    .append(FmText.mm("<gray> / 区块 </gray>"))
                    .append(Component.text(world.getLoadedChunks().length, NamedTextColor.YELLOW)));
        }

        PluginConfig c = plugin.cfg();
        sender.sendMessage(FmText.mm("<gray>智能卸载 </gray>")
                .append(c.isSmartUnloadEnabled()
                        ? FmText.mm("<green>开</green>")
                        : FmText.mm("<red>关</red>"))
                .append(FmText.mm("<gray> | 累计卸载 </gray>"))
                .append(Component.text(plugin.getUnloadedChunks(), NamedTextColor.YELLOW))
                .append(FmText.mm("<gray> 区块 | 卸载日志 </gray>"))
                .append(c.isLogUnloads()
                        ? FmText.mm("<green>开</green>")
                        : FmText.mm("<dark_gray>关</dark_gray>")));

        PregenTask pregen = plugin.getActivePregen();
        if (pregen != null) {
            long done = pregen.getDone();
            long total = pregen.getTotal();
            sender.sendMessage(FmText.mm("<gold>预生成 </gold>")
                    .append(Component.text(pregen.getWorld().getName(), NamedTextColor.WHITE))
                    .append(Component.text(" " + FmText.progressBar(done, total, 10), NamedTextColor.GOLD))
                    .append(Component.text(String.format(" %d%% (%d/%d)",
                            total > 0 ? done * 100 / total : 0, done, total), NamedTextColor.GOLD)));
        }
    }

    /** 诊断报告：TPS / 平均 tick / 内存 + 每世界实体构成、区块数、方块实体数。 */
    private void sendReport(CommandSender sender) {
        double[] tps = Tps.tpsAll();
        double avgTickMs = Bukkit.getServer().getAverageTickTime();
        Runtime rt = Runtime.getRuntime();
        double usedGb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0 * 1024.0);
        double maxGb = rt.maxMemory() / (1024.0 * 1024.0 * 1024.0);

        sender.sendMessage(FmText.mm("<green><bold>◆ FmOptimizer 诊断报告</bold></green>"));
        sender.sendMessage(FmText.mm("<gray>TPS </gray>")
                .append(FmText.tps(tps[0]))
                .append(FmText.mm("<dark_gray>/</dark_gray>"))
                .append(FmText.tps(tps[1]))
                .append(FmText.mm("<dark_gray>/</dark_gray>"))
                .append(FmText.tps(tps[2]))
                .append(FmText.mm("<gray> (1m/5m/15m) | 平均 tick </gray>"))
                .append(Component.text(String.format("%.2fms", avgTickMs), NamedTextColor.AQUA)));
        sender.sendMessage(FmText.mm("<gray>内存 </gray>")
                .append(Component.text(String.format("%.1fG/%.1fG", usedGb, maxGb), NamedTextColor.YELLOW))
                .append(FmText.mm("<gray> | 在线玩家 </gray>"))
                .append(Component.text(Bukkit.getOnlinePlayers().size(), NamedTextColor.WHITE))
                .append(FmText.mm("<gray> | 世界数 </gray>"))
                .append(Component.text(Bukkit.getWorlds().size(), NamedTextColor.WHITE)));

        // 方块实体读取只能在区块所属区域线程：按区块派发采集任务，汇总后渲染。
        List<World> worlds = Bukkit.getWorlds();
        Map<String, Chunk[]> chunksByWorld = new LinkedHashMap<>();
        int taskCount = 0;
        for (World world : worlds) {
            Chunk[] chunks = world.getLoadedChunks();
            chunksByWorld.put(world.getName(), chunks);
            taskCount += chunks.length;
        }
        if (taskCount == 0) {
            renderWorldSections(sender, worlds, Map.of());
            return;
        }

        Map<String, WorldCensus> data = new ConcurrentHashMap<>();
        AtomicInteger remaining = new AtomicInteger(taskCount);
        AtomicBoolean rendered = new AtomicBoolean();
        Runnable render = () -> {
            if (rendered.compareAndSet(false, true) && senderIsAlive(sender)) {
                Bukkit.getGlobalRegionScheduler().execute(plugin,
                        () -> renderWorldSections(sender, worlds, data));
            }
        };
        for (Map.Entry<String, Chunk[]> entry : chunksByWorld.entrySet()) {
            for (Chunk chunk : entry.getValue()) {
                Bukkit.getRegionScheduler().execute(plugin, chunk.getWorld(), chunk.getX(), chunk.getZ(), () -> {
                    try {
                        if (chunk.isLoaded()) {
                            data.computeIfAbsent(entry.getKey(), k -> new WorldCensus())
                                    .add(chunk.getEntities(), EntityCensus.tileCount(chunk));
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            render.run();
                        }
                    }
                });
            }
        }
        // 兜底：区域被卸载等导致任务丢失时，按已收集数据渲染
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, t -> render.run(), 60L);
    }

    /** 渲染每世界统计段（全局区域线程）。 */
    private void renderWorldSections(CommandSender sender, List<World> worlds, Map<String, WorldCensus> data) {
        for (World world : worlds) {
            WorldCensus census = data.get(world.getName());
            Map<EntityType, Integer> byType = census == null ? Map.of() : census.snapshot();
            int counted = byType.values().stream().mapToInt(Integer::intValue).sum();
            int blockEntities = census == null ? 0 : census.blockEntities();

            sender.sendMessage(FmText.mm("<dark_gray>──────────────────────────</dark_gray>"));
            sender.sendMessage(FmText.mm("<white>▶ 世界 </white>")
                    .append(Component.text(world.getName(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  ")
                    .append(FmText.mm("<gray>实体 </gray>"))
                    .append(Component.text(counted, NamedTextColor.YELLOW))
                    .append(FmText.mm("<dark_gray> (已注册 </dark_gray>"))
                    .append(Component.text(world.getEntityCount(), NamedTextColor.YELLOW))
                    .append(FmText.mm("<dark_gray>)</dark_gray>"))
                    .append(FmText.mm("<gray> | 区块 </gray>"))
                    .append(Component.text(world.getLoadedChunks().length, NamedTextColor.YELLOW))
                    .append(FmText.mm("<gray> | 方块实体 </gray>"))
                    .append(Component.text(blockEntities, NamedTextColor.YELLOW)));
            sender.sendMessage(Component.text("  ")
                    .append(FmText.mm("<gray>构成: </gray>"))
                    .append(Component.text(EntityCensus.topTypes(byType, 5), NamedTextColor.GRAY)));
        }
        sender.sendMessage(FmText.mm("<dark_gray>──────────────────────────</dark_gray>"));
    }

    /** 报告渲染前检查发送者仍有效（玩家可能已离线）。 */
    private static boolean senderIsAlive(CommandSender sender) {
        return !(sender instanceof Player player) || player.isOnline();
    }

    /** 单世界采集结果；add 在多个区域线程并发调用，需同步。 */
    private static final class WorldCensus {
        private final Map<EntityType, Integer> byType = new EnumMap<>(EntityType.class);
        private int blockEntities;

        synchronized void add(Entity[] entities, int tiles) {
            for (Entity entity : entities) {
                byType.merge(entity.getType(), 1, Integer::sum);
            }
            blockEntities += tiles;
        }

        synchronized Map<EntityType, Integer> snapshot() {
            return new EnumMap<>(byType);
        }

        synchronized int blockEntities() {
            return blockEntities;
        }
    }

    private void sendHelp(CommandSender sender) {
        sender.sendMessage(FmText.mm("<green>◆ FmOptimizer 命令</green>"));
        sender.sendMessage(FmText.mm("<white>/fmopt status</white><gray> - 查看 TPS / 平均 tick / 内存 / 世界负载</gray>"));
        sender.sendMessage(FmText.mm("<white>/fmopt reload</white><gray> - 重载配置</gray>"));
        sender.sendMessage(FmText.mm("<white>/fmopt pregen <world> [radius]</white><gray> - 开始预生成（半径单位：区块，默认 500，最大 "
                + MAX_PREGEN_RADIUS_CHUNKS + "）</gray>"));
        sender.sendMessage(FmText.mm("<white>/fmopt pregen stop / status</white><gray> - 停止 / 查看预生成进度</gray>"));
        sender.sendMessage(FmText.mm("<white>/fmopt report</white><gray> - 生成诊断报告（实体构成 / 方块实体 / tick 时间）</gray>"));
        sender.sendMessage(FmText.mm("<white>/fmopt help</white><gray> - 显示本帮助</gray>"));
    }

    private static Component noPermission(String perm) {
        return FmText.mm("<red>没有权限 </red>").append(Component.text(perm, NamedTextColor.RED));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            List<String> subs = new ArrayList<>();
            if (sender.hasPermission("fmopt.status")) {
                subs.add("status");
            }
            if (sender.hasPermission("fmopt.reload")) {
                subs.add("reload");
            }
            if (sender.hasPermission("fmopt.pregen")) {
                subs.add("pregen");
            }
            if (sender.hasPermission("fmopt.report")) {
                subs.add("report");
            }
            subs.add("help");
            StringUtil.copyPartialMatches(args[0], subs, out);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("pregen")
                && sender.hasPermission("fmopt.pregen")) {
            List<String> second = new ArrayList<>();
            second.add("stop");
            second.add("status");
            for (World world : Bukkit.getWorlds()) {
                second.add(world.getName());
            }
            StringUtil.copyPartialMatches(args[1], second, out);
        }
        return out;
    }
}

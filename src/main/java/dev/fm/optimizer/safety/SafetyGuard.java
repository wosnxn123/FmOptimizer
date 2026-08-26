package dev.fm.optimizer.safety;

/**
 * 红线保护（硬编码，不提供任何开关去关闭以下保证）。
 *
 * <p>本插件在任何情况下都不得：</p>
 * <ol>
 *   <li><b>清理/移除实体</b>：不 kill / remove / despawn 任何实体（生物、村民、盔甲架、展示框、
 *       掉落物、经验球、矿车、船、投射物）。唯一例外是用户<b>显式开启</b>的 item-merge / xp-merge
 *       两个合并模块，且它们还受 {@code safety.forbid-entity-removal} 门控（默认开启时强制禁用）。</li>
 *   <li><b>修改刷怪上限 / 收紧 despawn</b>：本插件不写入任何 spawn 相关配置，绝不调低
 *       {@code bukkit.yml spawn-limits}、不收紧 {@code despawn-ranges/despawn-time}。</li>
 *   <li><b>改变红石/漏斗/活塞时序</b>：不监听或修改 {@code BlockRedstoneEvent} / {@code Piston*}，
 *       不写入 {@code redstone-implementation}、{@code ticks-per.hopper-*}、{@code tick-rates.container-update}
 *       等配置；生电所需的原版时序始终保留。</li>
 *   <li><b>破坏区块加载器 / 刷怪塔</b>：卸载区块前必须检查强制加载与玩家距离；
 *       预生成永远跳过强制加载区块；不开启 {@code disable-world-ticking-when-empty}。</li>
 *   <li><b>修改村民/农场机制</b>：不触碰 {@code randomTickSpeed}、村民 tick 频率、铁傀儡生成条件、
 *       作物生长相关 gamerule 等。</li>
 * </ol>
 */
public final class SafetyGuard {

    private SafetyGuard() {
    }
}

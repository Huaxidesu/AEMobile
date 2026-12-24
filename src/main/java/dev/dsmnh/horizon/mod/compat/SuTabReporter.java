package dev.dsmnh.horizon.mod.compat;

import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import dev.dsmnh.horizon.mod.Horizon;
import dev.dsmnh.horizon.mod.Config;
import dev.dsmnh.horizon.mod.net.ProxyBridge;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把本服 ServerUtilities 的 TAB 页眉页脚上报给代理。
 *
 * <p>背景：SU 的文案存在服务端 {@code serverutilities/serverutilities.cfg} 的
 * {@code tab.headerText/footerText}，但代理是独立进程，读不到这份配置；SU 也没有给代理
 * 留「读配置」的接口，只留了 {@code SU|TabHF}「写覆盖值」的信道。所以在服务端这边读出来、
 * 通过 HorizonBridge 的 {@code tab_source} 上报，代理再按子服缓存下发 —— 文案的唯一来源
 * 就回到了 SU 配置本身，插件里不必再复制一份。
 *
 * <p>反射读取是为了不引入对 ServerUtilities 的硬依赖：没装 SU 时整个类直接跳过。
 * 字段路径已对 2.4.22 反编译确认：{@code ServerUtilitiesConfig.tab.headerText/footerText}
 * （public 实例字段，{@code tab} 是 public static）。
 */
public final class SuTabReporter {

    private static final String CONFIG_CLASS = "serverutils.ServerUtilitiesConfig";

    private static volatile String lastHeader;
    private static volatile String lastFooter;
    /** 上一轮上报的队伍表指纹，用于变更驱动 */
    private static volatile String lastTeams;
    private static volatile boolean missingLogged;
    private static volatile boolean failureLogged;
    private static volatile boolean teamsFailureLogged;

    /** 周期重发的间隔：1 分钟（20 tps × 60）。 */
    private static final int REFRESH_TICKS = 20 * 60;
    /** 电压缓存刷新间隔：5 秒。任务库查询在主线程，太频繁会占 tick 预算。 */
    private static final int VOLTAGE_REFRESH_TICKS = 20 * 5;
    /** 只在主线程累加，不需要同步 */
    private static int tickCounter;
    private static long lastVoltageRevision;
    private static final LegacyRotation LEGACY = new LegacyRotation();

    private SuTabReporter() {
    }

    /** 挂在 FML 总线上的玩家事件。 */
    public static final class Listener {
        // 等待聊天模组的默认优先级监听器建立基线，再启动首次异步上报。
        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void onJoin(PlayerEvent.PlayerLoggedInEvent event) {
            if (event.player instanceof EntityPlayerMP) {
                GtnChatCompat.primeVoltage((EntityPlayerMP) event.player);
            }
            reportAsync(true);
        }

        /**
         * 玩家下线也要上报：队伍表少了一个人，代理那边的 TAB 要跟着移除。
         *
         * <p>不能省成「等下一轮轮询」—— 下线后如果长时间没有别人登录，
         * 代理会一直显示一个已经离线的人，点它还打不开资料。
         */
        @SubscribeEvent
        public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            // 下线时立刻重报一次，让代理把这名玩家从 TAB 里摘掉
            reportAsync(true);
        }

        /**
         * 周期性强制重发。
         *
         * <p>代理（HorizonBridge）的文案缓存只在内存里，代理重启就没了；而后端这边
         * 有去重，内容不变就不会再发 —— 结果是代理重启后所有自定义 TAB 样式永久退回
         * 内置默认值，直到有人改了 SU 配置或后端重启。这里定时无条件下发一次，把
         * 恢复时间收敛到 {@link #REFRESH_TICKS} 个 tick 以内。
         */
        @SubscribeEvent
        public void onTick(cpw.mods.fml.common.gameevent.TickEvent.ServerTickEvent event) {
            if (event.phase != cpw.mods.fml.common.gameevent.TickEvent.Phase.END) return;
            GtnChatCompat.VoltageAccess access = GtnChatCompat.voltageAccess();
            boolean legacy = access != null && access.needsPolling();
            if (legacy) refreshSlice();
            tickCounter++;
            boolean force = tickCounter >= REFRESH_TICKS;
            if (force) tickCounter = 0;
            // 每秒合并一次展示变更。旧版缺少序号，每轮结束后按队伍表指纹去重。
            boolean changed = false;
            if (access != null && tickCounter % 20 == 0) {
                long revision = access.revision();
                changed = legacy ? tickCounter % VOLTAGE_REFRESH_TICKS == 0 : revision != lastVoltageRevision;
                lastVoltageRevision = revision;
            }
            if (force || changed) reportAsync(!force);
        }

        private static void refreshSlice() {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getConfigurationManager() == null) return;
            java.util.List<?> players = server.getConfigurationManager().playerEntityList;
            int size = players.size();
            int count = LEGACY.budget(size);
            for (int i = 0; i < count; i++) {
                Object player = players.get(LEGACY.next(size));
                if (player instanceof EntityPlayerMP) GtnChatCompat.refreshLegacyVoltage((EntityPlayerMP) player);
            }
        }
    }

    /** 兼容旧版聊天模组，每 100 tick 完成一轮，在线人数不足 100 时保留分片余数。 */
    static final class LegacyRotation {
        private int remainder;
        private int cursor;

        int budget(int size) {
            if (size == 0) {
                cursor = remainder = 0;
                return 0;
            }
            remainder += size;
            int count = remainder / VOLTAGE_REFRESH_TICKS;
            remainder %= VOLTAGE_REFRESH_TICKS;
            return count;
        }

        int next(int size) {
            if (cursor >= size) cursor = 0;
            return cursor++;
        }
    }

    /**
     * 后台线程上报，不要在主线程里等待 socket。
     *
     * @param dedupe {@code true} 时内容没变就不发（玩家登录用）；
     *               {@code false} 时强制重发（代理重启后补发用）
     */
    public static void reportAsync(final boolean dedupe) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                reportOnce(dedupe);
            }
        }, "Horizon-tab-source");
        t.setDaemon(true);
        t.start();
    }

    /** 强制重发一次，忽略去重。供代理重启后补发文案使用。 */
    public static void reportAsync() {
        reportAsync(false);
    }

    private static void reportOnce(boolean dedupe) {
        reportHeaderFooter(dedupe);
        reportTeams(dedupe);
    }

    /**
     * 上报本服各玩家的队伍名与队伍颜色，供代理拼 TAB 文案。
     *
     * <p>队伍数据在子服的 ServerUtilities 里，代理是独立进程读不到，只能这样带过去。
     * 读的是 HorizonChat 的 {@code TeamInfo}，与 SU 配置项无关，所以没装 SU 时
     * 页眉页脚会跳过、这里照常工作。
     *
     * <p><b>变更驱动</b>：用一个指纹串比对，内容没变就不发。玩家进出、改组、改名都会
     * 改变指纹；返回空表（无人在线）同样是一个有效状态，会覆盖掉上一次的旧数据。
     */
    private static void reportTeams(boolean dedupe) {
        Map<String, String> teams = collectTeams();
        if (teams == null) return;
        String fingerprint = teams.toString();
        if (dedupe && fingerprint.equals(lastTeams)) return;

        int port = serverPort();
        if (ProxyBridge.pushTeams(Config.bridgeServerName, port, teams)) {
            lastTeams = fingerprint;
        } else if (!teamsFailureLogged) {
            teamsFailureLogged = true;
            Horizon.warn("[Horizon] TAB 队伍名上报失败（代理低于 1.4.1 时属正常），"
                    + "TAB 中不会显示队伍名");
        }
    }

    /**
     * 采集「玩家名 → 组名 + 制表符 + 队伍颜色码」。
     *
     * <p>用制表符分隔：组名允许含空格但不含制表符。颜色码是单个字符（{@code b} / {@code d} …），
     * 由代理拼成 {@code §b} 使用。
     *
     * @return 没有队伍插件或取不到玩家列表时返回 {@code null}（调用方跳过本次上报）
     */
    private static Map<String, String> collectTeams() {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) return null;
        Map<String, String> out = new LinkedHashMap<String, String>();
        try {
            for (Object o : server.getConfigurationManager().playerEntityList) {
                if (!(o instanceof EntityPlayerMP)) continue;
                EntityPlayerMP p = (EntityPlayerMP) o;
                String team = GtnChatCompat.teamName(p);
                String color = GtnChatCompat.teamColor(p);
                String voltage = GtnChatCompat.voltage(p);
                // 没有队伍但有电压的玩家也要上报：电压是独立信息，
                // 若因为「没队伍就跳过」会漏掉新玩家（单人队默认没名字）。
                if ((team == null || team.isEmpty()) && (voltage == null || voltage.isEmpty())) continue;
                out.put(p.getCommandSenderName(),
                        (team == null ? "" : team) + "\t"
                        + (color == null ? "" : color) + "\t"
                        + (voltage == null ? "" : voltage));
            }
        } catch (Throwable t) {
            return null;
        }
        return out;
    }

    private static void reportHeaderFooter(boolean dedupe) {
        String[] tab = readSuTab();
        if (tab == null) return;
        String h = tab[0] == null ? "" : tab[0];
        String f = tab[1] == null ? "" : tab[1];
        // 内容没变就不重复发：玩家每次登录都会触发，但 SU 配置通常一整天都不改。
        // 注意去重只对「玩家登录」这条路成立 —— 代理重启会清空它自己的缓存，
        // 而本类还记着上次发过什么，此时必须强制重发，否则代理只能退回内置默认文案。
        if (dedupe && h.equals(lastHeader) && f.equals(lastFooter)) return;

        int port = serverPort();
        boolean ok = ProxyBridge.pushTabSource(Config.bridgeServerName, port, h, f);
        if (ok) {
            lastHeader = h;
            lastFooter = f;
            Horizon.info("[Horizon] 已把 ServerUtilities 的 TAB 文案上报给代理（server="
                    + (Config.bridgeServerName.isEmpty() ? "自动/端口 " + port : Config.bridgeServerName)
                    + ", header " + h.length() + " 字符, footer " + f.length() + " 字符）");
        } else if (!failureLogged) {
            failureLogged = true;
            Horizon.warn("[Horizon] TAB 文案上报失败（代理没开 tab_source 或版本低于 1.1.1），"
                    + "代理会退回 config.yml 里的文案");
        }
    }

    /**
     * 本服监听端口，给代理反查 BC 子服名用。
     *
     * <p>有了它，每台后端都不用在 {@code Horizon.cfg} 里手填子服名：代理拿端口去
     * {@code servers:} 里对号即可。取不到就返回 0，代理会退回通配 key（对所有子服生效）。
     */
    private static int serverPort() {
        try {
            net.minecraft.server.MinecraftServer srv = net.minecraft.server.MinecraftServer.getServer();
            return srv == null ? 0 : srv.getServerPort();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** @return {header, footer}；没装 SU 返回 null */
    private static String[] readSuTab() {
        try {
            Class<?> cfg = Class.forName(CONFIG_CLASS);
            Object tab = cfg.getField("tab").get(null);
            if (tab == null) return null;
            String h = (String) tab.getClass().getField("headerText").get(tab);
            String f = (String) tab.getClass().getField("footerText").get(tab);
            return new String[]{h, f};
        } catch (ClassNotFoundException e) {
            if (!missingLogged) {
                missingLogged = true;
                Horizon.info("[Horizon] 没装 ServerUtilities，跳过 TAB 文案上报");
            }
            return null;
        } catch (Throwable t) {
            if (!failureLogged) {
                failureLogged = true;
                Horizon.warn("[Horizon] 读取 ServerUtilities 的 TAB 文案失败：" + t);
            }
            return null;
        }
    }
}

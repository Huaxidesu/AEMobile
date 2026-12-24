package dev.dsmnh.horizon.mod;

import appeng.core.AppEng;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.event.*;
import cpw.mods.fml.common.registry.FMLControlledNamespacedRegistry;
import cpw.mods.fml.common.registry.GameData;
import cpw.mods.fml.common.registry.GameRegistry;
import dev.dsmnh.horizon.mod.blocks.BlockAEMonitor;
import dev.dsmnh.horizon.mod.blocks.TileAEMonitor;
import dev.dsmnh.horizon.mod.net.TcpServer;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraftforge.common.MinecraftForge;

import static net.minecraft.block.Block.soundTypePiston;

public class CommonProxy {

    // preInit "Run before anything else. Read your config, create blocks, items,
    // etc, and register them with the GameRegistry."
    private static Block aemonitor;
    public void preInit(FMLPreInitializationEvent event) 	{
        Config.syncronizeConfiguration(event.getSuggestedConfigurationFile());

        // 世界显示名覆盖（config 的 [tps] names），只影响 TPS 页面里显示的名字
        dev.dsmnh.horizon.mod.metrics.WorldNames.setOverrides(Config.tpsNames);

        Horizon.info(Config.greeting);
        Horizon.info("I am " + Tags.MODNAME + " at version " + Tags.VERSION + " and group name " + Tags.GROUPNAME);
    }

    // load "Do your mod setup. Build whatever data structures you care about. Register recipes."
    public void init(FMLInitializationEvent event) {
        FMLControlledNamespacedRegistry<Block> blockRegistry = GameData.getBlockRegistry();
        aemonitor = new BlockAEMonitor(Material.anvil).
                setHardness(3.5F).
                setStepSound(soundTypePiston).
                setBlockName("block.aemonitor").
                setCreativeTab(CreativeTabs.tabDecorations);
        GameRegistry.registerBlock(aemonitor,  "aemonitor");
        GameRegistry.registerTileEntity(TileAEMonitor.class, "aemonitor");
    }

    // postInit "Handle interaction with other mods, complete your setup based on this."
    public void postInit(FMLPostInitializationEvent event) {
        CraftingManager.getInstance().addRecipe(
                new ItemStack(Item.getItemFromBlock(aemonitor), 1), new Object[] {"X#X", "#O#", "X#X", 'X',
                        Item.itemRegistry.getObject("appliedenergistics2:tile.BlockController"),'O',
                        Item.itemRegistry.getObject("appliedenergistics2:item.ItemBasicStorageCell.16k")
                        ,'#',Item.itemRegistry.getObject("appliedenergistics2:tile.BlockFluix")}
        );
        // MSPT 监听已移除（2026-10-27）：MSPT 监控已整体移除，/api/serverMSPT 由以后的服务端插件提供
    }

    public void serverAboutToStart(FMLServerAboutToStartEvent event) {

    }

    // register server commands in this event handler
    public void serverStarting(FMLServerStartingEvent event) {
        // /aemobile stats —— 打印 TCP 推送统计（扫描耗时 / 帧体积 / 调度占用）
        event.registerServerCommand(new dev.dsmnh.horizon.mod.command.CommandHorizonServer("horizon"));
        // 玩家已习惯旧名：保留 /aemobile 为长期别名，与 /horizon 共用处理逻辑。
        event.registerServerCommand(new dev.dsmnh.horizon.mod.command.CommandHorizonServer("aemobile"));
    }

    /** 事件处理器只注册一次：单机退出到主菜单再进另一个世界时 serverStarted 会再次执行 */
    private static boolean eventsRegistered = false;

    public void serverStarted(FMLServerStartedEvent event) {
        // 只有**专用服务器**才启动 TCP 监听和采集。
        // 单人游戏里这个事件也会触发（集成服务器），以前会连 44444 一起监听 ——
        // 玩家自行开启单机时会无谓占用一个端口，而且客户端 jar 里根本不需要这套东西。
        // 注意：FMLServerStartedEvent 没有 getServer()，需从 MinecraftServer 获取。
        net.minecraft.server.MinecraftServer mcServer = net.minecraft.server.MinecraftServer.getServer();
        if (mcServer == null || !mcServer.isDedicatedServer()) return;
        // 协议 3.0.0：不再启动 Spring/Tomcat，直接开启 TCP 监听（端口见 config 的 [server] port）
        // 启动前先从 playerdata 恢复 token 表和监控器坐标表：
        // 不这么做的话，重启后无人进入监控器附近加载区块时 App 会误报「密码错误」。
        dev.dsmnh.horizon.mod.net.MonitorRegistry.loadFromPlayerData();
        TcpServer.start(Horizon.port);
        // TPS/MSPT 采集（总体 + 逐维度）：两个 TickEvent 都在主线程，只累加 long
        dev.dsmnh.horizon.mod.metrics.WorldNames.init(net.minecraft.server.MinecraftServer.getServer());
        dev.dsmnh.horizon.mod.metrics.TickStats.get().reset();
        if (!eventsRegistered) {
            cpw.mods.fml.common.FMLCommonHandler.instance().bus()
                    .register(dev.dsmnh.horizon.mod.metrics.TickStats.get());
            // 聊天通道：ServerChatEvent 在 Forge 总线上（不是 FML 总线），广播排空在 tick 上
            MinecraftForge.EVENT_BUS.register(new dev.dsmnh.horizon.mod.net.ChatHub.ChatListener());
            cpw.mods.fml.common.FMLCommonHandler.instance().bus()
                    .register(new dev.dsmnh.horizon.mod.net.ChatHub.TickHandler());
            // 玩家加入/退出（只进 App 聊天流）
            cpw.mods.fml.common.FMLCommonHandler.instance().bus()
                    .register(new dev.dsmnh.horizon.mod.net.ChatHub.PlayerEvents());
            // 把 ServerUtilities 的 TAB 文案上报给代理（代理侧 tab_source，1.1.1+）
            cpw.mods.fml.common.FMLCommonHandler.instance().bus()
                    .register(new dev.dsmnh.horizon.mod.compat.SuTabReporter.Listener());
            // debug 命令桥（默认关闭）：把命令队列交给主线程执行，只能在 tick 里做
            cpw.mods.fml.common.FMLCommonHandler.instance().bus()
                    .register(new dev.dsmnh.horizon.mod.debug.DebugBridge.ServerTickHandler());
            eventsRegistered = true;
        }
        dev.dsmnh.horizon.mod.net.ChatHub.start();
        dev.dsmnh.horizon.mod.debug.DebugBridge.startServer();
        // 聊天能力是「探测到才有」：没装 HorizonChat 时队伍/服务器/世界标签整体关闭，
        // 手机端靠握手里的 caps 知道这一点。该日志让服主可直接确认当前是哪一档。
        Horizon.info("[Horizon] " + dev.dsmnh.horizon.mod.compat.GtnChatCompat.describe());
    }

    public void serverStopping(FMLServerStoppingEvent event) {
        dev.dsmnh.horizon.mod.debug.DebugBridge.stop();
        TcpServer.stop();
        dev.dsmnh.horizon.mod.net.ChatHub.stop();
        dev.dsmnh.horizon.mod.metrics.TickStats.get().reset();
        // 单机切世界是同一个 JVM：不清表会把上一张存档的 token 带进下一张
        // 先落盘再清表：异常路径上可能有改动还没写进 tokens.json
        //
        // 单人游戏（集成服务器）与客户端包：不碰 TokenStore 的落盘路径。
        // 客户端包按体积移除了 Jackson（tools/make_client_jar.py），这条路径在
        // 3.7.7 及更早版本会抛 NoClassDefFoundError 使玩家退出存档时崩溃。
        // TokenStore 本身已改为延迟取 Jackson，这里再拦一层：单人游戏不写
        // world/aemobile/tokens.json（那套持久化只服务于专用服务器的 App 鉴权）。
        if (isDedicated()) {
            dev.dsmnh.horizon.mod.net.TokenStore.flush();
        }
        dev.dsmnh.horizon.mod.net.TokenStore.clear();
        dev.dsmnh.horizon.mod.net.AuthTokens.clear();
        dev.dsmnh.horizon.mod.net.MonitorRegistry.clear();
        dev.dsmnh.horizon.mod.blocks.TileAEMonitor.tilesInTheWorld.clear();
    }

    /** 当前是否为专用服务器；取不到时按「否」处理，宁可少做也不让退出流程抛异常 */
    private static boolean isDedicated() {
        try {
            net.minecraft.server.MinecraftServer mcServer = net.minecraft.server.MinecraftServer.getServer();
            return mcServer != null && mcServer.isDedicatedServer();
        } catch (Throwable t) {
            return false;
        }
    }

    public void serverStopped(FMLServerStoppedEvent event) {

    }
}

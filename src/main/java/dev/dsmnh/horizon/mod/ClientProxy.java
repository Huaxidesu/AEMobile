package dev.dsmnh.horizon.mod;

import cpw.mods.fml.common.event.*;
import dev.dsmnh.horizon.mod.client.CommandDumpIcons;
import net.minecraftforge.client.ClientCommandHandler;

public class ClientProxy extends CommonProxy {

    // preInit "Run before anything else. Read your config, create blocks, items,
    // etc, and register them with the GameRegistry."
    public void preInit(FMLPreInitializationEvent event) 	{
        super.preInit(event);
    }

    // load "Do your mod setup. Build whatever data structures you care about. Register recipes."
    public void init(FMLInitializationEvent event) {
        super.init(event);
        // /aemobile dumpicons —— 导出物品图标给 App 用（见 client/CommandDumpIcons）
        ClientCommandHandler.instance.registerCommand(new CommandDumpIcons("horizonicons"));
        ClientCommandHandler.instance.registerCommand(new CommandDumpIcons("aemobileicons"));
        // debug 命令桥的客户端通道：执行 cmd-client.txt 里的客户端命令（默认关闭）
        dev.dsmnh.horizon.mod.debug.DebugBridge.startClient(net.minecraft.client.Minecraft.getMinecraft().mcDataDir);
        cpw.mods.fml.common.FMLCommonHandler.instance().bus()
                .register(new dev.dsmnh.horizon.mod.debug.ClientDebugBridge());
        // 客户端收到的聊天记录：给调试通道的 chatlog / chatjson 用（Forge 总线）
        net.minecraftforge.common.MinecraftForge.EVENT_BUS
                .register(new dev.dsmnh.horizon.mod.debug.ClientChatLog());
        // 现代 TAB 后备逻辑：SU 的 mixin 分支未执行时，由此处唤醒 ModernTabRenderer
        dev.dsmnh.horizon.mod.client.TabOverlayHook.init();
    }

    // postInit "Handle interaction with other mods, complete your setup based on this."
    public void postInit(FMLPostInitializationEvent event) {
        super.postInit(event);
    }

    public void serverAboutToStart(FMLServerAboutToStartEvent event) {
        super.serverAboutToStart(event);
    }

    // register server commands in this event handler
    public void serverStarting(FMLServerStartingEvent event) {
        super.serverStarting(event);
    }

    public void serverStarted(FMLServerStartedEvent event) {
        super.serverStarted(event);
    }

    public void serverStopping(FMLServerStoppingEvent event) {
        super.serverStopping(event);
    }

    public void serverStopped(FMLServerStoppedEvent event) {
        super.serverStopped(event);
    }
}
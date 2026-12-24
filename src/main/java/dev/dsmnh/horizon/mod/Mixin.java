package dev.dsmnh.horizon.mod;

import cpw.mods.fml.relauncher.FMLLaunchHandler;

import java.util.Arrays;
import java.util.List;

import static dev.dsmnh.horizon.mod.TargetedMod.HORIZON;
import static dev.dsmnh.horizon.mod.TargetedMod.VANILLA;

public enum Mixin {

    //
    // IMPORTANT: Do not make any references to any mod from this file. This file is loaded quite early on and if
    // you refer to other mods you load them as well. The consequence is: You can't inject any previously loaded classes!
    // Exception: Tags.java, as long as it is used for Strings only!
    //

    // Replace with your own mixins:
    // You may also require multiple mods to be loaded if your mixin requires both
    Horizon("MixinGuiitemIconDumper", Side.CLIENT, TargetedMod.NEI),
    /** 抓服务器/插件广播的聊天；Side.BOTH 让单机内置服也能用 */
    ServerChat("MixinServerConfigurationManager", Side.BOTH, TargetedMod.VANILLA),
    /** AllMusic3 是逐个玩家 sendMessage（S02PacketChat），单独抓 */
    MusicPacket("MixinNetHandlerPlayServer", Side.SERVER, TargetedMod.VANILLA);

    public final String mixinClass;
    public final List<TargetedMod> targetedMods;
    private final Side side;

    Mixin(String mixinClass, Side side, TargetedMod... targetedMods) {
        this.mixinClass = mixinClass;
        this.targetedMods = Arrays.asList(targetedMods);
        this.side = side;
    }

    Mixin(String mixinClass, TargetedMod... targetedMods) {
        this.mixinClass = mixinClass;
        this.targetedMods = Arrays.asList(targetedMods);
        this.side = Side.BOTH;
    }

    public boolean shouldLoad(List<TargetedMod> loadedMods) {
        return (side == Side.BOTH
                || side == Side.SERVER && FMLLaunchHandler.side().isServer()
                || side == Side.CLIENT && FMLLaunchHandler.side().isClient())
                && loadedMods.containsAll(targetedMods);
    }
}

enum Side {
    BOTH,
    CLIENT,
    SERVER;
}
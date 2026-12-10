package dev.youtiao.aemobile.net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youtiao.aemobile.AEMobile;
import dev.youtiao.aemobile.blocks.TileAEMonitor;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.DimensionManager;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 监控器注册表 / token 表的持久化。
 *
 * <p><b>为什么需要这个类</b>：3.0.0 之前，token 只在 {@code TileAEMonitor.readFromNBT} 里登记，
 * 而那个方法只有在**监控器所在区块被加载**时才会执行。结果：服务器重启后，只要无人进入监控器附近，
 * 服务端内存中的 token 表就是空的 —— App 使用正确密码也会收到 {@code AUTH_FAILED}，
 * 界面上显示「密码错误」，非常误导（2026-10-27 在实际服务器上发生过）。
 *
 * <p>解决办法：把「token」和「监控器坐标」都写进<b>玩家的持久化 NBT</b>
 * （{@code PlayerPersisted}，跟区块加载无关），启动时扫一遍 {@code world/playerdata/*.dat}
 * 把两张表重建出来。区块本身仍然按需加载（见 {@code AeService.tile}）。
 */
public final class MonitorRegistry {

    /** 玩家数据里放 Forge 持久化数据的那一层（Entity.getEntityData() 的来源） */
    public static final String FORGE_DATA_TAG = "ForgeData";
    /** 玩家持久化 NBT 里的 token 键（2.1.0 起就在用） */
    public static final String TOKEN_KEY = "aemobile_token";
    /** 玩家持久化 NBT 里的监控器坐标列表键，每项格式 "dimid,x,y,z" */
    public static final String MONITORS_KEY = "aemobile_monitors";
    /** 玩家持久化 NBT 里最后登录的名字（离线时 App 点歌仍能用这个名字） */
    public static final String LAST_NAME_KEY = "aemobile_last_name";

    /**
     * owner UUID → 当前 token。
     *
     * <p>重置绑定码后，未加载区块里的 tile 仍会从自己的 NBT 读旧 token；靠这张表在
     * {@code TileAEMonitor.readFromNBT} 里覆盖，旧码才不会重新生效。
     */
    private static final Map<UUID, String> BY_OWNER = new ConcurrentHashMap<UUID, String>();
    /** token → owner UUID（App 的 music 请求需要知道是谁在点歌） */
    private static final Map<String, UUID> TOKEN_OWNER = new ConcurrentHashMap<String, UUID>();
    /** owner UUID → 最后已知名字（离线也能用） */
    private static final Map<UUID, String> LAST_NAME = new ConcurrentHashMap<UUID, String>();

    private MonitorRegistry() {
    }

    public static String posKey(int dimid, int x, int y, int z) {
        return dimid + "," + x + "," + y + "," + z;
    }

    // ------------------------------------------------------------ 写入

    /**
     * 把监控器坐标记进玩家持久化 NBT（去重）。放置方块、以及 tile 加载时迁移旧存档都会调用。
     */
    public static void rememberMonitor(EntityPlayer player, int dimid, int x, int y, int z) {
        if (player == null) return;
        rememberName(player);
        NBTTagCompound data = player.getEntityData();
        NBTTagCompound persisted = data.getCompoundTag(EntityPlayer.PERSISTED_NBT_TAG);
        NBTTagList list = persisted.getTagList(MONITORS_KEY, 8);
        String key = posKey(dimid, x, y, z);
        boolean known = false;
        for (int i = 0; i < list.tagCount(); i++) {
            if (key.equals(list.getStringTagAt(i))) {
                known = true;
                break;
            }
        }
        if (!known) {
            list.appendTag(new NBTTagString(key));
            persisted.setTag(MONITORS_KEY, list);
            data.setTag(EntityPlayer.PERSISTED_NBT_TAG, persisted);
        }
        // 独立文件里也记一份：坐标与码同源，重启时不依赖玩家存档时机
        UUID owner = player.getUniqueID();
        if (owner != null) TokenStore.addMonitor(owner, key);
    }

    /** 把 token 绑定到 owner（放置监控器 / 重置 / 启动恢复时调） */
    public static void bindToken(String token, UUID owner) {
        if (token == null || token.isEmpty() || owner == null) return;
        TOKEN_OWNER.put(token.toUpperCase(Locale.ROOT), owner);
    }

    /**
     * 新码生成时调用：登记进内存表并<b>立即写进 tokens.json</b>。
     *
     * <p>放置监控器走这条路径，不必等玩家存档 —— 这正是原来「放下监控器后
     * 未存档即重启，App 拿到正确密码也被拒」的成因。
     */
    public static void publishToken(UUID owner, String token, String name) {
        if (owner == null || token == null || token.isEmpty()) return;
        String t = token.toUpperCase(Locale.ROOT);
        AuthTokens.register(t);
        BY_OWNER.put(owner, t);
        TOKEN_OWNER.put(t, owner);
        if (name != null && !name.isEmpty()) LAST_NAME.put(owner, name);
        TokenStore.put(owner, t, name);
    }

    /** 记住玩家最后登录名，离线点歌时用 */
    public static void rememberName(EntityPlayer player) {
        if (player == null) return;
        UUID owner = player.getUniqueID();
        String name = player.getCommandSenderName();
        if (owner == null || name == null || name.isEmpty()) return;
        LAST_NAME.put(owner, name);
        NBTTagCompound data = player.getEntityData();
        NBTTagCompound persisted = data.getCompoundTag(EntityPlayer.PERSISTED_NBT_TAG);
        persisted.setString(LAST_NAME_KEY, name);
        data.setTag(EntityPlayer.PERSISTED_NBT_TAG, persisted);
    }

    /**
     * token → 玩家名。在线优先用当前名字，离线用最后一次登录名 / usercache。
     * 返回 null 表示这个 token 没有 owner 记录（App 会提示先上线一次）。
     */
    public static String nameForToken(String token) {
        if (token == null || token.isEmpty()) return null;
        UUID owner = TOKEN_OWNER.get(token.toUpperCase(Locale.ROOT));
        if (owner == null) return null;
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            for (World world : DimensionManager.getWorlds()) {
                if (world == null || world.playerEntities == null) continue;
                for (Object o : world.playerEntities) {
                    if (o instanceof EntityPlayer && owner.equals(((EntityPlayer) o).getUniqueID())) {
                        return ((EntityPlayer) o).getCommandSenderName();
                    }
                }
            }
        }
        return LAST_NAME.get(owner);
    }

    /** 读服务端根目录的 usercache.json，补全历史玩家的名字 */
    private static void loadUserCache(File root) {
        try {
            File file = new File(root, "usercache.json");
            if (!file.isFile()) return;
            ObjectMapper m = Json.mapper();
            if (m == null) return;
            JsonNode arr = m.readTree(file);
            if (arr == null || !arr.isArray()) return;
            for (JsonNode n : arr) {
                String name = n.path("name").asText("");
                String id = n.path("uuid").asText("");
                if (name.isEmpty() || id.isEmpty()) continue;
                try {
                    LAST_NAME.put(UUID.fromString(id), name);
                } catch (Exception ignored) {
                }
            }
        } catch (Throwable t) {
            AEMobile.debug("[AEMobile] usercache 读取失败：" + t);
        }
    }

    // ------------------------------------------------------------ 重置绑定码

    /** 重置结果：旧码、新码、搬过去的监控器数量 */
    public static final class Reset {
        public final String oldToken;
        public final String newToken;
        public final int monitors;

        Reset(String oldToken, String newToken, int monitors) {
            this.oldToken = oldToken;
            this.newToken = newToken;
            this.monitors = monitors;
        }
    }

    /** 玩家当前的 token（未登记过返回 null） */
    public static String currentToken(UUID owner) {
        return owner == null ? null : BY_OWNER.get(owner);
    }

    /** 停止服务器/切换世界时清空，避免不同存档的 owner 表串档 */
    public static void clear() {
        BY_OWNER.clear();
        TOKEN_OWNER.clear();
        LAST_NAME.clear();
    }

    /**
     * 重置玩家的绑定码。
     *
     * <p>只改内存与玩家 NBT，不加载区块：已加载的监控器一并改掉，未加载的等以后
     * {@code readFromNBT} 时用 {@link #currentToken} 解析成新码。调用方负责强制断开旧连接
     * （{@code TcpServer.closeByToken(reset.oldToken)}）。
     *
     * <p>必须在主线程调。
     */
    public static Reset reset(EntityPlayer player) {
        if (player == null) return null;
        NBTTagCompound data = player.getEntityData();
        NBTTagCompound persisted = data.getCompoundTag(EntityPlayer.PERSISTED_NBT_TAG);
        String raw = persisted.getString(TOKEN_KEY);
        String old = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);

        Set<TileAEMonitor.PosTuple> coords = ConcurrentHashMap.newKeySet();
        if (!old.isEmpty()) {
            Set<TileAEMonitor.PosTuple> known = TileAEMonitor.tilesInTheWorld.remove(old);
            if (known != null) coords.addAll(known);
        }
        // 旧存档的后备码（UUID 首段）也要一并注销，否则它仍然能访问。
        UUID owner = player.getUniqueID();
        String fallback = owner == null ? "" : owner.toString().split("-")[0].toUpperCase(Locale.ROOT);
        if (!fallback.isEmpty() && !fallback.equals(old)) {
            AuthTokens.unregister(fallback);
            Set<TileAEMonitor.PosTuple> stale = TileAEMonitor.tilesInTheWorld.remove(fallback);
            if (stale != null) coords.addAll(stale);
        }

        // 玩家 NBT 里记录的坐标才是权威：内存表可能因为刚重启还没恢复全
        NBTTagList list = persisted.getTagList(MONITORS_KEY, 8);
        for (int i = 0; i < list.tagCount(); i++) {
            TileAEMonitor.PosTuple p = parsePos(list.getStringTagAt(i));
            if (p != null) coords.add(p);
        }

        // 旧 tile 的 NBT / 崩溃残留可能给同一批坐标登记过别的 token，一并注销，
        // 否则那些 token 仍能鉴权（TCP 连接自检也会作为后备保护，但这里先把表清干净）。
        List<String> staleTokens = new ArrayList<String>();
        for (Map.Entry<String, Set<TileAEMonitor.PosTuple>> e : TileAEMonitor.tilesInTheWorld.entrySet()) {
            if (e.getKey().equals(old) || e.getKey().equals(fallback)) continue;
            if (e.getValue().removeAll(coords)) staleTokens.add(e.getKey());
        }
        for (String stale : staleTokens) {
            AuthTokens.unregister(stale);
            TileAEMonitor.tilesInTheWorld.remove(stale);
        }

        String next = AuthTokens.generate();
        persisted.setString(TOKEN_KEY, next);
        data.setTag(EntityPlayer.PERSISTED_NBT_TAG, persisted);

        AuthTokens.register(next);
        if (!old.isEmpty()) AuthTokens.unregister(old);
        TileAEMonitor.tilesInTheWorld.put(next, coords);
        if (owner != null) {
            BY_OWNER.put(owner, next);
            if (!old.isEmpty()) TOKEN_OWNER.remove(old);
            TOKEN_OWNER.put(next, owner);
            rememberName(player);
            // 立即落盘：换码后若进程异常退出，旧码不该在下次启动时「复活」
            TokenStore.put(owner, next, player.getCommandSenderName());
            for (TileAEMonitor.PosTuple p : coords) {
                TokenStore.addMonitor(owner, posKey(p.getDimid(), p.getX(), p.getY(), p.getZ()));
            }
            TokenStore.flush();
        }
        restamp(coords, next);
        return new Reset(old, next, coords.size());
    }

    /** 已加载的 tile 立刻换码；没加载的留给 readFromNBT */
    private static void restamp(Set<TileAEMonitor.PosTuple> coords, String token) {
        for (TileAEMonitor.PosTuple p : coords) {
            try {
                World world = DimensionManager.getWorld(p.getDimid());
                if (world == null) continue;
                if (!world.getChunkProvider().chunkExists(p.getX() >> 4, p.getZ() >> 4)) continue;
                TileEntity te = world.getTileEntity(p.getX(), p.getY(), p.getZ());
                if (te instanceof TileAEMonitor) {
                    TileAEMonitor tile = (TileAEMonitor) te;
                    tile.setToken(token);
                    tile.markDirty();
                }
            } catch (Throwable ignored) {
                // 单个坐标异常不影响其余监控器
            }
        }
    }

    /** 从 playerdata/<uuid>.dat 的文件名取玩家 UUID */
    private static UUID ownerOf(File file) {
        try {
            String name = file.getName();
            return UUID.fromString(name.substring(0, name.length() - 4));
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------ 玩家登录时补登记

    /**
     * 玩家登录时把其持久化 NBT 里的 token 补登记进鉴权表。
     *
     * <p><b>为什么启动扫描不够</b>：{@link #loadFromPlayerData()} 读的是磁盘上的
     * {@code world/playerdata/*.dat}，反映的是该玩家<b>上一次存档时</b>的状态。
     * 若 token 是在那次存档之后才写进玩家 NBT 的（放置监控器后未正常存档即重启），
     * 磁盘上那份就没有这枚 token，鉴权表里自然也没有 —— App 使用正确密码也会被回
     * {@code AUTH_FAILED}（2026-12-07 在实际服务器上遇到：地址与端口全部可达，
     * 测试连接显示就绪，获取网络列表却失败）。
     *
     * <p><b>优先级</b>：{@code tokens.json} &gt; 玩家 NBT。文件在生成/重置时立即落盘，
     * 是最新状态；玩家 NBT 只在存档时更新，重置过码的玩家身上可能还留着旧码，
     * 若让 NBT 覆盖文件，旧码就会复活。因此登录时只在文件里没有该玩家时才用 NBT 补建，
     * 监控器坐标则取两边的并集。必须在主线程调。
     */
    public static void registerFromPlayer(EntityPlayer player) {
        if (player == null) return;
        try {
            UUID owner = player.getUniqueID();
            if (owner == null) return;
            NBTTagCompound data = player.getEntityData();
            NBTTagCompound persisted = data.getCompoundTag(EntityPlayer.PERSISTED_NBT_TAG);
            String token = persisted.getString(TOKEN_KEY);
            if (token == null || token.isEmpty()) return;
            token = token.toUpperCase(Locale.ROOT);

            // 方向很重要：**以 tokens.json 为准**。玩家 NBT 只在存档时更新，
            // 重置过码的玩家 NBT 里可能还是旧码；若让 NBT 覆盖文件，旧码就复活了。
            TokenStore.Entry stored = TokenStore.get(owner);
            String effective = (stored != null && stored.token != null && !stored.token.isEmpty())
                    ? stored.token : token;

            AuthTokens.register(effective);
            BY_OWNER.put(owner, effective);
            TOKEN_OWNER.put(effective, owner);
            rememberName(player);

            // 监控器坐标以两边的并集为准（文件里可能有 NBT 还没写到的）
            List<String> positions = new ArrayList<String>();
            if (stored != null) positions.addAll(stored.monitors);
            NBTTagList list = persisted.getTagList(MONITORS_KEY, 8);
            for (int i = 0; i < list.tagCount(); i++) {
                String pos = list.getStringTagAt(i);
                if (!positions.contains(pos)) positions.add(pos);
            }
            for (String pos : positions) addMonitor(effective, pos);

            // 文件里还没有这个玩家（首次升级 / 文件被删）：用 NBT 的码补建
            if (stored == null) {
                TokenStore.put(owner, effective, player.getCommandSenderName());
            }
            for (String pos : positions) TokenStore.addMonitor(owner, pos);
        } catch (Throwable t) {
            AEMobile.debug("[AEMobile] 登录补登记 token 失败：" + t);
        }
    }

    // ------------------------------------------------------------ 启动恢复

    /**
     * 重建鉴权表：<b>优先读 world/aemobile/tokens.json</b>，再扫 playerdata 补漏。
     * **不加载区块**（区块留给第一次查询时按需加载）。必须在主线程调（{@code CommonProxy.serverStarted}）。
     *
     * <p>两个来源的取舍：tokens.json 在生成/重置时立即落盘，最接近真实状态；
     * playerdata 只有存档时才更新，可能落后。所以先读文件，再用 playerdata 补齐
     * 文件里没有的玩家（首次升级、或文件被删）。两边都有且不一致时以文件为准。
     */
    public static void loadFromPlayerData() {
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getEntityWorld() == null) return;
            File worldDir = server.getEntityWorld().getSaveHandler().getWorldDirectory();
            loadUserCache(worldDir.getParentFile());

            // 1) 先读独立文件
            TokenStore.init(worldDir);
            int fromFile = 0;
            for (TokenStore.Entry e : TokenStore.all()) {
                adopt(e.owner, e.token, e.name, new ArrayList<String>(e.monitors));
                fromFile++;
            }

            // 2) 再扫 playerdata 补漏（文件里没有的玩家）
            int fromNbt = 0;
            int monitors = 0;
            File dir = new File(worldDir, "playerdata");
            File[] files = dir.listFiles();
            if (files == null) {
                AEMobile.warn("[AEMobile] 找不到 playerdata 目录，token 表只能靠 tokens.json 与玩家登录恢复");
            } else {
                for (File f : files) {
                    if (!f.getName().endsWith(".dat")) continue;
                    NBTTagCompound root;
                    try {
                        FileInputStream in = new FileInputStream(f);
                        try {
                            root = CompressedStreamTools.readCompressed(in);
                        } finally {
                            in.close();
                        }
                    } catch (Exception e) {
                        continue; // 单个玩家数据坏掉不影响其他人
                    }
                    if (root == null) continue;
                    // 注意层级：持久化 NBT 不在根上，而是 root.ForgeData.PlayerPersisted。
                    // （Entity.getEntityData() 读的是 "ForgeData"，PERSISTED_NBT_TAG 是它下面的键。
                    //   2026-10-28 在真实存档上验证过：直接读根始终获取不到。）
                    NBTTagCompound forgeData = root.getCompoundTag(FORGE_DATA_TAG);
                    if (!forgeData.hasKey(EntityPlayer.PERSISTED_NBT_TAG)) continue;

                    NBTTagCompound persisted = forgeData.getCompoundTag(EntityPlayer.PERSISTED_NBT_TAG);
                    String token = persisted.getString(TOKEN_KEY);
                    if (token == null || token.isEmpty()) continue;
                    token = token.toUpperCase(Locale.ROOT);
                    UUID owner = ownerOf(f);
                    if (owner == null) continue;
                    // 文件里已有该玩家：以文件为准，跳过
                    if (BY_OWNER.containsKey(owner)) continue;

                    String lastName = persisted.getString(LAST_NAME_KEY);
                    List<String> positions = new ArrayList<String>();
                    NBTTagList list = persisted.getTagList(MONITORS_KEY, 8);
                    for (int i = 0; i < list.tagCount(); i++) positions.add(list.getStringTagAt(i));
                    adopt(owner, token, lastName, positions);
                    // 迁移进独立文件，下次启动就不必再扫这一条
                    TokenStore.put(owner, token, lastName);
                    for (String pos : positions) TokenStore.addMonitor(owner, pos);
                    monitors += positions.size();
                    fromNbt++;
                }
            }
            AEMobile.info("[AEMobile] 绑定码恢复完成：tokens.json " + fromFile
                    + " 个 / playerdata 补 " + fromNbt + " 个 / 监控器坐标 " + monitors + " 个");
        } catch (Throwable t) {
            AEMobile.error("[AEMobile] 恢复 token 失败：" + t);
        }
    }

    /** 把一条记录装进内存的三张表（owner→token、token→owner、名字、监控器坐标） */
    private static void adopt(UUID owner, String token, String name, List<String> positions) {
        if (owner == null || token == null || token.isEmpty()) return;
        String t = token.toUpperCase(Locale.ROOT);
        AuthTokens.register(t);
        BY_OWNER.put(owner, t);
        TOKEN_OWNER.put(t, owner);
        if (name != null && !name.isEmpty()) LAST_NAME.put(owner, name);
        for (String pos : positions) addMonitor(t, pos);
    }

    /** 解析 "dimid,x,y,z" 并登记到 tilesInTheWorld；格式不对返回 false */
    private static boolean addMonitor(String token, String pos) {
        TileAEMonitor.PosTuple p = parsePos(pos);
        if (p == null) return false;
        TileAEMonitor.tilesInTheWorld
                .computeIfAbsent(token, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                .add(p);
        return true;
    }

    /** "dimid,x,y,z" → PosTuple；格式不对返回 null */
    private static TileAEMonitor.PosTuple parsePos(String pos) {
        if (pos == null) return null;
        String[] parts = pos.split(",");
        if (parts.length != 4) return null;
        int[] v = new int[4];
        try {
            for (int i = 0; i < 4; i++) v[i] = Integer.parseInt(parts[i].trim());
        } catch (NumberFormatException e) {
            return null;
        }
        return new TileAEMonitor.PosTuple(v[0], v[1], v[2], v[3]);
    }
}

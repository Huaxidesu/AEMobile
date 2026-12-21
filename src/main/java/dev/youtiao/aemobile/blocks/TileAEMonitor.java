package dev.youtiao.aemobile.blocks;

import appeng.api.config.Actionable;
import appeng.api.config.CraftingMode;
import appeng.api.networking.crafting.CraftingItemList;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingGrid;
import appeng.api.networking.crafting.ICraftingJob;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.MachineSource;
import appeng.api.networking.security.PlayerSource;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.storage.IMEInventory;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.networking.IGrid;
import appeng.api.networking.security.BaseActionSource;
import appeng.crafting.fast.CraftingJobFast;
import appeng.crafting.v2.CraftingJobV2;
import appeng.me.GridAccessException;
import appeng.me.cache.CraftingGridCache;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.me.helpers.AENetworkProxy;
import appeng.me.helpers.IGridProxyable;
import appeng.util.item.AEFluidStack;
import appeng.util.item.AEItemStack;
import appeng.util.item.IAEStackList;
import appeng.util.item.ItemList;
import com.google.common.collect.ImmutableList;
import com.mojang.authlib.GameProfile;
import dev.youtiao.aemobile.AEMobile;
import dev.youtiao.aemobile.net.StreamState;
import dev.youtiao.aemobile.util.FakePlayerGetCraftFailure;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.util.ForgeDirection;
import org.apache.commons.lang3.tuple.Pair;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.stream.Collectors;

public class TileAEMonitor extends TileEntity {

    private static final GameProfile FAKE_PROFILE = new GameProfile( UUID.randomUUID(), "AEMonitor");
    /**
     * token → 该玩家的所有监控器坐标。
     *
     * <p>必须并发安全：TCP 连接线程会读（getNetworks），主线程会写（放/拆方块、区块加载）。
     * 之前是普通 HashMap + HashSet，HTTP 时代读取频率低，该缺陷未暴露。
     */
    public static Map<String, Set<PosTuple>> tilesInTheWorld = new java.util.concurrent.ConcurrentHashMap<>();

    private PosTuple posTuple;
    private ForgeDirection directionAETile;

    private UUID ownerUUID;

    /**
     * 访问令牌（26 字符 Base32，大写）。玩家放下第一个监控器时自动生成，
     * 之后同玩家的监控器复用同一个；App 粘贴一次即可访问全部。
     * 见 doc/传输协议与安全.md §2。
     */
    private String token;

    /**
     * 回主线程的任务队列。
     *
     * <p>必须用并发队列：写入方是**每连接一个**的 TCP 读线程（30 个玩家 = 30 个线程同时 add），
     * 读取方是主线程的 {@code updateEntity}。原来用 {@code ArrayDeque}，多玩家并发时会丢任务
     * 或破坏队列结构 —— 丢失一个任务就意味着某个 TCP 线程的 {@code ft.get()} 永远等不到结果。
     */
    private final java.util.Queue<QueuedTask> tasks = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /**
     * 排队任务及其仪表标签：提交时记下时刻，主线程执行时统计排队等待与任务体耗时（B0）。
     * 标签沿用指标口径：推送流用 items/cpus/details，一次性请求用 req:xxx，合成操作用 plan/start/cancel。
     */
    private static final class QueuedTask {
        final FutureTask<?> task;
        final String tag;
        final long submittedAtNs;

        QueuedTask(FutureTask<?> task, String tag, long submittedAtNs) {
            this.task = task;
            this.tag = tag;
            this.submittedAtNs = submittedAtNs;
        }
    }

    private void enqueue(FutureTask<?> task, String tag) {
        tasks.add(new QueuedTask(task, tag == null ? "unknown" : tag, System.nanoTime()));
    }

    /** 每 tick 给这些任务的时间预算（纳秒）；超出预算时把剩余任务留到下个 tick，避免单次拖慢整个 tick */
    private static final long TICK_BUDGET_NS = 8_000_000L;
    /** 单个任务超过这个耗时就在日志中记录，便于定位是哪个任务拖慢 tick */
    private static final long SLOW_TASK_MS = 50L;
    /** B4：零 CPU 诊断每个监控器独立限频：状态指纹变化且距上次输出至少 5 分钟才写一次。 */
    private static final long CPU_DIAGNOSIS_MIN_INTERVAL_MS = 5 * 60_000L;
    private final dev.youtiao.aemobile.net.CpuDiagnosisGate cpuDiagnosisGate =
            new dev.youtiao.aemobile.net.CpuDiagnosisGate(CPU_DIAGNOSIS_MIN_INTERVAL_MS);
    /** B4：反射字段只解析一次，避免每次空 CPU 诊断都 getDeclaredField。 */
    private static final java.lang.reflect.Field CPU_CLUSTERS_FIELD = resolveCpuClustersField();

    private static java.lang.reflect.Field resolveCpuClustersField() {
        try {
            java.lang.reflect.Field f = CraftingGridCache.class.getDeclaredField("craftingCPUClusters");
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从已编码一次的 NBT 文本生成图标文件名，避免 getIcon(ItemStack) 再次压缩 NBT。 */
    static String iconFor(String itemName, int meta, String nbtBase64) {
        String name = itemName + "_" + meta + "_tag_" + nbtBase64;
        return String.format("icons/%s.png", name.replace("/", "_").replace(":", "_"));
    }

    String getIcon(ItemStack stack) {
        String name = Item.itemRegistry.getNameForObject(stack.getItem()) + "_" + stack.getItemDamage() +  "_tag_" + TileAEMonitor.writeNBTAsBase64(stack.getTagCompound());
        return String.format("icons/%s.png", name.replace("/","_").replace(":","_"));
    }
    public static class Response<T> {
        private T body;
        private boolean succeed;
        private String message;
        public static <T> Response<T> ofSuccess(T body) {
            Response<T> response = new Response<>();
            response.body = body;
            response.succeed = true;
            return response;
        }
        public static Response ofError(String message) {
            Response response = new Response();
            response.succeed = false;
            response.message = message;
            return response;
        }

        public T getBody() {
            return body;
        }

        public boolean isSucceed() {
            return succeed;
        }

        public String getMessage() {
            return message;
        }
    }

    public class CraftPlan {
        private long bytesUsed;

        public Collection<CraftTaskItem> getPlan() {
            return plan;
        }

        private Collection<CraftTaskItem> plan;

        public long getBytesUsed() {
            return bytesUsed;
        }
    }

    public class ItemStackResponse {
        private String item_name;   //Item.itemRegistry.getNameForObject(stack.getItem())
        private String displayname;
        private int meta;
        private String icon;
        private String nbt;
        private long count;
        private boolean craftable;

        public String getItem_name() {
            return item_name;
        }

        public long getCount() {
            return count;
        }

        public boolean isCraftable() {
            return craftable;
        }

        public int getMeta() {
            return meta;
        }

        public String getNbt() {
            return nbt;
        }

        public String getIcon() {
            return icon;
        }

        public void setIcon(String icon) {
            this.icon = icon;
        }

        public String getDisplayname() {
            return displayname;
        }

        public void setDisplayname(String displayname) {
            this.displayname = displayname;
        }
    }

    public static class CraftRequest {
        private String item_name;   //Item.itemRegistry.getNameForObject(stack.getItem())

        private int meta; //

        private long count;

        private int cpuId;

        private boolean allowMissing;

        private String nbt;

        /** 轻量合成三态：-1 跟随网络默认，0 关闭，1 开启（与游戏内合成面板的开关同源） */
        private int lite;

        public CraftRequest(String item_name, int meta, long count, int cpuId, String nbt, boolean allowMissing, int lite) {
            this.item_name = item_name;
            this.meta = meta;
            this.count = count;
            this.cpuId = cpuId;
            this.allowMissing = allowMissing;
            this.nbt = nbt;
            this.lite = lite;
        }

        public String getItem_name() {
            return item_name;
        }

        public long getCount() {
            return count;
        }

        public int getMeta() {
            return meta;
        }

        public String getNbt() {
            return nbt;
        }

        public boolean isAllowMissing() {
            return allowMissing;
        }

        public int getLite() {
            return lite;
        }
    }

    public static class PosTuple {
        private int dimid;
        private int x;
        private int y;
        private int z;

        public int getX() {
            return x;
        }

        public int getY() {
            return y;
        }

        public int getZ() {
            return z;
        }

        public int getDimid() {
            return dimid;
        }

        public PosTuple(int dimid, int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.dimid = dimid;
        }
        @Override
        public boolean equals(Object o) {
            if(o instanceof PosTuple) {
                if(o == this) {
                    return true;
                }
                return dimid == ((PosTuple) o).dimid && x == ((PosTuple) o).x && y == ((PosTuple) o).y && ((PosTuple) o).z == z;
            }
            return false;
        }
        @Override
        public int hashCode() {
            return (x * 100 + y) * 10 + z;
        }
    }

    public class CraftingCPUInfo {
        private int idx;
        private String cpuName;
        private int meta;
        private String item;
        private String displayname;
        private String icon;
        private String nbt;
        private long storage;
        private long parallelism;
        private long remainingCount;
        /** 本次合成开始时的总数量，用于计算任务进度 */
        private long startCount;
        /** AE2 自动化资源模式（CraftingAllow 枚举名），供 App 按游戏内规则排序 */
        private String allowMode;

        public String getCpuName() {
            return cpuName;
        }

        public String getItem() {
            return item;
        }

        public long getStorage() {
            return storage;
        }

        public long getParallelism() {
            return parallelism;
        }

        public long getRemainingCount() {
            return remainingCount;
        }

        public long getStartCount() {
            return startCount;
        }

        public String getAllowMode() {
            return allowMode;
        }

        public int getMeta() {
            return meta;
        }

        public int getIdx() {
            return idx;
        }

        public void setIdx(int idx) {
            this.idx = idx;
        }

        public String getNbt() {
            return nbt;
        }

        public String getIcon() {
            return icon;
        }

        public void setIcon(String icon) {
            this.icon = icon;
        }

        public String getDisplayname() {
            return displayname;
        }

        public void setDisplayname(String displayname) {
            this.displayname = displayname;
        }
    }

    public class CraftTaskItem {
        private String name;
        private String displayname;
        private int meta;
        private String icon;
        private String nbt;

        private boolean isCrafting;

        private long numberPresent;
        private long numberSent;
        private long numberRemainingToCraft;

        private long missing;

        public String getName() {
            return name;
        }

        public boolean isCrafting() {
            return isCrafting;
        }

        public long getNumberPresent() {
            return numberPresent;
        }

        public long getNumberSent() {
            return numberSent;
        }

        public long getNumberRemainingToCraft() {
            return numberRemainingToCraft;
        }

        public int getMeta() {
            return meta;
        }
        @Override
        public boolean equals(Object o) {
            if(o instanceof CraftTaskItem) {
                return Objects.equals(meta, ((CraftTaskItem) o).meta) && Objects.equals(name, ((CraftTaskItem) o).name);
            } else {
                return false;
            }
        }
        @Override
        public int hashCode() {
            return 100 * meta + name.hashCode();
        }

        public long getMissing() {
            return missing;
        }

        public void setMissing(long missing) {
            this.missing = missing;
        }

        public String getNbt() {
            return nbt;
        }

        public String getIcon() {
            return icon;
        }

        public void setIcon(String icon) {
            this.icon = icon;
        }

        public String getDisplayname() {
            return displayname;
        }

        public void setDisplayname(String displayname) {
            this.displayname = displayname;
        }
    }


    @Override
    public void readFromNBT(NBTTagCompound p_145839_1_) {
        super.readFromNBT(p_145839_1_);
        String uuid = p_145839_1_.getString("ownerUUID");
        if(uuid == null) return;
        ownerUUID = UUID.fromString(uuid);
        // owner 的当前码优先：玩家执行过 /aemobile token reset 后，没加载的区块里
        // 的 tile 仍然存着旧码，这里必须覆盖掉，否则旧码会被重新登记、重新生效。
        String ownerToken = dev.youtiao.aemobile.net.MonitorRegistry.currentToken(ownerUUID);
        String stored = p_145839_1_.hasKey("token") ? p_145839_1_.getString("token") : null;
        if (ownerToken != null && !ownerToken.isEmpty()) {
            token = ownerToken.toUpperCase(java.util.Locale.ROOT);
        } else {
            // 新存档直接有 token；旧存档没有，用 UUID 首段作为后备码（下次放置方块时会换成随机 token）
            token = (stored == null || stored.isEmpty())
                    ? uuid.split("-")[0].toUpperCase(java.util.Locale.ROOT)
                    : stored.toUpperCase(java.util.Locale.ROOT);
        }
        dev.youtiao.aemobile.net.AuthTokens.register(token);
        int[] tuple = p_145839_1_.getIntArray("posTuple");
        posTuple = new PosTuple(tuple[0], tuple[1], tuple[2], tuple[3]);
        String direction = p_145839_1_.getString("direction");
        if(direction != null) directionAETile = ForgeDirection.valueOf(p_145839_1_.getString("direction"));
        TileAEMonitor.tilesInTheWorld.computeIfAbsent(token, (e) -> {
            return java.util.concurrent.ConcurrentHashMap.newKeySet();
        });
        TileAEMonitor.tilesInTheWorld.get(token).add(posTuple);
        // 旧存档（3.0.0 之前）的监控器没有坐标记录。玩家在线时一并补写进其持久化 NBT，
        // 下次启动扫 playerdata 就能恢复注册表，不再依赖「区块被加载过」。
        if (ownerUUID != null && worldObj != null && worldObj.playerEntities != null) {
            for (Object o : worldObj.playerEntities) {
                if (!(o instanceof net.minecraft.entity.player.EntityPlayer)) continue;
                net.minecraft.entity.player.EntityPlayer owner = (net.minecraft.entity.player.EntityPlayer) o;
                if (ownerUUID.equals(owner.getUniqueID())) {
                    dev.youtiao.aemobile.net.MonitorRegistry.rememberMonitor(
                            owner, posTuple.dimid, posTuple.x, posTuple.y, posTuple.z);
                    break;
                }
            }
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound p_145841_1_) {
        super.writeToNBT(p_145841_1_);
        if(ownerUUID == null) return;
        p_145841_1_.setString("ownerUUID", ownerUUID.toString());
        if(token != null) p_145841_1_.setString("token", token);
        p_145841_1_.setIntArray("posTuple", new int[]{posTuple.dimid, posTuple.x, posTuple.y, posTuple.z});
        if(directionAETile != null) {
            p_145841_1_.setString("direction", directionAETile.name());
        }
    }

    @Override
    public void invalidate() {
        super.invalidate();
        if(worldObj == null || worldObj.isRemote) return;
        if(token == null || posTuple == null) return;
        // 区块卸载也会走 invalidate()，不能当成「方块被拆」——
        // 否则 App 一离开监控器附近，注册表中就没有该监控器了（3.0.0 之前的已知问题）。
        // 只有方块确实不存在了，才从注册表移除。
        net.minecraft.block.Block block = worldObj.getBlock(xCoord, yCoord, zCoord);
        if (block instanceof dev.youtiao.aemobile.blocks.BlockAEMonitor) return;
        Set<PosTuple> set = tilesInTheWorld.get(token);
        if (set != null) set.remove(posTuple);
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token == null ? null : token.toUpperCase(java.util.Locale.ROOT);
    }

    public ForgeDirection getDirectionAETile() {
        return directionAETile;
    }

    public void setDirectionAETile(ForgeDirection directionAETile) {
        this.directionAETile = directionAETile;
    }

    public void setOwnerUUID(UUID ownerUUID) {
        this.ownerUUID = ownerUUID;
    }

    public PosTuple getPosTuple() {
        return posTuple;
    }

    public void setPosTuple(PosTuple posTuple) {
        this.posTuple = posTuple;
    }

    public static String writeNBTAsBase64(NBTTagCompound nbt) {
        if(nbt == null) {
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try(DataOutputStream dos = new DataOutputStream(bos)) {
            CompressedStreamTools.write(nbt, dos);
            return Base64.getEncoder().encodeToString(bos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private NBTTagCompound readNBTFromBase64(String s) {
        if(s == null) {
            return null;
        }
        ByteArrayInputStream bis = new ByteArrayInputStream(Base64.getDecoder().decode(s));
        try(DataInputStream dis = new DataInputStream(bis)) {
            return CompressedStreamTools.read(dis);
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public void updateEntity() {
        // 每 tick 只花 TICK_BUDGET_NS 在这些任务上：多人同时开 App 时，队列里可能一次排十几个请求，
        // 全部执行完会把这一 tick 拖长到几百毫秒（玩家看到卡顿/掉 TPS）。剩下的下个 tick 继续。
        long deadline = System.nanoTime() + TICK_BUDGET_NS;
        while (true) {
            QueuedTask entry = tasks.poll();
            if (entry == null) break;
            runTask(entry, System.nanoTime());
            if (System.nanoTime() > deadline) break; // 至少跑一个，之后按预算收手
        }
    }

    private void runTask(QueuedTask entry, long t0) {
        long waitNs = Math.max(0L, t0 - entry.submittedAtNs);
        try {
            entry.task.run();
        } catch (Throwable t) {
            AEMobile.error("[AEMobile] 主线程任务异常: " + t, t);
        }
        long execNs = Math.max(0L, System.nanoTime() - t0);
        dev.youtiao.aemobile.net.Metrics.taskWaitNs(entry.tag, waitNs);
        dev.youtiao.aemobile.net.Metrics.taskExecNs(entry.tag, execNs);
        long ms = execNs / 1_000_000L;
        if (ms >= SLOW_TASK_MS) {
            AEMobile.info("[AEMobile] 主线程任务耗时 " + ms + "ms（" + entry.tag + "，队列剩余 " + tasks.size() + "）");
        }
    }

    /** 一次性请求的兼容入口：保留诊断，但诊断本身由门限限频。 */
    public Response<List<CraftingCPUInfo>> getCraftingCPUInfo() throws ExecutionException, InterruptedException {
        return getCraftingCPUInfo(true, true, "req:cpusOnce");
    }

    public Response<List<CraftingCPUInfo>> getCraftingCPUInfo(boolean diagnose, boolean withLegacy, String tag)
            throws ExecutionException, InterruptedException {
        FutureTask<Response> ft = new FutureTask<>(() -> {
            TileEntity tileEntity = worldObj.getTileEntity(xCoord + directionAETile.offsetX, yCoord + directionAETile.offsetY, zCoord + directionAETile.offsetZ);
            if (tileEntity instanceof IGridProxyable) {
                try {
                    int[] i = {0};
                    List<CraftingCPUInfo> list = ((IGridProxyable) tileEntity).getProxy().getCrafting().getCpus().stream().map(e -> {
                        CraftingCPUInfo craftingCPUInfo = new CraftingCPUInfo();
                        craftingCPUInfo.setIdx(i[0]);
                        craftingCPUInfo.cpuName = e.getName();
                        IAEItemStack finalOutput = e.getFinalOutput();
                        // getRemainingOperations() 是每 tick 的运算预算，常为 0，不能用来判断是否有任务；
                        // 以 AE2 自身的 isBusy() 为准，并读取开始/剩余数量供 App 计算真实进度。
                        if (finalOutput != null && e.isBusy()) {
                            craftingCPUInfo.item = Item.itemRegistry.getNameForObject(finalOutput.getItem());
                            craftingCPUInfo.meta = finalOutput.getItemDamage();
                            craftingCPUInfo.remainingCount = e.getRemainingItemCount();
                            craftingCPUInfo.startCount = e.getStartItemCount();
                            // NBT 只序列化一次：精简负载与推送帧不读 displayname/icon，旧客户端用同一份 NBT 文本生成图标名。
                            ItemStack stack = finalOutput.getItemStack();
                            String nbt = writeNBTAsBase64(stack.getTagCompound());
                            craftingCPUInfo.nbt = nbt;
                            if (withLegacy) {
                                craftingCPUInfo.icon = iconFor(craftingCPUInfo.item, craftingCPUInfo.meta, nbt);
                                craftingCPUInfo.displayname = stack.getDisplayName();
                            }
                        }
                        craftingCPUInfo.parallelism = e.getCoProcessors();
                        craftingCPUInfo.storage = e.getAvailableStorage();
                        craftingCPUInfo.allowMode = e.getCraftingAllowMode() != null
                                ? e.getCraftingAllowMode().name() : "ALLOW_ALL";
                        i[0]++;
                        return craftingCPUInfo;
                    }).collect(Collectors.toList());
                    // 推送流不触发诊断；只有显式 cpusOnce 才进入门限判断（B4）。
                    if (list.isEmpty() && diagnose) logCpuDiagnosis(((IGridProxyable) tileEntity).getProxy());
                    return Response.ofSuccess(list);
                } catch (GridAccessException e) {
                    return Response.ofError(e.getMessage());
                }
            } else {
                return Response.ofError("No ME interface connected to this block. Cannot attach to AE grid.");
            }
        });
        enqueue(ft, tag);
        return ft.get();
    }

    /**
     * 只诊断、不改行为：cpusOnce 返回 0 台时，把「为什么 0 台」写进服务器日志。
     *
     * GTNH 版 AE2 的 CraftingGridCache.getCpus() 用 ActiveCpuIterator 过滤过：
     * 只返回「多方块已成型 && 节点已激活（有电）&& 在这张网里」的 CPU。
     * 所以 App 看到 0 台可能是：CPU 在别的子网 / 没成型 / 没电，三者日志能区分。
     */
    private void logCpuDiagnosis(AENetworkProxy proxy) {
        try {
            int nodes = proxy.getGrid().getNodes().size();
            boolean powered = proxy.getEnergy().isNetworkPowered();
            int total = 0, active = 0, destroyed = 0;
            if (CPU_CLUSTERS_FIELD != null) {
                Object raw = CPU_CLUSTERS_FIELD.get(proxy.getCrafting());
                if (raw instanceof Collection) {
                    for (Object o : (Collection<?>) raw) {
                        if (!(o instanceof CraftingCPUCluster)) continue;
                        CraftingCPUCluster c = (CraftingCPUCluster) o;
                        total++;
                        if (c.isActive()) active++;
                        if (c.isDestroyed()) destroyed++;
                    }
                }
            }
            // 状态指纹只含便宜字段：节点数、供电、CPU 簇数量/激活/销毁。
            // 未变化不写；变化也至少间隔 5 分钟才写一次（B4）。机器类型统计只在真正输出时计算。
            String fingerprint = nodes + "|" + powered + "|" + total + "|" + active + "|" + destroyed;
            if (!cpuDiagnosisGate.shouldLog(fingerprint, System.currentTimeMillis())) return;
            AEMobile.info("[AEMobile] cpusOnce 返回 0 台 → 网格节点 " + nodes + "，网络有电=" + powered
                    + "，本网络 CPU 簇 " + total + " 个（激活 " + active + "，已销毁 " + destroyed + "）"
                    + "，各类机器数：" + machineCounts(proxy.getGrid()));
        } catch (Throwable t) {
            AEMobile.info("[AEMobile] cpusOnce 返回 0 台（诊断失败：" + t + "）");
        }
    }

    /** 诊断用：统计这张网里各类 AE 方块有多少（判断 CPU 墙到底有没有加载/接上） */
    private String machineCounts(appeng.api.networking.IGrid grid) {
        StringBuilder sb = new StringBuilder();
        Class<?>[] classes = {
                appeng.tile.crafting.TileCraftingTile.class,
                appeng.tile.crafting.TileCraftingMonitorTile.class,
                appeng.tile.crafting.TileCraftingStorageTile.class,
                appeng.tile.storage.TileDrive.class,
                appeng.tile.networking.TileController.class,
                appeng.tile.networking.TileCableBus.class,
        };
        for (Class<?> c : classes) {
            try {
                @SuppressWarnings("unchecked")
                Class<? extends appeng.api.networking.IGridHost> gh = (Class<? extends appeng.api.networking.IGridHost>) c;
                sb.append(c.getSimpleName()).append('=').append(grid.getMachines(gh).size()).append(' ');
            } catch (Throwable ignored) {
                sb.append(c.getSimpleName()).append("=? ");
            }
        }
        return sb.toString().trim();
    }

    // --------------------------------------------------- 合成目标栈（物品 / 流体 / 源质）

    /**
     * 把 App 传来的「名字 + meta + NBT」翻译成 AE2 的合成目标栈。
     *
     * <p>物品列表里有两类条目**不是真正的物品**，直接用 ItemStack 建栈会算不出计划：
     * <ul>
     *   <li>流体：{@code ae2fc:fluid_drop} + NBT{Fluid} —— 目标是 {@link AEFluidStack}
     *       （流体样板的输出本来就是流体栈，见 ae2fc 的 FluidPatternDetails）；</li>
     *   <li>源质：{@code thaumicenergistics:essentia} + NBT{Aspect} —— 目标是 TE 的
     *       {@code AEEssentiaStack}，本 mod 不编译依赖 TE，走反射构造。</li>
     * </ul>
     *
     * <p>这两类条目的 NBT 里还有额外写入的 {@code Name} / {@code Color}（只给 App 显示用），
     * 建栈时必须按各自格式重建：AE2 用 NBT 实例判等（{@code AEItemDef.equals}），
     * 多一个键就无法匹配到网络中对应的条目，计划会变成「全部缺失」。
     */
    private IAEStack<?> buildTargetStack(String item, int meta, String nbtBase64, long count) {
        NBTTagCompound tag = readNBTFromBase64(nbtBase64);
        if (StreamState.FLUID_DROP.equals(item) && tag != null) {
            Fluid fluid = FluidRegistry.getFluid(tag.getString("Fluid"));
            if (fluid != null) {
                IAEFluidStack stack = AEFluidStack.create(new FluidStack(fluid, 1));
                stack.setStackSize(count);
                return stack;
            }
        }
        if (StreamState.ESSENTIA.equals(item) && tag != null) {
            IAEStack<?> stack = createEssentiaStack(tag.getString("Aspect"), count);
            if (stack != null) return stack;
        }
        ItemStack itemStack = new ItemStack((Item) Item.itemRegistry.getObject(item), 1, meta);
        itemStack.setTagCompound(tag);
        AEItemStack aeItemStack = AEItemStack.create(itemStack);
        aeItemStack.setStackSize(count);
        return aeItemStack;
    }

    /** 源质栈（反射）：TE 的 AEEssentiaStack(Aspect, long)；没装 TE / 要素名不对返回 null */
    private static IAEStack<?> createEssentiaStack(String aspectTag, long count) {
        if (aspectTag == null || aspectTag.isEmpty()) return null;
        try {
            Class<?> aspectCls = Class.forName("thaumcraft.api.aspects.Aspect");
            Object aspect = aspectCls.getMethod("getAspect", String.class).invoke(null, aspectTag);
            if (aspect == null) return null;
            Class<?> stackCls = Class.forName("thaumicenergistics.common.storage.AEEssentiaStack");
            return (IAEStack<?>) stackCls.getConstructor(aspectCls, long.class).newInstance(aspect, count);
        } catch (Throwable t) {
            AEMobile.info("[AEMobile] 构造源质栈失败(" + aspectTag + "): " + t);
            return null;
        }
    }

    /** 这条栈是不是源质（TE 的 AEEssentiaStack）——它既不是物品也不是流体 */
    private static boolean isEssentiaStack(IAEStack<?> stack) {
        return stack != null && "thaumicenergistics.common.storage.AEEssentiaStack".equals(stack.getClass().getName());
    }

    /** 源质库存（ThaumicEnergistics 注册的第三套 stack type）；没装 TE 返回 null */
    private static IMEMonitor<?> essentiaMonitor(IStorageGrid sg) {
        try {
            Object type = Class.forName("thaumicenergistics.common.storage.AEEssentiaStackType")
                    .getField("ESSENTIA_STACK_TYPE").get(null);
            return sg.getMEMonitor((appeng.api.storage.data.IAEStackType) type);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 反射调用无参方法，失败返回 null（源质的 Aspect 是 TC 的类，编译期拿不到） */
    private static Object callNoArg(Object target, String method) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 源质/流体条目在协议里的 NBT（App 用 Aspect/Fluid 认类型，Name/Color 只用来显示） */
    private static NBTTagCompound essentiaTag(IAEStack<?> stack) {
        Object aspect = callNoArg(stack, "getAspect");
        NBTTagCompound tag = new NBTTagCompound();
        Object tagName = callNoArg(aspect, "getTag");
        Object display = callNoArg(aspect, "getName");
        tag.setString("Aspect", tagName instanceof String ? (String) tagName : "");
        tag.setString("Name", display instanceof String ? (String) display : "");
        Object color = callNoArg(aspect, "getColor");
        tag.setInteger("Color", color instanceof Integer ? ((Integer) color) & 0xFFFFFF : 0xFFFFFF);
        return tag;
    }

    private static NBTTagCompound fluidTag(IAEFluidStack stack) {
        NBTTagCompound tag = new NBTTagCompound();
        if (stack.getFluidStack() != null && stack.getFluidStack().getFluid() != null) {
            tag.setString("Fluid", stack.getFluidStack().getFluid().getName());
            String localized = stack.getFluidStack().getLocalizedName();
            tag.setString("Name", localized != null ? localized : stack.getFluidStack().getFluid().getName());
        }
        try {
            tag.setInteger("Color", stack.getFluid().getColor() & 0xFFFFFF);
        } catch (Throwable ignored) {
        }
        return tag;
    }

    /** 网络里有没有「输出这条栈」的样板。源质/流体的 craftable 标记不一定被 AE2 维护，用它作为后备判定 */
    private boolean hasPatternFor(ICraftingGrid grid, IAEStack<?> stack) {
        if (!(grid instanceof CraftingGridCache)) return false;
        try {
            return !((CraftingGridCache) grid).getCraftingFor(stack, null, 0, worldObj).isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    public Response<CraftPlan> populatePlan(ICraftingJob iCraftingJob) {
        // 必须用 IAEStackList（物品+流体混合列表），不能用 ItemList（物品专用）：
        // CraftingJobV2.populatePlan 会遍历所有已解析任务，把任务里「从网络提取的输入」
        // 写入这个 sink —— 流体配方的任务（ExtractItemResolver 等）会写入 AEFluidStack，
        // ItemList.add 的参数类型是 IAEItemStack，调用边界上强转直接 ClassCastException
        // （ItemList.java:32，2026-10-28 堆栈定位）。
        IAEStackList plan = new IAEStackList();
        iCraftingJob.populatePlan(plan);
        List<CraftTaskItem> itemList = new ArrayList<>();
        TileEntity tileEntity = worldObj.getTileEntity(xCoord + directionAETile.offsetX, yCoord + directionAETile.offsetY, zCoord + directionAETile.offsetZ);
        IGridProxyable gridProxyable = (IGridProxyable) tileEntity;
        final IStorageGrid sg;
        try {
            sg = gridProxyable.getProxy().getGrid().getCache(IStorageGrid.class);
            final IMEInventory<IAEItemStack> items = sg.getItemInventory();
            // 流体/源质各有自己的库存：计划里出现它们时要像物品一样算「网络里已有多少」，
            // 否则 App 会把整份需求都算成缺失（以前流体分支直接硬编码 numberPresent=0）。
            final MachineSource source = new MachineSource((IActionHost) gridProxyable.getProxy().getMachine());
            final IMEMonitor<IAEFluidStack> fluidInv = sg.getFluidInventory();
            final IMEMonitor essentiaInv = essentiaMonitor(sg);
            // 注意：计划里可能有流体（AEFluidStack），不能直接当 IAEItemStack 用 ——
            // 2026-10-28 之前这里会 ClassCastException，整个计划直接失败（比如带酸洗的配方）。
            for (Object entry : plan) {
                if (!(entry instanceof IAEStack)) continue;
                IAEStack stack = (IAEStack) entry;
                CraftTaskItem craftTaskItem = new CraftTaskItem();

                if (stack instanceof IAEItemStack) {
                    IAEItemStack iaeItemStack = (IAEItemStack) stack;
                    craftTaskItem.name = Item.itemRegistry.getNameForObject(iaeItemStack.getItem());
                    craftTaskItem.meta = iaeItemStack.getItemDamage();
                    craftTaskItem.numberRemainingToCraft = iaeItemStack.getCountRequestable();
                    ItemStack itemStack = iaeItemStack.getItemStack();
                    String nbt = writeNBTAsBase64(itemStack.getTagCompound());
                    craftTaskItem.nbt = nbt;
                    craftTaskItem.icon = iconFor(craftTaskItem.name, craftTaskItem.meta, nbt);
                    craftTaskItem.displayname = itemStack.getDisplayName();
                    IAEItemStack missing = iaeItemStack.copy();
                    IAEItemStack toExtract = items.extractItems(iaeItemStack, Actionable.SIMULATE, source);
                    if (toExtract == null) {
                        toExtract = missing.copy();
                        toExtract.setStackSize(0);
                    }
                    craftTaskItem.numberPresent = toExtract.getStackSize();
                    craftTaskItem.setMissing(missing.getStackSize() - toExtract.getStackSize());
                } else if (stack instanceof AEFluidStack) {
                    // 流体统一按 ae2fc 的「流体滴」表示：name=ae2fc:fluid_drop，NBT 里放 Fluid 名，
                    // 和 getAllStoredItems 里流体滴的格式一致，App 端能照常解析。
                    IAEFluidStack fluid = (IAEFluidStack) stack;
                    craftTaskItem.name = StreamState.FLUID_DROP;
                    craftTaskItem.meta = 0;
                    craftTaskItem.numberRemainingToCraft = fluid.getCountRequestable();
                    craftTaskItem.nbt = writeNBTAsBase64(fluidTag(fluid));
                    long present = 0;
                    if (fluidInv != null) {
                        IAEFluidStack got = fluidInv.extractItems(fluid.copy(), Actionable.SIMULATE, source);
                        if (got != null) present = got.getStackSize();
                    }
                    craftTaskItem.numberPresent = present;
                    craftTaskItem.setMissing(Math.max(0, fluid.getStackSize() - present));
                } else if (isEssentiaStack(stack)) {
                    // 源质（神秘时代要素）：name=thaumicenergistics:essentia，NBT 里放 Aspect
                    craftTaskItem.name = StreamState.ESSENTIA;
                    craftTaskItem.meta = 0;
                    craftTaskItem.numberRemainingToCraft = stack.getCountRequestable();
                    craftTaskItem.nbt = writeNBTAsBase64(essentiaTag(stack));
                    long present = 0;
                    if (essentiaInv != null) {
                        Object got = essentiaInv.extractItems(stack.copy(), Actionable.SIMULATE, source);
                        if (got instanceof IAEStack) present = ((IAEStack) got).getStackSize();
                    }
                    craftTaskItem.numberPresent = present;
                    craftTaskItem.setMissing(Math.max(0, stack.getStackSize() - present));
                } else {
                    continue;
                }
                itemList.add(craftTaskItem);
            }
            CraftPlan craftPlan = new CraftPlan();
            craftPlan.bytesUsed = iCraftingJob.getByteTotal();
            craftPlan.plan = itemList;
            return Response.ofSuccess(craftPlan);
        } catch (GridAccessException e) {
            throw new RuntimeException(e);
        }
    }
    /**
     * 建合成任务对象。**必须在主线程做**：CraftingJobV2 的构造函数会去读
     * NetworkMonitor 的存储列表（ItemList.resetStatus），而 ItemList 内部的 fastutil 集合
     * 不是线程安全的 —— 在 TCP 线程访问会破坏主线程正在使用的列表（2026-10-28 崩服事故）。
     */
    public ICraftingJob generateCraftingPlan(String item, int meta, String nbt, long count, int lite)
            throws ExecutionException, InterruptedException {
        FutureTask<ICraftingJob> ft = new FutureTask<>(() -> {
            TileEntity tileEntity = worldObj.getTileEntity(xCoord + directionAETile.offsetX, yCoord + directionAETile.offsetY, zCoord + directionAETile.offsetZ);
            IGridProxyable gridProxyable = (IGridProxyable) tileEntity;
            try {
                // 目标可能是物品 / 流体 / 源质，见 buildTargetStack
                IAEStack<?> target = buildTargetStack(item, meta, nbt, count);
                IGrid grid = gridProxyable.getProxy().getGrid();
                BaseActionSource source = new MachineSource((IActionHost) gridProxyable.getProxy().getMachine());
                // 轻量合成用的就是官方 CraftingGridCache.beginCraftingJob 在 liteMode=true 时
                // 内部构造的那个类，与游戏内 AE 终端的开关同源，这里不另写任何算法
                if (resolveLiteMode(lite, grid)) {
                    return newFastJob(worldObj, grid, source, target, CraftingMode.STANDARD);
                }
                return new CraftingJobV2(worldObj, grid, source, target, CraftingMode.STANDARD, null);
            } catch (GridAccessException e) {
                throw new RuntimeException(e);
            }
        });
        enqueue(ft, "plan");
        return ft.get();
    }

    /**
     * 解析轻量合成的三态开关：-1 跟随网络默认（读 AE2 自己维护的网络级开关，与游戏内一致），
     * 0 强制关闭，1 强制开启。数值本身由 {@code CraftingGridCache} 保存，这里只读取。
     */
    /**
     * 构造官方快速计划对象。目标栈的类型是通配的 {@code IAEStack<?>}，而 CraftingJobFast 的泛型参数
     * 就是目标栈自身的类型，编译器推不出来，所以这里按原始类型构造一次，调用点统一按 {@code ICraftingJob} 使用。
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ICraftingJob newFastJob(World world, IGrid grid, BaseActionSource src, IAEStack<?> target, CraftingMode mode) {
        return new CraftingJobFast(world, grid, src, target, mode, null);
    }

    private boolean resolveLiteMode(int lite, IGrid grid) {
        if (lite == 1) return true;
        if (lite == 0) return false;
        ICraftingGrid cg = grid.getCache(ICraftingGrid.class);
        return cg instanceof CraftingGridCache && ((CraftingGridCache) cg).getLiteCraftingDefault();
    }

    /** 一片模拟的结果：done=true 表示算完了，否则 resolved 是本片结束时的已解析任务数 */
    public static final class PlanShard {
        public final boolean done;
        public final int resolved;

        PlanShard(boolean done, int resolved) {
            this.done = done;
            this.resolved = resolved;
        }
    }

    /**
     * 跑一片模拟（1500 个节点）。同样**必须在主线程**：simulateFor 会读写 AE2 的
     * 合成上下文 / 存储快照，和 tick 里的其它机器（等级维持器、售货机上链舱）抢同一批集合。
     */
    public PlanShard simulatePlanShard(ICraftingJob job, int nodes) throws ExecutionException, InterruptedException {
        FutureTask<PlanShard> ft = new FutureTask<>(() -> {
            // 轻量合成的官方实现（CraftingJobFast）在第一次 simulateFor 里一次性算完，之后一直返回 false
            boolean more = job.simulateFor(nodes);
            return new PlanShard(!more, resolvedTaskCount(job));
        });
        enqueue(ft, "plan");
        return ft.get();
    }

    /** 已解析任务数：两种官方计划实现都把上下文放在 getContext()，对外的统计方法一致 */
    private static int resolvedTaskCount(ICraftingJob job) {
        if (job instanceof CraftingJobV2) {
            return ((CraftingJobV2) job).getContext().getResolvedTasks().size();
        }
        if (job instanceof CraftingJobFast) {
            return ((CraftingJobFast<?>) job).getContext().getResolvedTasks().size();
        }
        return 0;
    }

    public Response<Collection<CraftTaskItem>> getCraftingStatus(int cpuIndex) {
        return getCraftingStatus(cpuIndex, true, "req:detailsOnce");
    }

    public Response<Collection<CraftTaskItem>> getCraftingStatus(int cpuIndex, boolean withLegacy, String metricsTag) {
        TileEntity tileEntity = worldObj.getTileEntity(xCoord + directionAETile.offsetX, yCoord + directionAETile.offsetY, zCoord + directionAETile.offsetZ);
        if(tileEntity instanceof IGridProxyable) {
            try {
                Map<Pair<String, Pair<NBTTagCompound,Integer>>, CraftTaskItem> items = new HashMap<>();
                // 选 CPU + 把任务列表拷出来必须在主线程（CPU 内部集合会被 tick 里的合成进度改动）；
                // 拷出的三个 ItemList 是本方法自建的对象，之后在 TCP 线程遍历没有问题。
                final ItemList pending = new ItemList();
                final ItemList active = new ItemList();
                final ItemList storage = new ItemList();
                FutureTask<Boolean> ft = new FutureTask<>(() -> {
                    ICraftingCPU sel = null;
                    int idx = 0;
                    for (ICraftingCPU cpu : ((IGridProxyable) tileEntity).getProxy().getCrafting().getCpus()) {
                        if (idx == cpuIndex) {
                            sel = cpu;
                            break;
                        }
                        idx++;
                    }
                    if (sel == null) return false;
                    CraftingCPUCluster cluster = (CraftingCPUCluster) sel;
                    if (cluster.getRemainingItemCount() <= 0) return false;
                    cluster.getListOfItem(pending, CraftingItemList.PENDING);
                    cluster.getListOfItem(active, CraftingItemList.ACTIVE);
                    cluster.getListOfItem(storage, CraftingItemList.STORAGE);
                    return true;
                });
                enqueue(ft, metricsTag);
                if (!ft.get()) {
                    return Response.ofSuccess(ImmutableList.of());
                }
                for (IAEItemStack iaeItemStack : pending) {
                    CraftTaskItem craftTaskItem = new CraftTaskItem();
                    craftTaskItem.name = Item.itemRegistry.getNameForObject(iaeItemStack.getItem());
                    craftTaskItem.meta = iaeItemStack.getItemDamage();
                    ItemStack stack = iaeItemStack.getItemStack();
                    NBTTagCompound tagCompound = stack.getTagCompound();
                    String nbt = writeNBTAsBase64(tagCompound);
                    craftTaskItem.nbt = nbt;
                    craftTaskItem.isCrafting = false;
                    craftTaskItem.numberRemainingToCraft = iaeItemStack.getStackSize();
                    if (withLegacy) {
                        craftTaskItem.icon = iconFor(craftTaskItem.name, craftTaskItem.meta, nbt);
                        craftTaskItem.displayname = stack.getDisplayName();
                    }
                    items.put(Pair.of(craftTaskItem.name, Pair.of(tagCompound, craftTaskItem.meta)), craftTaskItem);
                }
                for (IAEItemStack iaeItemStack : active) {
                    CraftTaskItem craftTaskItem;
                    String n = Item.itemRegistry.getNameForObject(iaeItemStack.getItem());
                    int d = iaeItemStack.getItemDamage();
                    ItemStack stack = iaeItemStack.getItemStack();
                    NBTTagCompound tagCompound = stack.getTagCompound();
                    Pair<String, Pair<NBTTagCompound, Integer>> key = Pair.of(n, Pair.of(tagCompound, d));
                    if(items.containsKey(key)) {
                        craftTaskItem = items.get(key);
                    } else {
                        craftTaskItem = new CraftTaskItem();
                        craftTaskItem.name = n;
                        craftTaskItem.meta = d;
                        String nbt = writeNBTAsBase64(tagCompound);
                        craftTaskItem.nbt = nbt;
                        if (withLegacy) {
                            craftTaskItem.icon = iconFor(n, d, nbt);
                            craftTaskItem.displayname = stack.getDisplayName();
                        }
                        items.put(key, craftTaskItem);
                    }
                    craftTaskItem.isCrafting = true;
                    craftTaskItem.numberSent += iaeItemStack.getStackSize();
                }
                for (IAEItemStack iaeItemStack : storage) {
                    CraftTaskItem craftTaskItem;
                    String n = Item.itemRegistry.getNameForObject(iaeItemStack.getItem());
                    int d = iaeItemStack.getItemDamage();
                    ItemStack stack = iaeItemStack.getItemStack();
                    NBTTagCompound tagCompound = stack.getTagCompound();
                    Pair<String, Pair<NBTTagCompound, Integer>> key = Pair.of(n, Pair.of(tagCompound, d));
                    if(items.containsKey(key)) {
                        craftTaskItem = items.get(key);
                    } else {
                        craftTaskItem = new CraftTaskItem();
                        craftTaskItem.name = n;
                        craftTaskItem.meta = d;
                        String nbt = writeNBTAsBase64(tagCompound);
                        craftTaskItem.nbt = nbt;
                        if (withLegacy) {
                            craftTaskItem.icon = iconFor(n, d, nbt);
                            craftTaskItem.displayname = stack.getDisplayName();
                        }
                        items.put(key, craftTaskItem);
                    }
                    craftTaskItem.numberPresent += iaeItemStack.getStackSize();
                }
                Iterator<Map.Entry<Pair<String, Pair<NBTTagCompound, Integer>>, CraftTaskItem>> iterator = items.entrySet().iterator();
                while (iterator.hasNext()) {
                    Map.Entry<Pair<String,  Pair<NBTTagCompound, Integer>>, CraftTaskItem> next = iterator.next();
                    if(next.getValue().numberPresent == 0 && next.getValue().numberRemainingToCraft == 0 && next.getValue().numberSent == 0) {
                        iterator.remove();
                    }
                }
                return Response.ofSuccess(items.values());
            } catch (ExecutionException | InterruptedException e) {
                return Response.ofError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        } else {
            return Response.ofError("No ME interface connected to this block. Cannot attach to AE grid.");
        }
    }
    /**
     * 提交前的 CPU 自查，返回错误码；没问题返回 null。
     *
     * <p>AE2 的 {@code submitJob} 失败时只给一句英文原文，App 无法据此区分
     * 「容量不足」「CPU 忙」「缺料」。这里提前判定，让 App 能给出可操作的提示。
     *
     * <p>容量判据留一成余量：{@code getByteTotal()} 是按当前库存估的，
     * 通常偏大，直接和 {@code getAvailableStorage()} 比会把能跑的 CPU 判死。
     */
    private String precheckCpu(CraftingCPUCluster selected, ICraftingJob job) {
        if (selected == null) {
            return "no_cpu";
        }
        try {
            long need = job == null ? 0L : job.getByteTotal();
            long free = selected.getAvailableStorage();
            // 正在做同一种东西时 AE2 会合并，此时不按剩余容量拦
            if (need > 0 && free * 11L / 10L < need && selected.getFinalOutput() == null) {
                return "cpu_too_small";
            }
        } catch (Throwable t) {
            // 判定失败就交给 AE2 自己决定，不要因为自查反而挡住下单
            AEMobile.info("[AEMobile] CPU 容量自查失败: " + t);
        }
        return null;
    }

    /**
     * 把 AE2 的英文失败原因归成 App 能识别的错误码。
     *
     * <p>认不出的原样返回，保留原始信息便于排查。
     */
    private static String classifySubmitError(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "cpu_busy";
        }
        String text = raw.toLowerCase();
        if (text.contains("not enough") || text.contains("too small") || text.contains("storage")) {
            return "cpu_too_small";
        }
        if (text.contains("busy") || text.contains("already crafting")) {
            return "cpu_busy";
        }
        if (text.contains("missing") || text.contains("not found") || text.contains("no such")) {
            return "missing_material";
        }
        return raw;
    }

    public Response<String> submitCraftJob(CraftRequest request) {
        TileEntity tileEntity = worldObj.getTileEntity(xCoord + directionAETile.offsetX, yCoord + directionAETile.offsetY, zCoord + directionAETile.offsetZ);
        if(tileEntity instanceof IGridProxyable) {
            try {
                IGridProxyable gridProxyable = (IGridProxyable) tileEntity;
                ICraftingGrid cg = null;
                cg = gridProxyable.getProxy().getGrid().getCache(ICraftingGrid.class);
                // 目标可能是物品 / 流体 / 源质（和 plan 用的是同一个翻译函数，
                // 否则「计划能算、下单却按物品去下」会直接失败）
                IAEStack<?> target = buildTargetStack(request.item_name, request.meta, request.getNbt(), request.count);
                ICraftingGrid finalCg = cg;
                final IAEStack<?> finalTarget = target;
                final IGrid finalGrid = gridProxyable.getProxy().getGrid();
                final BaseActionSource finalSource = new MachineSource((IActionHost) gridProxyable.getProxy().getMachine());
                final CraftingMode finalMode = request.allowMissing ? CraftingMode.IGNORE_MISSING : CraftingMode.STANDARD;
                final boolean liteMode = finalCg instanceof CraftingGridCache && resolveLiteMode(request.getLite(), finalGrid);
                // 快速计划在构造后第一次 simulateFor 就会同步算完，必须放进主线程任务：
                // AE2 的 ItemList / 合成上下文不是线程安全的（2026-10-28 崩服事故）
                FutureTask<ICraftingJob> liteTask = new FutureTask<>(() -> {
                    ICraftingJob fastJob = newFastJob(worldObj, finalGrid, finalSource, finalTarget, finalMode);
                    fastJob.simulateFor(0); // 官方快速计划一次算完，同时得出 byteCost 与缺料清单
                    return fastJob;
                });
                Future<ICraftingJob> jobFuture;
                if (liteMode) {
                    enqueue(liteTask, "start");
                    jobFuture = liteTask;
                } else if (finalCg instanceof CraftingGridCache) {
                    jobFuture = ((CraftingGridCache) finalCg).beginCraftingJob(
                            worldObj,
                            finalGrid,
                            finalSource,
                            finalTarget,
                            finalMode,
                            false, // 完整计划走 CraftingJobV2，由 TickHandler 分片模拟
                            null);
                } else {
                    jobFuture = finalCg.beginCraftingJob(worldObj, finalGrid, finalSource, finalTarget, null);
                }
                int i = 0;
                CraftingCPUCluster selected = null;
                for (ICraftingCPU cpu : ((IGridProxyable) tileEntity).getProxy().getCrafting().getCpus()) {
                    // cpuId 就是 cpusOnce 里的 idx（从 0 开始，和 getCraftingStatus / cancelTask 一致）。
                    // 以前这里写的是 cpuId - 1：选 0 号 CPU 永远匹配不上，selected 变 null 后
                    // AE2 会随便挑一台（经常挑到正在忙的那台），App 上的「选 CPU」等于没生效。
                    if (i == request.cpuId) {
                        selected = (CraftingCPUCluster) cpu;
                        break;
                    }
                    i++;
                }
                ICraftingJob iCraftingJob = jobFuture.get();
                // 提交前先自查一遍，给出 App 能识别的错误码。
                // AE2 的 submitJob 失败时只回一句英文原文（甚至是空串），App 无法据此
                // 判断是容量不足、CPU 忙还是缺料，玩家只能一台台手动试。
                String precheck = precheckCpu(selected, iCraftingJob);
                if (precheck != null) {
                    return Response.ofError(precheck);
                }
                final CraftingCPUCluster finalSelected = selected;
                // worldObj 不一定是 WorldServer：GTNH 有 90 多个维度，其中一部分由
                // Galacticraft / PersonalSpace 等模组自行实现 WorldProvider，
                // 这些维度里的 tile 强转成 WorldServer 会抛 ClassCastException，
                // 表现为玩家看到一句 "Cannot invoke WorldServer.func_72860_G()" 的英文异常。
                // 拿不到 WorldServer 时改用主世界的 —— 这个假玩家只用来接收 AE2 的失败提示文本，
                // 挂在哪个世界不影响取文本。
                WorldServer errorWorld = worldObj instanceof WorldServer
                        ? (WorldServer) worldObj
                        : MinecraftServer.getServer() != null
                        ? MinecraftServer.getServer().worldServerForDimension(0)
                        : null;
                if (errorWorld == null) {
                    return Response.ofError("server_world_unavailable");
                }
                FakePlayerGetCraftFailure errorRetriever = new FakePlayerGetCraftFailure(errorWorld, FAKE_PROFILE);
                FutureTask<Response> r = new FutureTask<>(() -> {
                    ICraftingLink g = finalCg.submitJob(
                            iCraftingJob,
                            null,
                            finalSelected,
                            true,
                            new PlayerSource(errorRetriever, (IActionHost) gridProxyable.getProxy().getMachine()));
                    if (g != null) {
                        return Response.ofSuccess("Successfully submitted craft job");
                    } else {
                        return Response.ofError(classifySubmitError(errorRetriever.getErrorMessage()));
                    }
                });
                enqueue(r, "start");
                return r.get();
            } catch (GridAccessException e) {
                return Response.ofError("An exception throwed when accessing AE grid, please try again later.");
            } catch (ExecutionException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        } else {
            return Response.ofError("No ME interface connected to this block. Cannot attach to AE grid.");
        }
    }
    public Response<List<ItemStackResponse>> getAllStoredItems(boolean canCraftOnly) {
        return getAllStoredItems(canCraftOnly, true, "req:itemsOnce");
    }

    public Response<List<ItemStackResponse>> getAllStoredItems(boolean canCraftOnly, boolean withLegacy, String metricsTag) {
        TileEntity tileEntity = worldObj.getTileEntity(xCoord + directionAETile.offsetX, yCoord + directionAETile.offsetY, zCoord + directionAETile.offsetZ);
        if(tileEntity instanceof IGridProxyable) {
            try {
                // getStorageList() 会 resetStatus() 重排内部集合（fastutil，非线程安全），
                // 所以「取列表 + 拷一份快照」都在主线程做；图标/名称这些重活再回 TCP 线程算。
                // 流体是**另一个库存**（getFluidInventory），以前完全没发过，App 里根本看不到流体。
                FutureTask<List<Object>> ft = new FutureTask<>(() -> {
                    IStorageGrid sg = ((IGridProxyable) tileEntity).getProxy().getStorage();
                    List<IAEItemStack> items = new ArrayList<>();
                    for (IAEItemStack s : sg.getItemInventory().getStorageList()) items.add(s);
                    List<IAEFluidStack> fluids = new ArrayList<>();
                    IMEMonitor<IAEFluidStack> fInv = sg.getFluidInventory();
                    if (fInv != null) {
                        for (IAEFluidStack s : fInv.getStorageList()) fluids.add(s);
                    }
                    // 源质（神秘时代）：ThaumicEnergistics 注册的第三套库存，不是物品也不是流体。
                    // 用反射读，没装 TE 的服务器直接跳过。读到的行：[aspect tag, 本地化名, 数量]
                    List<String[]> essentia = new ArrayList<>();
                    try {
                        Object type = Class.forName("thaumicenergistics.common.storage.AEEssentiaStackType")
                                .getField("ESSENTIA_STACK_TYPE").get(null);
                        Object mon = sg.getMEMonitor((appeng.api.storage.data.IAEStackType) type);
                        ICraftingGrid craftingGrid = ((IGridProxyable) tileEntity).getProxy().getGrid().getCache(ICraftingGrid.class);
                        if (mon != null) {
                            for (Object st : (Iterable<?>) ((IMEMonitor) mon).getStorageList()) {
                                Object aspect = st.getClass().getMethod("getAspect").invoke(st);
                                String tag = (String) aspect.getClass().getMethod("getTag").invoke(aspect);
                                String nm = (String) aspect.getClass().getMethod("getName").invoke(aspect);
                                // 源质贴图是白色蒙版，游戏里靠 Aspect.getColor() 上色
                                String color = "16777215";
                                try {
                                    Object c = aspect.getClass().getMethod("getColor").invoke(aspect);
                                    if (c instanceof Integer) color = Integer.toString((Integer) c & 0xFFFFFF);
                                } catch (Throwable ignored) {
                                }
                                // isCraftable() 对源质不一定被维护，再兜一层「网络里有没有输出它的样板」
                                IAEStack<?> es = (IAEStack<?>) st;
                                boolean craftable = es.isCraftable() || hasPatternFor(craftingGrid, es);
                                essentia.add(new String[]{tag, nm, Long.toString(es.getStackSize()), color,
                                        craftable ? "1" : "0"});
                            }
                        }
                    } catch (Throwable ignored) {
                        // 没装 TE / 版本不兼容：静默跳过
                    }
                    List<Object> both = new ArrayList<>(3);
                    both.add(items);
                    both.add(fluids);
                    both.add(essentia);
                    return both;
                });
                enqueue(ft, metricsTag);
                List<Object> both = ft.get();
                @SuppressWarnings("unchecked")
                List<IAEItemStack> snapshot = (List<IAEItemStack>) both.get(0);
                @SuppressWarnings("unchecked")
                List<IAEFluidStack> fluidSnapshot = (List<IAEFluidStack>) both.get(1);
                @SuppressWarnings("unchecked")
                List<String[]> essentiaSnapshot = (List<String[]>) both.get(2);
                List<ItemStackResponse> list = new ArrayList<>();
                for (IAEItemStack iaeItemStack : snapshot) {
                    if(canCraftOnly && !iaeItemStack.isCraftable()) {
                        continue;
                    }
                    ItemStackResponse itemStackResponse = new ItemStackResponse();
                    itemStackResponse.item_name = Item.itemRegistry.getNameForObject(iaeItemStack.getItem());
                    itemStackResponse.meta = iaeItemStack.getItemDamage();
                    // 每个条目只取一次 ItemStack、只编码一次 NBT；旧客户端图标名复用同一份 base64。
                    ItemStack stack = iaeItemStack.getItemStack();
                    String nbt = writeNBTAsBase64(stack.getTagCompound());
                    itemStackResponse.nbt = nbt;
                    itemStackResponse.count = iaeItemStack.getStackSize();
                    itemStackResponse.craftable = iaeItemStack.isCraftable();
                    if (withLegacy) {
                        itemStackResponse.icon = iconFor(itemStackResponse.item_name, itemStackResponse.meta, nbt);
                        itemStackResponse.displayname = stack.getDisplayName();
                    }
                    list.add(itemStackResponse);
                }
                // 流体按 ae2fc:fluid_drop 的既有约定发（App 的 resolveItem 认这个 name + NBT 里的 Fluid），
                // 额外带 Name 供 App 在没有容器映射时作后备显示。
                for (IAEFluidStack fluid : fluidSnapshot) {
                    Fluid f = fluid.getFluid();
                    if (f == null) continue;
                    NBTTagCompound tag = new NBTTagCompound();
                    tag.setString("Fluid", f.getName());
                    tag.setString("Name", fluid.getFluidStack() != null && fluid.getFluidStack().getLocalizedName() != null
                            ? fluid.getFluidStack().getLocalizedName() : f.getName());
                    // 流体颜色：App 用它画「纯色方块 + 水滴」的图标，和游戏里 AE 终端一致
                    try {
                        tag.setInteger("Color", f.getColor() & 0xFFFFFF);
                    } catch (Throwable ignored) {
                    }
                    ItemStackResponse r = new ItemStackResponse();
                    r.item_name = StreamState.FLUID_DROP;
                    r.meta = 0;
                    r.count = fluid.getStackSize();
                    r.craftable = fluid.isCraftable();
                    r.nbt = writeNBTAsBase64(tag);
                    if (withLegacy) {
                        r.displayname = tag.getString("Name");
                        r.icon = "";
                    }
                    list.add(r);
                }
                // 源质：name 统一 thaumicenergistics:essentia，NBT 里带 Aspect（要素 tag）和 Name
                for (String[] e : essentiaSnapshot) {
                    NBTTagCompound tag = new NBTTagCompound();
                    tag.setString("Aspect", e[0]);
                    tag.setString("Name", e[1]);
                    try {
                        tag.setInteger("Color", Integer.parseInt(e[3]));
                    } catch (Exception ignored) {
                    }
                    ItemStackResponse r = new ItemStackResponse();
                    r.item_name = StreamState.ESSENTIA;
                    r.meta = 0;
                    try {
                        r.count = Long.parseLong(e[2]);
                    } catch (NumberFormatException ex) {
                        continue;
                    }
                    // 以前硬编码 false，App 里所有要素都显示「不可合成」；
                    // 现在按网络里是否有输出这个要素的样板（TE 的蒸馏样板）来标
                    r.craftable = e.length > 4 && "1".equals(e[4]);
                    r.nbt = writeNBTAsBase64(tag);
                    if (withLegacy) {
                        r.displayname = e[1];
                        r.icon = "";
                    }
                    list.add(r);
                }
                return Response.ofSuccess(list);
            }  catch (ExecutionException e) {
                throw new RuntimeException(e);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        } else {
            return Response.ofError("No ME interface connected to this block. Cannot attach to AE grid.");
        }
    }

    public void cancelTask(int cpuId) throws ExecutionException, InterruptedException {
        FutureTask<Void> voidFutureTask = new FutureTask<>(() -> {
            IGridProxyable tileEntity = (IGridProxyable) worldObj.getTileEntity(xCoord + directionAETile.offsetX, yCoord + directionAETile.offsetY, zCoord + directionAETile.offsetZ);
            List<Pair<Integer, ICraftingCPU>> cpulist = new ArrayList<>();
            int i = 0;
            try {
                for (ICraftingCPU cpus : tileEntity.getProxy().getCrafting().getCpus()) {
                    if (i == cpuId) {
                        ((CraftingCPUCluster) cpus).cancel();
                    }
                    i++;
                }
            } catch (GridAccessException e) {
                throw new RuntimeException(e);
            }
            return null;
        });
        enqueue(voidFutureTask, "cancel");
        voidFutureTask.get();
    }
}

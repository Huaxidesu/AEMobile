package dev.youtiao.aemobile.net;

import dev.youtiao.aemobile.blocks.TileAEMonitor;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;

/**
 * 三条推送流（items / cpus / tasks）的帧构造。
 *
 * <p>从旧的 AEPanelController 里原样抽出来，帧格式<b>一个字节都没改</b>——
 * App 的 frames.ts 累加器可以继续用。信封：
 *
 * <ul>
 *   <li>{@code {"t":"f","sid":..,"seq":..,"d":[...],"n":{..}}} 全量</li>
 *   <li>{@code {"t":"d","sid":..,"seq":..,"c":[],"a":[],"x":[]}} 增量</li>
 *   <li>{@code {"t":"k","seq":..}} 心跳（内容没变）</li>
 * </ul>
 *
 * <p><b>在网络线程调用</b>（不要在主线程）：tile 的查询内部会等主线程 tick 执行它自己的任务队列，
 * 在主线程调会自己等自己。详见 {@code AeService} 的线程模型说明。
 */
public final class FrameBuilder {

    /**
     * 改名判定的解析缓存。
     *
     * <p>增量帧每次都要判断「这条物品是不是改名物品」并取改名值建键，而 NBT 解析
     * 需要解 base64 再走一遍标签流，一万七千条物品每帧都解析会明显拖慢推送。这里按
     * base64 串缓存改名值（未改名存空串）：改名值是物品自身属性，同一串永远得到同一结论，
     * 缓存不会过期。
     *
     * <p>用有界 LRU：整合包里带 NBT 的物品通常只有几千种，超过上限就淘汰最旧的。
     */
    private static final int RENAME_CACHE_MAX = 8192;
    private static final Map<String, String> RENAME_CACHE =
            new LinkedHashMap<String, String>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > RENAME_CACHE_MAX;
                }
            };

    private FrameBuilder() {
    }

    /**
     * base64 的 NBT → 标签；解不开返回 null。
     *
     * <p>失败不抛异常：一条坏数据不该影响整帧推送。
     */
    private static NBTTagCompound readTag(String nbtBase64) {
        if (nbtBase64 == null || nbtBase64.isEmpty()) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(nbtBase64);
            try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(raw))) {
                return CompressedStreamTools.read(dis);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 读出物品的改名值（{@code display.Name} 去首尾空白）；未改名返回 null。
     *
     * <p>结果按 base64 串缓存，见 {@link #RENAME_CACHE}。
     */
    private static String renameOfItem(String nbtBase64) {
        if (nbtBase64 == null || nbtBase64.isEmpty()) {
            return null;
        }
        String hit = RENAME_CACHE.get(nbtBase64);
        if (hit != null) {
            return hit.isEmpty() ? null : hit;
        }
        String renamed = null;
        NBTTagCompound tag = readTag(nbtBase64);
        if (StreamState.isRenamed(tag)) {
            renamed = tag.getCompoundTag("display").getString("Name").trim();
        }
        RENAME_CACHE.put(nbtBase64, renamed == null ? "" : renamed);
        return renamed;
    }

    /** 这条物品是不是改名物品（带非空的 {@code display.Name}）。 */
    private static boolean isRenamedItem(String nbtBase64) {
        return renameOfItem(nbtBase64) != null;
    }

    /** 错误帧 */
    public static Map<String, Object> error(String message) {
        Map<String, Object> f = new LinkedHashMap<String, Object>();
        f.put("t", "e");
        f.put("m", message);
        return f;
    }

    // ------------------------------------------------------------ items

    public static Map<String, Object> items(TileAEMonitor tile, boolean craftableOnly, StreamState st) {
        TileAEMonitor.Response<List<TileAEMonitor.ItemStackResponse>> resp = tile.getAllStoredItems(craftableOnly);
        if (!resp.isSucceed()) return error(resp.getMessage());

        List<TileAEMonitor.ItemStackResponse> list = resp.getBody();
        Map<String, long[]> current = new LinkedHashMap<String, long[]>();
        for (TileAEMonitor.ItemStackResponse it : list) {
            // 流体滴要带 NBT 才算得出 key（多条流体共用 ae2fc:fluid_drop:0）
            current.put(StreamState.key(it.getItem_name(), it.getMeta(), it.getNbt(), renameOfItem(it.getNbt())),
                    new long[]{it.getCount(), it.isCraftable() ? 1 : 0});
        }

        Map<String, Object> f = new LinkedHashMap<String, Object>();
        if (!st.fullSent) {
            f.put("t", "f");
            f.put("sid", st.sid);
            f.put("seq", st.nextSeq());
            List<Object[]> d = new ArrayList<Object[]>(list.size());
            Map<String, String> nbt = new LinkedHashMap<String, String>();
            int i = 0;
            for (TileAEMonitor.ItemStackResponse it : list) {
                d.add(new Object[]{it.getItem_name(), it.getMeta(), it.getCount(), it.isCraftable()});
                if (it.getNbt() != null) nbt.put(String.valueOf(i), it.getNbt());
                i++;
            }
            f.put("d", d);
            if (!nbt.isEmpty()) f.put("n", nbt);
            st.fullSent = true;
        } else {
            List<Object[]> changed = new ArrayList<Object[]>();
            List<Object[]> added = new ArrayList<Object[]>();
            for (TileAEMonitor.ItemStackResponse it : list) {
                String k = StreamState.key(it.getItem_name(), it.getMeta(), it.getNbt(), renameOfItem(it.getNbt()));
                long[] prev = st.items.get(k);
                long craft = it.isCraftable() ? 1 : 0;
                // 流体滴 / 源质 / 改名物品：同一个 name+meta 下有很多种，行里必须带 NBT。
                // 改名物品的 name+meta 与原始物品相同，只有 display.Name 不同，
                // 不带 NBT 的话 App 侧会把一整套机器覆盖成一条。
                boolean needsNbt = StreamState.needsNbt(it.getItem_name())
                        || isRenamedItem(it.getNbt());
                if (prev == null) {
                    added.add(new Object[]{it.getItem_name(), it.getMeta(), it.getCount(), it.isCraftable(), it.getNbt()});
                } else if (prev[0] != it.getCount() || prev[1] != craft) {
                    changed.add(needsNbt
                            ? new Object[]{it.getItem_name(), it.getMeta(), it.getCount(), it.isCraftable(), it.getNbt()}
                            : new Object[]{it.getItem_name(), it.getMeta(), it.getCount(), it.isCraftable()});
                }
            }
            List<Object> removed = new ArrayList<Object>();
            for (String k : st.items.keySet()) {
                if (!current.containsKey(k)) {
                    // 直接发 key 字符串：流体滴的 key 带 NBT，拆不出 name/meta
                    removed.add(k);
                }
            }
            if (changed.isEmpty() && added.isEmpty() && removed.isEmpty()) {
                f.put("t", "k");
                f.put("seq", st.nextSeq());
            } else {
                f.put("t", "d");
                f.put("sid", st.sid);
                f.put("seq", st.nextSeq());
                if (!changed.isEmpty()) f.put("c", changed);
                if (!added.isEmpty()) f.put("a", added);
                if (!removed.isEmpty()) f.put("x", removed);
            }
        }
        st.items = current;
        st.touch();
        return f;
    }

    // ------------------------------------------------------------- cpus

    public static Map<String, Object> cpus(TileAEMonitor tile, StreamState st) {
        TileAEMonitor.Response<List<TileAEMonitor.CraftingCPUInfo>> resp;
        try {
            resp = tile.getCraftingCPUInfo();
        } catch (Exception e) {
            return error("Internal error");
        }
        if (!resp.isSucceed()) return error(resp.getMessage());

        List<TileAEMonitor.CraftingCPUInfo> list = resp.getBody();
        Map<Integer, String> current = new LinkedHashMap<Integer, String>();
        for (TileAEMonitor.CraftingCPUInfo c : list) {
            current.put(c.getIdx(), cpuSignature(c));
        }

        Map<String, Object> f = new LinkedHashMap<String, Object>();
        if (!st.fullSent) {
            f.put("t", "f");
            f.put("sid", st.sid);
            f.put("seq", st.nextSeq());
            List<Object[]> d = new ArrayList<Object[]>(list.size());
            Map<String, String> nbt = new LinkedHashMap<String, String>();
            int i = 0;
            for (TileAEMonitor.CraftingCPUInfo c : list) {
                d.add(new Object[]{c.getIdx(), c.getCpuName(), c.getStorage(), c.getParallelism(),
                        c.getItem(), c.getMeta(), c.getRemainingCount(), c.getStartCount()});
                if (c.getNbt() != null) nbt.put(String.valueOf(i), c.getNbt());
                i++;
            }
            f.put("d", d);
            if (!nbt.isEmpty()) f.put("n", nbt);
            st.fullSent = true;
        } else {
            List<Object[]> changed = new ArrayList<Object[]>();
            for (TileAEMonitor.CraftingCPUInfo c : list) {
                if (!cpuSignature(c).equals(st.cpus.get(c.getIdx()))) {
                    // v2 增量行：第 5 位为开始时总量，第 6 位为本行 NBT（可为 null）。
                    // 旧 App 只读前 4 位，不受影响；新 App 据此更新进度并清除上一条任务的 NBT。
                    changed.add(new Object[]{c.getIdx(), c.getRemainingCount(), c.getItem(), c.getMeta(),
                            c.getStartCount(), c.getNbt()});
                }
            }
            List<Integer> removed = new ArrayList<Integer>();
            for (Integer idx : st.cpus.keySet()) {
                if (!current.containsKey(idx)) removed.add(idx);
            }
            if (changed.isEmpty() && removed.isEmpty()) {
                f.put("t", "k");
                f.put("seq", st.nextSeq());
            } else {
                f.put("t", "d");
                f.put("sid", st.sid);
                f.put("seq", st.nextSeq());
                if (!changed.isEmpty()) f.put("c", changed);
                if (!removed.isEmpty()) f.put("x", removed);
            }
        }
        st.cpus = current;
        st.touch();
        return f;
    }

    /** 用于判定的轻量签名（不含 cpuName/storage 这些不变字段；含进度与身份 NBT） */
    private static String cpuSignature(TileAEMonitor.CraftingCPUInfo c) {
        String nbt = c.getNbt();
        boolean identity = nbt != null && !nbt.isEmpty()
                && (StreamState.needsNbt(c.getItem()) || renameOfItem(nbt) != null);
        return c.getRemainingCount() + "|" + c.getItem() + "|" + c.getMeta()
                + "|" + c.getStartCount() + "|" + (identity ? nbt : "");
    }

    // ------------------------------------------------------------ tasks

    public static Map<String, Object> tasks(TileAEMonitor tile, int cpuid, StreamState st) {
        TileAEMonitor.Response<Collection<TileAEMonitor.CraftTaskItem>> resp;
        try {
            resp = tile.getCraftingStatus(cpuid);
        } catch (Exception e) {
            return error("Internal error");
        }
        if (!resp.isSucceed()) return error(resp.getMessage());

        Collection<TileAEMonitor.CraftTaskItem> list = resp.getBody();
        Map<String, long[]> current = new LinkedHashMap<String, long[]>();
        Map<String, TileAEMonitor.CraftTaskItem> byKey = new LinkedHashMap<String, TileAEMonitor.CraftTaskItem>();
        for (TileAEMonitor.CraftTaskItem t : list) {
            // 键必须带 NBT：流体滴/源质按完整 NBT，改名物品按改名值，与 App 的 itemKeyOf 一致
            String k = StreamState.key(t.getName(), t.getMeta(), t.getNbt(), renameOfItem(t.getNbt()));
            current.put(k, new long[]{t.getNumberSent(), t.getNumberRemainingToCraft()});
            byKey.put(k, t);
        }

        Map<String, Object> f = new LinkedHashMap<String, Object>();
        if (!st.fullSent) {
            f.put("t", "f");
            f.put("sid", st.sid);
            f.put("seq", st.nextSeq());
            List<Object[]> d = new ArrayList<Object[]>(list.size());
            Map<String, String> nbt = new LinkedHashMap<String, String>();
            int i = 0;
            for (TileAEMonitor.CraftTaskItem t : list) {
                d.add(new Object[]{t.getName(), t.getMeta(), t.getNumberPresent(), t.getNumberSent(),
                        t.getNumberRemainingToCraft(), t.isCrafting(), t.getMissing()});
                if (t.getNbt() != null) nbt.put(String.valueOf(i), t.getNbt());
                i++;
            }
            f.put("d", d);
            if (!nbt.isEmpty()) f.put("n", nbt);
            st.fullSent = true;
        } else {
            List<Object[]> changed = new ArrayList<Object[]>();
            for (Map.Entry<String, long[]> e : current.entrySet()) {
                long[] prev = st.tasks.get(e.getKey());
                long[] now = e.getValue();
                if (prev == null || prev[0] != now[0] || prev[1] != now[1]) {
                    TileAEMonitor.CraftTaskItem t = byKey.get(e.getKey());
                    // v2 增量行带第 5 位 NBT（可为 null），App 用它定位到正确的行
                    changed.add(new Object[]{t.getName(), t.getMeta(), now[0], now[1], t.getNbt()});
                }
            }
            List<String> removed = new ArrayList<String>();
            for (String k : st.tasks.keySet()) {
                if (!current.containsKey(k)) {
                    // 直接发完整 key 字符串：流体滴/源质的 key 含 NBT，改名物品的 key 含改名值，
                    // 拆出 name/meta 再拼回去会丢掉身份信息，导致 App 删不掉对应行。
                    removed.add(k);
                }
            }
            if (changed.isEmpty() && removed.isEmpty()) {
                f.put("t", "k");
                f.put("seq", st.nextSeq());
            } else {
                f.put("t", "d");
                f.put("sid", st.sid);
                f.put("seq", st.nextSeq());
                if (!changed.isEmpty()) f.put("c", changed);
                if (!removed.isEmpty()) f.put("x", removed);
            }
        }
        st.tasks = current;
        st.touch();
        return f;
    }
}

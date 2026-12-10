package dev.youtiao.aemobile.net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.youtiao.aemobile.AEMobile;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 绑定码的独立持久化：{@code <世界目录>/aemobile/tokens.json}。
 *
 * <p><b>为什么要在 world 里单独存一份</b>：绑定码原本只写在玩家的
 * {@code ForgeData.PlayerPersisted.aemobile_token} 里。那份数据有两个弱点：
 * <ul>
 *   <li>它是<b>存档时</b>才落盘的快照。放置监控器生成新码后若未正常存档就重启，
 *       磁盘上那份还是旧状态，启动时重建的鉴权表里没有这枚码，App 拿着正确密码
 *       也会被回 {@code AUTH_FAILED}。</li>
 *   <li>它跟着玩家走，跨服（BungeeCord 多子服）不同步时两边码不同，只能连一边。</li>
 * </ul>
 *
 * <p>本类把「玩家 UUID → 码 + 名字 + 监控器坐标」直接写成 world 下的一个 JSON 文件，
 * 生成、重置、登录时立即落盘，启动时优先读它。玩家 NBT 仍然保留（作为原地备份，
 * 也供未升级的旧版本使用），两边不一致时以本文件为准。
 *
 * <p>写入走「临时文件 + 原子替换」，避免进程在写到一半时被强杀留下半截 JSON。
 */
public final class TokenStore {

    /** world 下的目录名（与 {@code dumps/aemobile} 的调试产物分开，这是存档数据） */
    public static final String DIR_NAME = "aemobile";
    public static final String FILE_NAME = "tokens.json";
    private static final int SCHEMA = 1;

    /**
     * Jackson 延迟创建。
     *
     * <p><b>不能写成静态字段初始化</b>：客户端包（{@code tools/make_client_jar.py}）移除了
     * Jackson 以省下 2 MB，而静态字段初始化会在类加载时就 new 出 ObjectMapper —— 单人游戏
     * 退出时 {@code serverStopping} 调用 {@link #flush()}，类一加载就抛
     * {@code NoClassDefFoundError}，表现为「退出单人存档即崩溃」。
     * 改为首次真正读写文件时才创建：类加载不再依赖 Jackson，客户端缺少该库时只是
     * 不再持久化 tokens.json（单人游戏本来也不需要）。
     */
    private static ObjectMapper mapper;
    /** Jackson 不可用（客户端包）时置位，避免每次调用都重新尝试并刷日志 */
    private static boolean mapperUnavailable;

    /** 保存写入与读取的互斥；写操作很少（放置、重置、登录），不需要更细的粒度 */
    private static final Object LOCK = new Object();

    /** 取 Jackson 实例；客户端包没有这个库时返回 null，调用方按「不持久化」处理 */
    private static ObjectMapper mapper() {
        if (mapper != null) return mapper;
        if (mapperUnavailable) return null;
        try {
            mapper = new ObjectMapper();
            return mapper;
        } catch (Throwable t) {
            mapperUnavailable = true;
            AEMobile.warn("[AEMobile] 当前环境没有 Jackson，绑定码文件将不写入磁盘：" + t);
            return null;
        }
    }

    /** 一条玩家记录；字段可变，改动后置 dirty 再落盘 */
    public static final class Entry {
        public final UUID owner;
        public String token;
        public String name;
        public final Set<String> monitors;

        Entry(UUID owner, String token, String name, Set<String> monitors) {
            this.owner = owner;
            this.token = token;
            this.name = name;
            this.monitors = monitors;
        }
    }

    private static final Map<UUID, Entry> ENTRIES = new LinkedHashMap<UUID, Entry>();
    private static File file;
    private static boolean dirty;

    private TokenStore() {
    }

    // ---------------------------------------------------------------- 读写入口

    /**
     * 绑定世界目录并把文件读进内存。世界启动时调用一次；换世界会重新调用。
     *
     * <p>文件不存在属正常（首次运行），此时表为空，由调用方决定要不要从
     * playerdata 迁移。
     */
    public static void init(File worldDir) {
        synchronized (LOCK) {
            ENTRIES.clear();
            dirty = false;
            file = worldDir == null ? null : new File(new File(worldDir, DIR_NAME), FILE_NAME);
            if (file == null || !file.isFile()) return;
            ObjectMapper jackson = mapper();
            if (jackson == null) return;
            try {
                JsonNode root = jackson.readTree(file);
                Iterator<Map.Entry<String, JsonNode>> it = root.path("players").fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> node = it.next();
                    UUID owner;
                    try {
                        owner = UUID.fromString(node.getKey());
                    } catch (Exception bad) {
                        continue; // 手改坏的键跳过，不影响其余记录
                    }
                    JsonNode value = node.getValue();
                    String token = value.path("token").asText("").trim().toUpperCase(Locale.ROOT);
                    if (token.isEmpty()) continue;
                    Set<String> monitors = new LinkedHashSet<String>();
                    for (JsonNode m : value.path("monitors")) {
                        String pos = m.asText("").trim();
                        if (!pos.isEmpty()) monitors.add(pos);
                    }
                    ENTRIES.put(owner, new Entry(owner, token, value.path("name").asText(""), monitors));
                }
            } catch (Throwable t) {
                AEMobile.warn("[AEMobile] 读取绑定码文件失败（" + file + "）：" + t);
            }
        }
    }

    /** 世界目录下的数据目录，供日志与排查提示用 */
    public static File dirOf(File worldDir) {
        return new File(worldDir, DIR_NAME);
    }

    public static Entry get(UUID owner) {
        if (owner == null) return null;
        synchronized (LOCK) {
            return ENTRIES.get(owner);
        }
    }

    public static Collection<Entry> all() {
        synchronized (LOCK) {
            return new java.util.ArrayList<Entry>(ENTRIES.values());
        }
    }

    public static boolean isEmpty() {
        synchronized (LOCK) {
            return ENTRIES.isEmpty();
        }
    }

    // ---------------------------------------------------------------- 写入

    /** 登记/更新一个玩家的码与名字；名字为空时保留原值 */
    public static void put(UUID owner, String token, String name) {
        if (owner == null || token == null || token.isEmpty()) return;
        synchronized (LOCK) {
            Entry e = ENTRIES.get(owner);
            if (e == null) {
                e = new Entry(owner, token, name, new LinkedHashSet<String>());
                ENTRIES.put(owner, e);
            }
            e.token = token.toUpperCase(Locale.ROOT);
            if (name != null && !name.isEmpty()) e.name = name;
            dirty = true;
        }
        save();
    }

    /** 记一个监控器坐标（"dimid,x,y,z"）；已存在则忽略 */
    public static void addMonitor(UUID owner, String pos) {
        if (owner == null || pos == null || pos.isEmpty()) return;
        boolean changed = false;
        synchronized (LOCK) {
            Entry e = ENTRIES.get(owner);
            if (e == null) return; // 没有码就没有归属，等 put 之后再加
            if (e.monitors.add(pos)) {
                dirty = true;
                changed = true;
            }
        }
        if (changed) save();
    }

    /**
     * 把内存表写回磁盘（原子替换）。没有改动或还没绑定世界目录时直接返回。
     *
     * <p>写失败只记日志：绑定码落不了盘不应阻断玩家进服，内存表照常可用。
     */
    public static void save() {
        synchronized (LOCK) {
            if (!dirty || file == null) return;
            ObjectMapper m = mapper();
            if (m == null) return;
            try {
                ObjectNode root = m.createObjectNode();
                root.put("schema", SCHEMA);
                ObjectNode players = root.putObject("players");
                for (Entry e : ENTRIES.values()) {
                    ObjectNode node = players.putObject(e.owner.toString());
                    node.put("token", e.token);
                    if (e.name != null && !e.name.isEmpty()) node.put("name", e.name);
                    ArrayNode arr = node.putArray("monitors");
                    for (String pos : e.monitors) arr.add(pos);
                }
                File dir = file.getParentFile();
                if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                    AEMobile.warn("[AEMobile] 无法创建绑定码目录：" + dir);
                    return;
                }
                File tmp = new File(file.getPath() + ".tmp");
                m.writerWithDefaultPrettyPrinter().writeValue(tmp, root);
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                dirty = false;
            } catch (Throwable t) {
                AEMobile.warn("[AEMobile] 写入绑定码文件失败（" + file + "）：" + t);
            }
        }
    }

    /** 停服时兜底再写一次，避免有改动因异常路径没落盘 */
    public static void flush() {
        save();
    }

    /** 停止服务器/切换世界时清空内存表 */
    public static void clear() {
        synchronized (LOCK) {
            ENTRIES.clear();
            file = null;
            dirty = false;
        }
    }
}

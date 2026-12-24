package dev.dsmnh.horizon.mod.net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * JSON 工具。
 *
 * <p>之前靠 Spring 的 Jackson 自动序列化 DTO；现在没有 Spring 了，但 DTO 的 getter
 * 形态（{@code item_name} / {@code count} / {@code craftable} …）是 App 的既有契约，
 * 所以仍然用 jackson-databind 按 getter 序列化，不手写 JSON。
 */
public final class Json {

    /**
     * Jackson 延迟创建。
     *
     * <p><b>不要写成静态字段初始化</b>：客户端包（{@code tools/make_client_jar.py}）移除了
     * Jackson，静态初始化会让类加载本身依赖它 —— 单人游戏退出时任何触及本类的清理路径
     * 都会抛 {@code NoClassDefFoundError}（3.7.7 及更早版本的「退出单人存档即崩溃」即此）。
     * 客户端不连接 TCP，正常不会走到这里；万一走到，返回 null 由调用方降级处理。
     */
    private static ObjectMapper mapper;

    private Json() {
    }

    /** 取 Jackson 实例；当前环境没有这个库时返回 null */
    public static ObjectMapper mapper() {
        if (mapper != null) return mapper;
        try {
            mapper = new ObjectMapper();
        } catch (Throwable ignored) {
            // 客户端包没有 Jackson：调用方按「解析/序列化失败」处理
        }
        return mapper;
    }

    public static String write(Object o) {
        ObjectMapper m = mapper();
        if (m == null) throw new IllegalStateException("JSON serialize failed: Jackson 不可用");
        try {
            return m.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialize failed", e);
        }
    }

    public static JsonNode read(byte[] payload) {
        ObjectMapper m = mapper();
        if (m == null) return null;
        try {
            return m.readTree(payload);
        } catch (Exception e) {
            return null;
        }
    }

    public static JsonNode read(String text) {
        ObjectMapper m = mapper();
        if (m == null) return null;
        try {
            return m.readTree(text);
        } catch (Exception e) {
            return null;
        }
    }

    // ---- JsonNode 取值小工具（参数缺失时给默认值，避免 NPE 打到连接上） ----

    public static int intOf(JsonNode p, String key, int def) {
        JsonNode n = p == null ? null : p.get(key);
        return n == null || !n.canConvertToInt() ? def : n.asInt(def);
    }

    public static long longOf(JsonNode p, String key, long def) {
        JsonNode n = p == null ? null : p.get(key);
        return n == null || !n.canConvertToLong() ? def : n.asLong(def);
    }

    public static boolean boolOf(JsonNode p, String key, boolean def) {
        JsonNode n = p == null ? null : p.get(key);
        if (n == null || n.isNull()) return def;
        if (n.isBoolean()) return n.asBoolean(def);
        // 兼容老文档/脚本写的 events:1
        if (n.isInt() || n.isLong()) return n.asInt(0) != 0;
        return n.asBoolean(def);
    }

    public static String strOf(JsonNode p, String key, String def) {
        JsonNode n = p == null ? null : p.get(key);
        return n == null || n.isNull() ? def : n.asText(def);
    }
}

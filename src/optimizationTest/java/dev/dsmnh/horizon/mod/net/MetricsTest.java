package dev.dsmnh.horizon.mod.net;

import com.fasterxml.jackson.databind.JsonNode;

/** B0：排队等待 / 主线程执行 / 序列化拆分，以及有效帧与心跳分离。 */
public final class MetricsTest {

    private MetricsTest() {
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static double num(JsonNode n, String field) {
        check(n.has(field), "缺少字段 " + field + "; json=" + n);
        return n.get(field).asDouble();
    }

    private static void near(double actual, double expected, String message) {
        check(Math.abs(actual - expected) < 0.001, message + ": expected=" + expected + ", actual=" + actual);
    }

    public static int run() {
        int failed = 0;
        try {
            Metrics.reset();
            // 旧口径：两次推送尝试（一次心跳、一次有效增量）
            Metrics.scan("cpus", 10L, true);
            Metrics.frame("cpus", "k", 5);
            Metrics.scan("cpus", 20L, true);
            Metrics.frame("cpus", "d", 100);
            Metrics.effective("cpus", 2_000_000L);
            Metrics.serialize("cpus", 500_000L);
            Metrics.taskWaitNs("cpus", 3_000_000L);
            Metrics.taskExecNs("cpus", 4_000_000L);
            Metrics.querySubmitted("cpus");
            Metrics.cacheHit("cpus");
            Metrics.setStreamInfo("cpus", 3, 1);

            JsonNode root = Json.read(Metrics.json());
            check(root != null, "Metrics.json() 应输出合法 JSON");
            JsonNode cpus = root.get("ops").get("cpus");
            check(cpus != null, "ops.cpus 应存在");
            check(cpus.get("scans").asLong() == 2L, "旧字段 scans 应保留推送尝试次数");
            near(num(cpus, "scanAvgMs"), 15.0, "旧字段 scanAvgMs 应保留平均值");
            near(num(cpus, "scanMaxMs"), 20.0, "旧字段 scanMaxMs 应保留最大值");
            check(cpus.get("heartbeats").asLong() == 1L, "心跳数");
            check(cpus.get("deltaFrames").asLong() == 1L, "增量帧数");
            check(cpus.get("effectiveFrames").asLong() == 1L, "有效帧数不含心跳");
            near(num(cpus, "effectiveAvgMs"), 2.0, "有效帧平均耗时");
            near(num(cpus, "effectiveMaxMs"), 2.0, "有效帧最大耗时");
            check(cpus.get("queries").asLong() == 1L, "真实共享查询次数");
            check(cpus.get("reuseCount").asLong() == 1L, "复用次数");
            near(num(cpus, "waitMs"), 3.0, "排队等待平均");
            near(num(cpus, "waitMaxMs"), 3.0, "排队等待最大");
            near(num(cpus, "execMs"), 4.0, "主线程执行平均");
            near(num(cpus, "execMaxMs"), 4.0, "主线程执行最大");
            near(num(cpus, "mainThreadMs"), 4.0, "mainThreadMs 与主线程执行平均一致");
            near(num(cpus, "serializeMs"), 0.5, "JSON 编码与入队平均耗时");
            near(num(cpus, "serializeMaxMs"), 0.5, "JSON 编码与入队最大耗时");
            check(cpus.get("activeSubs").asInt() == 3, "活跃订阅数");
            check(cpus.get("sources").asInt() == 1, "去重后的轮询源数");

            // 最近 N 次样本分位数
            Metrics.reset();
            for (long v = 1; v <= 5; v++) {
                Metrics.taskWaitNs("items", v * 1_000_000L);
                Metrics.taskExecNs("items", v * 2_000_000L);
                Metrics.serialize("items", v * 100_000L);
            }
            JsonNode items = Json.read(Metrics.json()).get("ops").get("items");
            near(num(items, "waitAvgMs"), 3.0, "waitAvgMs");
            near(num(items, "waitMaxMs"), 5.0, "waitMaxMs");
            near(num(items, "waitP50Ms"), 3.0, "waitP50Ms");
            near(num(items, "waitP95Ms"), 5.0, "waitP95Ms");
            near(num(items, "execAvgMs"), 6.0, "execAvgMs");
            near(num(items, "execP50Ms"), 6.0, "execP50Ms");
            near(num(items, "serializeAvgMs"), 0.3, "serializeAvgMs");
            near(num(items, "serializeP95Ms"), 0.5, "serializeP95Ms");
            check(items.get("effectiveFrames").asLong() == 0L, "没有有效帧时有效帧数为 0");
            near(num(items, "effectiveAvgMs"), 0.0, "没有有效帧时平均值为 0");

            // 旧 scan 保留，reset 清空全部新增字段
            Metrics.reset();
            JsonNode empty = Json.read(Metrics.json());
            check(empty.get("ops").size() == 0, "reset 后 ops 为空");

            System.out.println("PASS MetricsTest");
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL MetricsTest: " + t);
            t.printStackTrace(System.out);
        }
        return failed;
    }
}

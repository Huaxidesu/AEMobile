package dev.dsmnh.horizon.mod.net;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 运行时仪表：只读计数，不改变任何行为。
 *
 * <p>旧字段（{@code scans}/{@code scanAvgMs}/{@code scanMaxMs} 等）保持原有含义：
 * 每次向订阅者交付一帧推送（含心跳与错误帧）记一次 {@code scan}，耗时是从该次
 * 共享查询提交到帧入队的端到端时长，因此仍会被心跳稀释。新字段把口径拆开：
 * <ul>
 *   <li>{@code wait*}：任务提交到主线程开始执行的排队等待（{@link #taskWaitNs}）；</li>
 *   <li>{@code exec*} / {@code mainThread*}：主线程上的任务体耗时（{@link #taskExecNs}）；</li>
 *   <li>{@code serialize*}：JSON 编码、帧封装与入队耗时（{@link #serialize}）；</li>
 *   <li>{@code effectiveFrames}/{@code effectiveAvgMs}/{@code effectiveMaxMs}：只统计
 *       全量 {@code f} 与增量 {@code d} 有效帧，不含心跳与错误帧；</li>
 *   <li>{@code queries}/{@code reuseCount}：实际提交的共享查询次数与复用快照/在途结果的交付次数；</li>
 *   <li>{@code activeSubs}/{@code sources}：该 op 当前活跃订阅数与去重后的轮询源数量。</li>
 * </ul>
 * 所有新耗时单位在 JSON 中均为毫秒，内部用纳秒累计；分位数取最近 {@value #RECENT} 个样本（最近秩法）。
 *
 * <p>开销：每条记录是几次 {@code AtomicLong} 累加与一个 128 槽环形缓冲写入，
 * 相对一次 AE 扫描可以忽略。
 */
public final class Metrics {

    /** 最近样本环形缓冲容量。 */
    public static final int RECENT = 128;

    /** 单项环形样本。 */
    private static final class Ring {
        private final long[] values = new long[RECENT];
        private int size;
        private int next;

        synchronized void add(long v) {
            values[next] = v;
            next = (next + 1) % RECENT;
            if (size < RECENT) size++;
        }

        synchronized long[] snapshot() {
            long[] out = new long[size];
            for (int i = 0; i < size; i++) out[i] = values[i];
            return out;
        }
    }

    /** 单个 op 的累计统计。 */
    public static final class OpStat {
        // ---- 兼容旧字段
        public final AtomicLong scans = new AtomicLong();
        public final AtomicLong scanMs = new AtomicLong();
        public final AtomicLong scanMaxMs = new AtomicLong();
        public final AtomicLong errors = new AtomicLong();
        public final AtomicLong fullFrames = new AtomicLong();
        public final AtomicLong deltaFrames = new AtomicLong();
        public final AtomicLong heartbeats = new AtomicLong();
        public final AtomicLong bytes = new AtomicLong();
        public final AtomicLong bytesMax = new AtomicLong();

        // ---- B0 新增字段
        final AtomicLong effectiveFrames = new AtomicLong();
        final AtomicLong effectiveNs = new AtomicLong();
        final AtomicLong effectiveMaxNs = new AtomicLong();
        final AtomicLong queries = new AtomicLong();
        final AtomicLong reuseCount = new AtomicLong();

        final AtomicLong waitCount = new AtomicLong();
        final AtomicLong waitNs = new AtomicLong();
        final AtomicLong waitMaxNs = new AtomicLong();
        final Ring waitRing = new Ring();

        final AtomicLong execCount = new AtomicLong();
        final AtomicLong execNs = new AtomicLong();
        final AtomicLong execMaxNs = new AtomicLong();
        final Ring execRing = new Ring();

        final AtomicLong serializeCount = new AtomicLong();
        final AtomicLong serializeNs = new AtomicLong();
        final AtomicLong serializeMaxNs = new AtomicLong();
        final Ring serializeRing = new Ring();

        final Ring effectiveRing = new Ring();

        volatile int activeSubs;
        volatile int sources;
    }

    private static final Map<String, OpStat> OPS = new ConcurrentHashMap<String, OpStat>();
    /** 推送调度：每轮 tick 花在 pushDue 上的时间 */
    private static final AtomicLong TICK_COUNT = new AtomicLong();
    private static final AtomicLong TICK_MS = new AtomicLong();
    private static final AtomicLong TICK_MAX_MS = new AtomicLong();
    /** 当前在线连接数 / 订阅数（每次 tick 覆盖写） */
    private static volatile int connections;
    private static volatile int subscriptions;
    private static final long STARTED_AT = System.currentTimeMillis();
    private static volatile long lastDumpAt = System.currentTimeMillis();

    private Metrics() {
    }

    private static OpStat stat(String op) {
        OpStat s = OPS.get(op);
        if (s == null) {
            OPS.putIfAbsent(op, new OpStat());
            s = OPS.get(op);
        }
        return s;
    }

    private static void raiseMax(AtomicLong target, long v) {
        while (true) {
            long cur = target.get();
            if (v <= cur) return;
            if (target.compareAndSet(cur, v)) return;
        }
    }

    /** 一次推送尝试的旧口径耗时（毫秒）：含心跳与错误帧。 */
    public static void scan(String op, long ms, boolean ok) {
        OpStat s = stat(op);
        s.scans.incrementAndGet();
        s.scanMs.addAndGet(ms);
        raiseMax(s.scanMaxMs, ms);
        if (!ok) s.errors.incrementAndGet();
    }

    /** 一帧推送出去的体积与类型；心跳计入 heartbeats，不计入有效帧。 */
    public static void frame(String op, String type, int bytes) {
        OpStat s = stat(op);
        if ("f".equals(type)) s.fullFrames.incrementAndGet();
        else if ("d".equals(type)) s.deltaFrames.incrementAndGet();
        else if ("k".equals(type)) s.heartbeats.incrementAndGet();
        s.bytes.addAndGet(bytes);
        raiseMax(s.bytesMax, bytes);
    }

    /** 一帧全量/增量的有效交付：只统计非心跳、非错误帧。耗时单位纳秒（提交到入队）。 */
    public static void effective(String op, long ns) {
        OpStat s = stat(op);
        if (ns < 0L) ns = 0L;
        s.effectiveFrames.incrementAndGet();
        s.effectiveNs.addAndGet(ns);
        raiseMax(s.effectiveMaxNs, ns);
        s.effectiveRing.add(ns);
    }

    /** 实际提交给执行器/主线程的共享查询次数。 */
    public static void querySubmitted(String op) {
        stat(op).queries.incrementAndGet();
    }

    /** 来自最近成功快照（或同周期在途结果）的交付，没有产生新的共享查询。 */
    public static void cacheHit(String op) {
        stat(op).reuseCount.incrementAndGet();
    }

    /** 主线程任务排队等待时间（纳秒），在 runTask 开始执行前调用。 */
    public static void taskWaitNs(String op, long ns) {
        OpStat s = stat(op);
        if (ns < 0L) ns = 0L;
        s.waitCount.incrementAndGet();
        s.waitNs.addAndGet(ns);
        raiseMax(s.waitMaxNs, ns);
        s.waitRing.add(ns);
    }

    /** 主线程任务体执行时间（纳秒），在 runTask 结束时调用。 */
    public static void taskExecNs(String op, long ns) {
        OpStat s = stat(op);
        if (ns < 0L) ns = 0L;
        s.execCount.incrementAndGet();
        s.execNs.addAndGet(ns);
        raiseMax(s.execMaxNs, ns);
        s.execRing.add(ns);
    }

    /** JSON 编码、协议头封装与发送队列入队耗时（纳秒）。 */
    public static void serialize(String op, long ns) {
        OpStat s = stat(op);
        if (ns < 0L) ns = 0L;
        s.serializeCount.incrementAndGet();
        s.serializeNs.addAndGet(ns);
        raiseMax(s.serializeMaxNs, ns);
        s.serializeRing.add(ns);
    }

    /** 每轮 tick 覆盖写当前 op 的活跃订阅数与去重后的轮询源数。 */
    public static void setStreamInfo(String op, int subs, int sources) {
        OpStat s = stat(op);
        s.activeSubs = subs;
        s.sources = sources;
    }

    /** 一轮推送调度 */
    public static void tick(long ms, int conns, int subs) {
        TICK_COUNT.incrementAndGet();
        TICK_MS.addAndGet(ms);
        raiseMax(TICK_MAX_MS, ms);
        connections = conns;
        subscriptions = subs;
    }

    public static void reset() {
        OPS.clear();
        TICK_COUNT.set(0);
        TICK_MS.set(0);
        TICK_MAX_MS.set(0);
        connections = 0;
        subscriptions = 0;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double ms3(long ns) {
        return Math.round(ns / 1.0e3) / 1.0e3;
    }

    private static double avgMs(AtomicLong ns, AtomicLong count) {
        long n = count.get();
        return n == 0L ? 0.0 : ms3(ns.get() / n);
    }

    private static double pctMs(Ring ring, double p) {
        long[] v = ring.snapshot();
        if (v.length == 0) return 0.0;
        Arrays.sort(v);
        int idx = (int) Math.ceil(p * v.length) - 1;
        if (idx < 0) idx = 0;
        if (idx >= v.length) idx = v.length - 1;
        return ms3(v[idx]);
    }

    /** 统计快照（JSON 文本，也是 /aemobile stats 打印的内容） */
    public static String json() {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        long up = (System.currentTimeMillis() - STARTED_AT) / 1000L;
        root.put("uptimeSec", up);
        root.put("connections", connections);
        root.put("subscriptions", subscriptions);
        Map<String, Object> tick = new LinkedHashMap<String, Object>();
        long ticks = TICK_COUNT.get();
        tick.put("count", ticks);
        tick.put("avgMs", ticks == 0 ? 0 : round(TICK_MS.get() / (double) ticks));
        tick.put("maxMs", TICK_MAX_MS.get());
        root.put("pushTick", tick);
        Map<String, Object> ops = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, OpStat> e : OPS.entrySet()) {
            OpStat s = e.getValue();
            long n = s.scans.get();
            Map<String, Object> o = new LinkedHashMap<String, Object>();
            // ---- 旧字段（compatible）
            o.put("scans", n);
            o.put("scanAvgMs", n == 0 ? 0 : round(s.scanMs.get() / (double) n));
            o.put("scanMaxMs", s.scanMaxMs.get());
            o.put("errors", s.errors.get());
            o.put("fullFrames", s.fullFrames.get());
            o.put("deltaFrames", s.deltaFrames.get());
            o.put("heartbeats", s.heartbeats.get());
            o.put("bytesTotal", s.bytes.get());
            o.put("bytesMax", s.bytesMax.get());
            // ---- B0 新字段
            o.put("effectiveFrames", s.effectiveFrames.get());
            o.put("effectiveAvgMs", avgMs(s.effectiveNs, s.effectiveFrames));
            o.put("effectiveMaxMs", ms3(s.effectiveMaxNs.get()));
            o.put("effectiveP50Ms", pctMs(s.effectiveRing, 0.50));
            o.put("effectiveP95Ms", pctMs(s.effectiveRing, 0.95));
            o.put("queries", s.queries.get());
            o.put("reuseCount", s.reuseCount.get());
            o.put("waitSamples", s.waitCount.get());
            o.put("waitMs", avgMs(s.waitNs, s.waitCount));
            o.put("waitAvgMs", avgMs(s.waitNs, s.waitCount));
            o.put("waitMaxMs", ms3(s.waitMaxNs.get()));
            o.put("waitP50Ms", pctMs(s.waitRing, 0.50));
            o.put("waitP95Ms", pctMs(s.waitRing, 0.95));
            o.put("waitP99Ms", pctMs(s.waitRing, 0.99));
            o.put("execSamples", s.execCount.get());
            o.put("execMs", avgMs(s.execNs, s.execCount));
            o.put("execAvgMs", avgMs(s.execNs, s.execCount));
            o.put("execMaxMs", ms3(s.execMaxNs.get()));
            o.put("execP50Ms", pctMs(s.execRing, 0.50));
            o.put("execP95Ms", pctMs(s.execRing, 0.95));
            o.put("execP99Ms", pctMs(s.execRing, 0.99));
            // 主线程耗时（与 exec* 同源，单独给出便于按文档字段直接读取）
            o.put("mainThreadMs", avgMs(s.execNs, s.execCount));
            o.put("mainThreadMaxMs", ms3(s.execMaxNs.get()));
            o.put("mainThreadP95Ms", pctMs(s.execRing, 0.95));
            o.put("serializeSamples", s.serializeCount.get());
            o.put("serializeMs", avgMs(s.serializeNs, s.serializeCount));
            o.put("serializeAvgMs", avgMs(s.serializeNs, s.serializeCount));
            o.put("serializeMaxMs", ms3(s.serializeMaxNs.get()));
            o.put("serializeP50Ms", pctMs(s.serializeRing, 0.50));
            o.put("serializeP95Ms", pctMs(s.serializeRing, 0.95));
            o.put("serializeP99Ms", pctMs(s.serializeRing, 0.99));
            o.put("activeSubs", s.activeSubs);
            o.put("sources", s.sources);
            ops.put(e.getKey(), o);
        }
        root.put("ops", ops);
        try {
            return Json.write(root);
        } catch (Exception ex) {
            return "{\"error\":\"serialize failed\"}";
        }
    }

    /**
     * 写一份快照到 {@code <dir>/stats.json}。
     * 调用方负责控制频率（现在由 TcpServer 的 500ms tick 里按间隔触发）。
     * 返回 null 表示成功或按间隔跳过，否则为错误说明（由调用方决定如何记录日志）。
     */
    public static synchronized String dump(File dir, long minIntervalMs) {
        long now = System.currentTimeMillis();
        if (minIntervalMs > 0 && now - lastDumpAt < minIntervalMs) return null;
        lastDumpAt = now;
        if (dir == null) return null;
        try {
            if (!dir.exists() && !dir.mkdirs()) return "stats 目录创建失败: " + dir;
            File target = new File(dir, "stats.json");
            Writer w = new OutputStreamWriter(new FileOutputStream(target), StandardCharsets.UTF_8);
            try {
                w.write(json());
            } finally {
                w.close();
            }
        } catch (Exception e) {
            return "stats 写入失败: " + e;
        }
        return null;
    }
}

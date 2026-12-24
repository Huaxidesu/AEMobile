package dev.dsmnh.horizon.mod.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 非聊天监控流的共享调度中心（纯 Java，不访问 Minecraft/AE2）。
 *
 * <p>键由调用方按「监控器身份 + op + 影响结果的参数」拼出；同一键下的全部订阅共享一次
 * 主线程查询只读快照。快照就绪后由 {@link Listener} 回到调度线程，按每个订阅各自的
 * {@code StreamState} 生成全量/增量/心跳帧，连接之间不共享增量状态。
 *
 * <p>线程模型：所有公开方法都用本对象加锁；真正的 AE2 查询通过 {@link Submitter} 交给
 * 独立执行器，{@link #complete} 只能在调度线程（或 {@link #poll} 内的同步提交器）调用。
 * 交付回调在持锁状态下执行，回调内允许重入地退订/关闭连接。
 *
 * <p>周期：同一源上一次刷新完成后，下一次到期时间 = 完成时刻 + 间隔；到期时若上一次
 * 尚未完成则跳过，不补跑、不堆积任务。最近一次成功快照在有效期内可被新订阅复用（B1）；
 * items 快照在全部退订后保留至有效期，新订阅先拿缓存全量，空闲后重新订阅且缓存较旧时
 * 触发一次合并刷新（B5）。
 */
public final class StreamHub<S> {

    /** items 失败快照不缓存；成功快照在空闲后保留最多一个周期。 */
    private static final long ITEM_CACHE_COALESCE_MS = 1_000L;
    /** 空闲 items 快照缓存上限：超过时淘汰最旧的成功快照，避免长时间运行后内存无界增长。 */
    private static final int MAX_IDLE_ITEM_CACHE = 16;

    /** 一次只读查询结果。成功时 {@code body} 必须是构建后不再修改的 DTO 集合，由各连接只读。 */
    public static final class Snapshot {
        public final boolean ok;
        public final Object body;
        /** 非空表示可下发的错误帧（{@code t=e}）；为 null 且 ok=false 表示本次跳过、等下一周期重试。 */
        public final String error;
        public final long completedAtMs;
        public final long completedAtNs;

        private Snapshot(boolean ok, Object body, String error, long completedAtMs, long completedAtNs) {
            this.ok = ok;
            this.body = body;
            this.error = error;
            this.completedAtMs = completedAtMs;
            this.completedAtNs = completedAtNs;
        }

        public static Snapshot success(Object body, long completedAtMs, long completedAtNs) {
            return new Snapshot(true, body, null, completedAtMs, completedAtNs);
        }

        /** 可下发的错误帧（与既有行为一致：返回 {@code t=e} 的推送）。 */
        public static Snapshot error(String error, long completedAtMs, long completedAtNs) {
            return new Snapshot(false, null, error, completedAtMs, completedAtNs);
        }

        /** 查询过程抛异常：与既有行为一致，本次跳过不发帧，下一周期重试。 */
        public static Snapshot failure(long completedAtMs, long completedAtNs) {
            return new Snapshot(false, null, null, completedAtMs, completedAtNs);
        }
    }

    /** 真正执行查询的提交口；实现方决定同步（tps）还是交给独立执行器。 */
    public interface Submitter<S> {
        void submit(StreamHub<S> hub, long ticket, String key, String op, Object payload,
                    long submittedAtNs, long nowMs, long nowNs);
    }

    /** 交付回调：每次结果（含缓存命中）对每个仍活跃的订阅调用一次。 */
    public interface Listener<S> {
        void onSnapshot(S sub, Snapshot snapshot, boolean fromCache, long startedAtNs, long nowMs, long nowNs);
    }

    private static final class Registration<S> {
        final S sub;
        final Entry<S> entry;
        boolean active = true;
        boolean initialPending = true;

        Registration(S sub, Entry<S> entry) {
            this.sub = sub;
            this.entry = entry;
        }
    }

    private static final class Entry<S> {
        final String key;
        final String op;
        final Object payload;
        final long intervalMs;
        final Set<Registration<S>> regs = new LinkedHashSet<Registration<S>>();
        boolean inFlight;
        long ticket;
        long submittedAtNs;
        Snapshot lastSuccess;
        long lastSuccessAtMs;
        long nextRefreshAtMs;

        Entry(String key, String op, Object payload, long intervalMs, long nowMs) {
            this.key = key;
            this.op = op;
            this.payload = payload;
            this.intervalMs = Math.max(1L, intervalMs);
            this.nextRefreshAtMs = nowMs;
        }
    }

    private static final class Pending<S> {
        final long ticket;
        final String key;
        final String op;
        final Object payload;
        final long submittedAtNs;

        Pending(long ticket, String key, String op, Object payload, long submittedAtNs) {
            this.ticket = ticket;
            this.key = key;
            this.op = op;
            this.payload = payload;
            this.submittedAtNs = submittedAtNs;
        }
    }

    private final Map<String, Entry<S>> entries = new LinkedHashMap<String, Entry<S>>();
    private final Map<S, Registration<S>> bySub = new LinkedHashMap<S, Registration<S>>();
    private long ticketSeq;

    private static boolean isItemOp(String op) {
        return "items".equals(op);
    }

    private static boolean isCacheUsable(Entry<?> e, long nowMs) {
        if (e.lastSuccess == null || !e.lastSuccess.ok) return false;
        long age = nowMs - e.lastSuccessAtMs;
        return age >= 0L && age < e.intervalMs;
    }

    /**
     * 登记一个订阅；同一 {@code sub} 重复登记时先移除旧记录。
     * 首次登记或之前已无订阅者时按缓存与周期规则决定是否立即安排刷新。
     */
    public synchronized void register(String key, String op, Object payload, long intervalMs,
                                      S sub, long nowMs, long nowNs) {
        if (key == null || op == null || sub == null) throw new IllegalArgumentException("key/op/sub");
        if (bySub.containsKey(sub)) unregister(sub);
        Entry<S> e = entries.get(key);
        boolean wasIdle;
        if (e == null) {
            e = new Entry<S>(key, op, payload, intervalMs, nowMs);
            entries.put(key, e);
            wasIdle = true;
        } else {
            wasIdle = e.regs.isEmpty();
        }
        Registration<S> reg = new Registration<S>(sub, e);
        e.regs.add(reg);
        bySub.put(sub, reg);
        boolean cacheUsable = isCacheUsable(e, nowMs);
        if (cacheUsable) {
            long age = nowMs - e.lastSuccessAtMs;
            if (isItemOp(e.op) && wasIdle && age > ITEM_CACHE_COALESCE_MS) {
                // B5：空闲后的首次订阅先拿缓存全量，同时安排一次合并刷新
                e.nextRefreshAtMs = Math.min(e.nextRefreshAtMs, nowMs);
            } else {
                // B1：周期内与同一源上的其他订阅者对齐到同一刷新时刻
                e.nextRefreshAtMs = Math.min(e.nextRefreshAtMs, e.lastSuccessAtMs + e.intervalMs);
            }
        } else {
            e.nextRefreshAtMs = Math.min(e.nextRefreshAtMs, nowMs);
        }
    }

    /** 移除订阅（退订、断线、同 sid 被新连接接管时都必须调用）。 */
    public synchronized void unregister(S sub) {
        if (sub == null) return;
        Registration<S> reg = bySub.remove(sub);
        if (reg == null) return;
        reg.active = false;
        Entry<S> e = reg.entry;
        e.regs.remove(reg);
        if (e.regs.isEmpty() && !e.inFlight && !isItemOp(e.op)) {
            if (entries.get(e.key) == e) entries.remove(e.key);
        }
    }

    /**
     * 调度线程每 tick 调用一次：先给新订阅交付可用缓存，再为到期的空闲源提交一次刷新。
     */
    public synchronized void poll(final long nowMs, final long nowNs,
                                 Submitter<S> submitter, Listener<S> listener) {
        // 1. 新订阅的缓存初始帧。回调内可能退订或关闭连接，因此先复制列表再交付。
        List<Registration<S>> initial = new ArrayList<Registration<S>>();
        List<Entry<S>> snapshot = new ArrayList<Entry<S>>(entries.values());
        for (Entry<S> e : snapshot) {
            if (e.regs.isEmpty()) continue;
            boolean usable = isCacheUsable(e, nowMs);
            for (Registration<S> r : new ArrayList<Registration<S>>(e.regs)) {
                if (!r.initialPending) continue;
                r.initialPending = false;
                if (usable) initial.add(r);
            }
        }
        for (Registration<S> r : initial) {
            if (!r.active || !r.entry.regs.contains(r)) continue;
            listener.onSnapshot(r.sub, r.entry.lastSuccess, true, nowNs, nowMs, nowNs);
        }

        // 2. 收集到期源；提交在遍历之外进行，允许同步提交器在 poll 内直接 complete。
        List<Pending<S>> pending = new ArrayList<Pending<S>>();
        snapshot = new ArrayList<Entry<S>>(entries.values());
        for (Entry<S> e : snapshot) {
            if (e.regs.isEmpty() || e.inFlight) continue;
            if (nowMs < e.nextRefreshAtMs) continue;
            e.inFlight = true;
            e.ticket = ++ticketSeq;
            e.submittedAtNs = nowNs;
            pending.add(new Pending<S>(e.ticket, e.key, e.op, e.payload, nowNs));
        }
        for (Pending<S> p : pending) {
            submitter.submit(this, p.ticket, p.key, p.op, p.payload, p.submittedAtNs, nowMs, nowNs);
        }

        // 3. 清理空闲且缓存已失效的源
        snapshot = new ArrayList<Entry<S>>(entries.values());
        for (Entry<S> e : snapshot) {
            if (!e.regs.isEmpty() || e.inFlight) continue;
            if (!isItemOp(e.op) || !isCacheUsable(e, nowMs)) {
                if (entries.get(e.key) == e) entries.remove(e.key);
            }
        }
        // 4. 空闲 items 快照总量封顶（按最近成功时间淘汰最旧）
        while (true) {
            int idle = 0;
            Entry<S> oldest = null;
            for (Entry<S> e : entries.values()) {
                if (!e.regs.isEmpty() || e.inFlight || !isItemOp(e.op) || !isCacheUsable(e, nowMs)) continue;
                idle++;
                if (oldest == null || e.lastSuccessAtMs < oldest.lastSuccessAtMs) oldest = e;
            }
            if (idle <= MAX_IDLE_ITEM_CACHE || oldest == null) break;
            entries.remove(oldest.key);
        }
    }

    /**
     * 查询完成（调度线程调用；同步提交器可在 {@link #poll} 内直接调用）。
     * 结果分发给该源下全部仍活跃的订阅；无订阅者时按缓存规则保留或丢弃。
     */
    public synchronized void complete(long ticket, Snapshot snapshot,
                                      long nowMs, long nowNs, Listener<S> listener) {
        if (snapshot == null) return;
        Entry<S> target = null;
        for (Entry<S> e : entries.values()) {
            if (e.inFlight && e.ticket == ticket) {
                target = e;
                break;
            }
        }
        if (target == null) return; // 任务已取消 / 源已移除：丢弃结果
        target.inFlight = false;
        long completedMs = snapshot.completedAtMs > 0L ? snapshot.completedAtMs : nowMs;
        target.nextRefreshAtMs = completedMs + target.intervalMs;
        if (snapshot.ok) {
            target.lastSuccess = snapshot;
            target.lastSuccessAtMs = completedMs;
        }
        List<Registration<S>> regsCopy = new ArrayList<Registration<S>>(target.regs);
        for (Registration<S> r : regsCopy) {
            if (!r.active || !target.regs.contains(r)) continue;
            r.initialPending = false;
            listener.onSnapshot(r.sub, snapshot, false, target.submittedAtNs, nowMs, nowNs);
        }
    }

    /** 当前各 op 活跃订阅数（统计用）。 */
    public synchronized Map<String, Integer> activeSubscriberCounts() {
        Map<String, Integer> out = new LinkedHashMap<String, Integer>();
        for (Entry<S> e : entries.values()) {
            if (e.regs.isEmpty()) continue;
            Integer old = out.get(e.op);
            out.put(e.op, (old == null ? 0 : old.intValue()) + e.regs.size());
        }
        return out;
    }

    /** 当前各 op 去重后的轮询源数量（统计用）。 */
    public synchronized Map<String, Integer> activeSourceCounts() {
        Map<String, Integer> out = new LinkedHashMap<String, Integer>();
        for (Entry<S> e : entries.values()) {
            if (e.regs.isEmpty()) continue;
            Integer old = out.get(e.op);
            out.put(e.op, (old == null ? 0 : old.intValue()) + 1);
        }
        return out;
    }

    /** 当前保留的源数量（含无订阅但缓存仍有效、等待清理的 items 源，统计/测试用）。 */
    public synchronized int entryCount() {
        return entries.size();
    }
}

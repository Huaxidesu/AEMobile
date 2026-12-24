package dev.dsmnh.horizon.mod.net;

import java.util.ArrayList;
import java.util.List;

/** B1/B2/B5：共享查询、单飞、慢查询跳周期、取消与 items 快照复用（纯 Java 假时钟）。 */
public final class StreamHubTest {

    private StreamHubTest() {
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Submitted {
        long ticket;
        String key;
        String op;
        Object payload;
        long submittedAtNs;
    }

    private static final class Delivered {
        String sub;
        StreamHub.Snapshot snapshot;
        boolean fromCache;
        long startedAtNs;
        long nowMs;
    }

    private static final class Harness {
        final StreamHub<String> hub = new StreamHub<String>();
        final List<Submitted> submitted = new ArrayList<Submitted>();
        final List<Delivered> delivered = new ArrayList<Delivered>();
        final StreamHub.Submitter<String> submitter = new StreamHub.Submitter<String>() {
            @Override
            public void submit(StreamHub<String> h, long ticket, String key, String op, Object payload,
                               long submittedAtNs, long nowMs, long nowNs) {
                Submitted s = new Submitted();
                s.ticket = ticket;
                s.key = key;
                s.op = op;
                s.payload = payload;
                s.submittedAtNs = submittedAtNs;
                submitted.add(s);
            }
        };
        final StreamHub.Listener<String> listener = new StreamHub.Listener<String>() {
            @Override
            public void onSnapshot(String sub, StreamHub.Snapshot snapshot, boolean fromCache,
                                   long startedAtNs, long nowMs, long nowNs) {
                Delivered d = new Delivered();
                d.sub = sub;
                d.snapshot = snapshot;
                d.fromCache = fromCache;
                d.startedAtNs = startedAtNs;
                d.nowMs = nowMs;
                delivered.add(d);
            }
        };

        void poll(long nowMs, long nowNs) {
            hub.poll(nowMs, nowNs, submitter, listener);
        }

        void register(String key, String op, String payload, long intervalMs, String sub, long nowMs, long nowNs) {
            hub.register(key, op, payload, intervalMs, sub, nowMs, nowNs);
        }

        void complete(long ticket, StreamHub.Snapshot snap, long nowMs, long nowNs) {
            hub.complete(ticket, snap, nowMs, nowNs, listener);
        }

        StreamHub.Snapshot success(Object body, long ms, long ns) {
            return StreamHub.Snapshot.success(body, ms, ns);
        }

        StreamHub.Snapshot error(String message, long ms, long ns) {
            return StreamHub.Snapshot.error(message, ms, ns);
        }
    }

    private static void sharedRefreshOncePerCycleForMultipleSubscribers() {
        Harness h = new Harness();
        for (String s : new String[]{"a", "b", "c"}) {
            h.register("k1", "cpus", "p", 5_000L, s, 0L, 0L);
        }
        h.poll(0L, 0L);
        check(h.submitted.size() == 1, "三个订阅同一周期只应提交一次查询，实际 " + h.submitted.size());
        long t1 = h.submitted.get(0).ticket;
        check(h.delivered.isEmpty(), "查询未完成前不应交付");
        StreamHub.Snapshot snap = h.success("snap", 100L, 100L);
        h.complete(t1, snap, 100L, 100L);
        check(h.delivered.size() == 3, "一次查询结果应分发给三个订阅");
        for (Delivered d : h.delivered) {
            check(d.snapshot == snap, "三个订阅应拿到同一个只读快照");
            check(!d.fromCache, "本次结果不是缓存命中");
            check(d.startedAtNs == 0L, "交付耗时应从查询提交时刻起算");
        }
        h.poll(4_900L, 4_900L);
        check(h.submitted.size() == 1, "周期未到不应再次查询");
        h.poll(5_100L, 5_100L);
        check(h.submitted.size() == 2, "下一个周期应只提交一次查询");
        check(h.hub.activeSourceCounts().get("cpus") == 1, "去重后的轮询源应为 1");
        check(h.hub.activeSubscriberCounts().get("cpus") == 3, "活跃订阅应为 3");
        for (String s : new String[]{"a", "b", "c"}) h.hub.unregister(s);
        h.poll(12_000L, 12_000L);
        check(h.submitted.size() == 2, "无订阅者后不应继续查询");
        check(!h.hub.activeSourceCounts().containsKey("cpus"), "无订阅者后轮询源应清零");
    }

    private static void lateSubscriberJoinsInFlightWithoutSecondSubmit() {
        Harness h = new Harness();
        h.register("k1", "cpus", "p", 5_000L, "a", 0L, 0L);
        h.poll(0L, 0L);
        long t1 = h.submitted.get(0).ticket;
        h.register("k1", "cpus", "p", 5_000L, "b", 2_500L, 2_500L);
        h.poll(2_500L, 2_500L);
        check(h.submitted.size() == 1, "查询进行中加入的到期订阅不应再排队");
        h.complete(t1, h.success("snap", 3_000L, 3_000L), 3_000L, 3_000L);
        check(h.delivered.size() == 2, "进行中加入的订阅应复用本次结果");
    }

    private static void slowRefreshSkipsCyclesWithoutPiling() {
        Harness h = new Harness();
        h.register("k1", "cpus", "p", 5_000L, "a", 0L, 0L);
        h.poll(0L, 0L);
        long t1 = h.submitted.get(0).ticket;
        // 查询到 7 秒才完成：期间不应重复提交，周期也不应按 5 秒追赶
        for (long t = 500L; t <= 6_500L; t += 500L) {
            h.poll(t, t);
            check(h.submitted.size() == 1, "慢查询未完成时不应堆积任务，t=" + t);
        }
        h.complete(t1, h.success("snap", 7_000L, 7_000L), 7_000L, 7_000L);
        check(h.delivered.size() == 1, "慢查询完成后交付一次");
        h.poll(7_000L, 7_000L);
        check(h.submitted.size() == 1, "完成后不应立即补跑，下一周期为完成时刻 + 间隔");
        h.poll(11_900L, 11_900L);
        check(h.submitted.size() == 1, "11.9 秒仍在周期内");
        h.poll(12_000L, 12_000L);
        check(h.submitted.size() == 2, "12 秒应启动下一次查询");
    }

    private static void cachedSnapshotReusedWithinIntervalForNewSubscriber() {
        Harness h = new Harness();
        h.register("k1", "cpus", "p", 5_000L, "a", 0L, 0L);
        h.poll(0L, 0L);
        long t1 = h.submitted.get(0).ticket;
        StreamHub.Snapshot snap = h.success("snap", 100L, 100L);
        h.complete(t1, snap, 100L, 100L);
        h.delivered.clear();
        h.register("k1", "cpus", "p", 5_000L, "b", 1_000L, 1_000L);
        h.poll(1_000L, 1_000L);
        check(h.submitted.size() == 1, "周期内新订阅应复用最近一次成功快照");
        check(h.delivered.size() == 1, "新订阅应立即收到缓存快照");
        check(h.delivered.get(0).sub.equals("b") && h.delivered.get(0).fromCache, "应为来自缓存的交付");
        check(h.delivered.get(0).snapshot == snap, "应复用同一个只读快照");
        h.poll(5_100L, 5_100L);
        check(h.submitted.size() == 2, "到共享周期的下一刷新时刻只再查询一次");
        long t2 = h.submitted.get(1).ticket;
        h.delivered.clear();
        h.complete(t2, h.success("snap2", 5_200L, 5_200L), 5_200L, 5_200L);
        check(h.delivered.size() == 2, "刷新结果应分发给两个订阅");
    }

    private static void differentKeysDoNotShare() {
        Harness h = new Harness();
        h.register("monitorA|cpus", "cpus", "pa", 5_000L, "a", 0L, 0L);
        h.register("monitorB|cpus", "cpus", "pb", 5_000L, "b", 0L, 0L);
        h.poll(0L, 0L);
        check(h.submitted.size() == 2, "不同监控器/参数不互相复用");
        check(!h.submitted.get(0).payload.equals(h.submitted.get(1).payload), "载荷应各自保留");
        h.complete(h.submitted.get(0).ticket, h.success("A", 100L, 100L), 100L, 100L);
        check(h.delivered.size() == 1 && h.delivered.get(0).sub.equals("a"), "结果只交付给对应订阅");
    }

    private static void errorNotCachedAndRetriesNextCycle() {
        Harness h = new Harness();
        h.register("k1", "cpus", "p", 5_000L, "a", 0L, 0L);
        h.poll(0L, 0L);
        long t1 = h.submitted.get(0).ticket;
        StreamHub.Snapshot err = h.error("未就绪", 100L, 100L);
        h.complete(t1, err, 100L, 100L);
        check(h.delivered.size() == 1 && !h.delivered.get(0).snapshot.ok, "错误应交付且不缓存为成功快照");
        h.register("k1", "cpus", "p", 5_000L, "b", 200L, 200L);
        h.poll(200L, 200L);
        check(h.delivered.size() == 1, "错误快照不应作为缓存初始交付");
        check(h.submitted.size() == 2, "无成功快照时新订阅应立即触发一次查询");
        long t2 = h.submitted.get(1).ticket;
        h.complete(t2, h.success("ok", 300L, 300L), 300L, 300L);
        check(h.delivered.size() == 3, "两个订阅都应收到成功结果");
        h.poll(5_299L, 5_299L);
        check(h.submitted.size() == 2, "成功完成时刻 + 间隔之前不应再查询");
        h.poll(5_300L, 5_300L);
        check(h.submitted.size() == 3, "下一周期按成功完成时刻 + 间隔计算");
    }

    private static void itemsCacheSurvivesLastUnsubscribeAndCoalescesNewSubs() {
        Harness h = new Harness();
        h.register("m1|items|true", "items", "p", 600_000L, "a", 0L, 0L);
        h.poll(0L, 0L);
        long t1 = h.submitted.get(0).ticket;
        StreamHub.Snapshot first = h.success("items-v1", 100L, 100L);
        h.complete(t1, first, 100L, 100L);
        h.hub.unregister("a");
        h.poll(1_000L, 1_000L);
        check(h.submitted.size() == 1, "全部退订后不再轮询");
        h.delivered.clear();
        h.register("m1|items|true", "items", "p", 600_000L, "b", 1_500L, 1_500L);
        h.poll(1_500L, 1_500L);
        check(h.delivered.size() == 1 && h.delivered.get(0).fromCache, "新订阅先收到缓存全量");
        check(h.delivered.get(0).snapshot == first, "缓存快照应跨订阅复用");
        check(h.submitted.size() == 2, "缓存较旧时新订阅应安排一次合并刷新");
        long t2 = h.submitted.get(1).ticket;
        h.complete(t2, h.success("items-v2", 1_600L, 1_600L), 1_600L, 1_600L);
        check(h.delivered.size() == 2 && !h.delivered.get(1).fromCache, "刷新后应交付新快照用于增量");
        // 距离上一次成功只过了 50ms，新订阅不应再触发一次查询
        h.register("m1|items|true", "items", "p", 600_000L, "c", 1_650L, 1_650L);
        h.poll(1_650L, 1_650L);
        check(h.submitted.size() == 2, "短时间内的新订阅应合并到同一次刷新");
        check(h.delivered.size() == 3 && h.delivered.get(2).fromCache, "后到的订阅仍先拿到缓存全量");
        h.poll(100_000L, 100_000L);
        check(h.submitted.size() == 2, "物品流下一个周期仍是上一次成功完成时刻 + 600 秒");
        h.poll(601_600L, 601_600L);
        check(h.submitted.size() == 3, "600 秒周期到点后刷新一次");
    }

    private static void unsubscribedBeforeCompletionGetsNoDelivery() {
        Harness h = new Harness();
        h.register("k1", "cpus", "p", 5_000L, "a", 0L, 0L);
        h.poll(0L, 0L);
        long t1 = h.submitted.get(0).ticket;
        h.hub.unregister("a");
        h.complete(t1, h.success("snap", 100L, 100L), 100L, 100L);
        check(h.delivered.isEmpty(), "完成前退订的连接不应再收到帧");
        h.poll(5_000L, 5_000L);
        check(h.submitted.size() == 1, "已无订阅时不再提交下一轮");
    }

    private static void listenerCanUnregisterReentrantly() {
        final StreamHub<String> hub = new StreamHub<String>();
        final List<String> got = new ArrayList<String>();
        final List<Long> submitted = new ArrayList<Long>();
        final StreamHub.Submitter<String> submitter = new StreamHub.Submitter<String>() {
            @Override
            public void submit(StreamHub<String> h, long ticket, String key, String op, Object payload,
                               long submittedAtNs, long nowMs, long nowNs) {
                submitted.add(Long.valueOf(ticket));
            }
        };
        final StreamHub.Listener<String> listener = new StreamHub.Listener<String>() {
            @Override
            public void onSnapshot(String sub, StreamHub.Snapshot snapshot, boolean fromCache,
                                   long startedAtNs, long nowMs, long nowNs) {
                got.add(sub);
                if ("a".equals(sub)) hub.unregister("a");
            }
        };
        hub.register("k1", "cpus", "p", 5_000L, "a", 0L, 0L);
        hub.register("k1", "cpus", "p", 5_000L, "b", 0L, 0L);
        hub.poll(0L, 0L, submitter, listener);
        hub.complete(submitted.get(0).longValue(), StreamHub.Snapshot.success("snap", 100L, 100L), 100L, 100L, listener);
        check(got.size() == 2 && got.contains("a") && got.contains("b"), "交付回调内退订不应中断其他订阅者");
        check(hub.activeSubscriberCounts().get("cpus") == 1, "退订后订阅计数应更新");
    }

    private static void inlineSubmitterCanCompleteDuringPoll() {
        final Harness h = new Harness();
        final StreamHub.Submitter<String> inline = new StreamHub.Submitter<String>() {
            @Override
            public void submit(StreamHub<String> hub, long ticket, String key, String op, Object payload,
                               long submittedAtNs, long nowMs, long nowNs) {
                h.submitted.add(new Submitted());
                hub.complete(ticket, StreamHub.Snapshot.success("inline", nowMs, nowNs), nowMs, nowNs, h.listener);
            }
        };
        h.register("k1", "tps", "p", 5_000L, "a", 0L, 0L);
        h.hub.poll(0L, 0L, inline, h.listener);
        check(h.submitted.size() == 1, "同步查询也应走一次提交");
        check(h.delivered.size() == 1 && h.delivered.get(0).snapshot.ok, "同步查询结果应在同一 tick 交付");
        h.hub.poll(5_100L, 5_100L, inline, h.listener);
        check(h.submitted.size() == 2, "同步查询的下一周期按完成时刻计算");
    }

    public static int run() {
        int failed = 0;
        String[] names = {
                "sharedRefreshOncePerCycleForMultipleSubscribers",
                "lateSubscriberJoinsInFlightWithoutSecondSubmit",
                "slowRefreshSkipsCyclesWithoutPiling",
                "cachedSnapshotReusedWithinIntervalForNewSubscriber",
                "differentKeysDoNotShare",
                "errorNotCachedAndRetriesNextCycle",
                "itemsCacheSurvivesLastUnsubscribeAndCoalescesNewSubs",
                "unsubscribedBeforeCompletionGetsNoDelivery",
                "listenerCanUnregisterReentrantly",
                "inlineSubmitterCanCompleteDuringPoll"
        };
        for (String name : names) {
            try {
                if ("sharedRefreshOncePerCycleForMultipleSubscribers".equals(name)) sharedRefreshOncePerCycleForMultipleSubscribers();
                else if ("lateSubscriberJoinsInFlightWithoutSecondSubmit".equals(name)) lateSubscriberJoinsInFlightWithoutSecondSubmit();
                else if ("slowRefreshSkipsCyclesWithoutPiling".equals(name)) slowRefreshSkipsCyclesWithoutPiling();
                else if ("cachedSnapshotReusedWithinIntervalForNewSubscriber".equals(name)) cachedSnapshotReusedWithinIntervalForNewSubscriber();
                else if ("differentKeysDoNotShare".equals(name)) differentKeysDoNotShare();
                else if ("errorNotCachedAndRetriesNextCycle".equals(name)) errorNotCachedAndRetriesNextCycle();
                else if ("itemsCacheSurvivesLastUnsubscribeAndCoalescesNewSubs".equals(name)) itemsCacheSurvivesLastUnsubscribeAndCoalescesNewSubs();
                else if ("unsubscribedBeforeCompletionGetsNoDelivery".equals(name)) unsubscribedBeforeCompletionGetsNoDelivery();
                else if ("listenerCanUnregisterReentrantly".equals(name)) listenerCanUnregisterReentrantly();
                else inlineSubmitterCanCompleteDuringPoll();
                System.out.println("PASS StreamHubTest." + name);
            } catch (Throwable t) {
                failed++;
                System.out.println("FAIL StreamHubTest." + name + ": " + t);
                t.printStackTrace(System.out);
            }
        }
        return failed;
    }
}

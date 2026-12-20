package dev.youtiao.aemobile.net;

import dev.youtiao.aemobile.AEMobile;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TCP 监听器（协议 3.0.0 的唯一入口，默认 44444）。
 *
 * <p>2026-10-27 起 mod 不再内嵌 Tomcat/Spring：HTTP 那套被阿里云备案拦截
 * （按 Host 头判断，非 80/443 也拦），而裸 TCP 不受影响。
 *
 * <p>一个进程只允许一个实例；服务器启停时由 CommonProxy 调用 {@link #start(int)} / {@link #stop()}。
 */
public final class TcpServer {

    /** 并发连接上限（自己人用，几个人足够；防止被当端口扫描器打） */
    private static final int MAX_CONNECTIONS = 32;
    /** 超过这个时间没收到任何帧就断开（客户端每 20s 发 PING） */
    private static final long IDLE_TIMEOUT_MS = 180000L;
    /** 推送调度粒度：500ms，让 5s 的流抖动不超过半秒 */
    private static final long TICK_MS = 500L;
    /** 共享查询的独立执行器线程数：调度线程只负责编排与交付，不再阻塞等待主线程。 */
    private static final int STREAM_WORKERS = 2;
    /** 非聊天流中，TPS 只读内存快照、不进主线程，直接在调度线程同步完成，避免被慢查询拖住。 */
    private static final String TPS_OP = "tps";

    private static TcpServer instance;

    private final ServerSocket serverSocket;
    private final Set<TcpConnection> connections = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService ticker;
    /** 非聊天流共享调度中心：键 = token+监控器坐标+op+影响结果的参数。 */
    private final StreamHub<TcpConnection.Sub> hub = new StreamHub<TcpConnection.Sub>();
    /** 查询执行器：所有 tile 查询仍由 TileAEMonitor 的任务队列回到主线程，这里只等待结果。 */
    private final ExecutorService streamExecutor;
    /** 执行器完成的刷新结果：调度线程在下一 tick 统一按连接构帧与入队，保证每连接顺序。 */
    private final ConcurrentLinkedQueue<Completion> completed = new ConcurrentLinkedQueue<Completion>();

    private static final class Completion {
        final long ticket;
        final StreamHub.Snapshot snapshot;

        Completion(long ticket, StreamHub.Snapshot snapshot) {
            this.ticket = ticket;
            this.snapshot = snapshot;
        }
    }

    private final StreamHub.Listener<TcpConnection.Sub> hubListener = new StreamHub.Listener<TcpConnection.Sub>() {
        @Override
        public void onSnapshot(TcpConnection.Sub sub, StreamHub.Snapshot snapshot, boolean fromCache,
                               long startedAtNs, long nowMs, long nowNs) {
            try {
                sub.owner.deliverFromHub(sub, snapshot, fromCache, startedAtNs);
            } catch (Throwable t) {
                AEMobile.debug("[AEMobile] 共享快照交付异常：" + t);
            }
        }
    };

    private final StreamHub.Submitter<TcpConnection.Sub> hubSubmitter = new StreamHub.Submitter<TcpConnection.Sub>() {
        @Override
        public void submit(final StreamHub<TcpConnection.Sub> h, final long ticket, String key,
                           final String op, Object payload, long submittedAtNs, long nowMs, long nowNs) {
            final AeService.StreamQuery query = (AeService.StreamQuery) payload;
            Metrics.querySubmitted(op);
            if (TPS_OP.equals(op)) {
                // TPS 只读 TickStats 的不可变内存快照，可直接在调度线程完成；
                // 同一 dims 组合的订阅者共享一次计算（B1 覆盖 tps）。
                StreamHub.Snapshot snap;
                try {
                    snap = AeService.loadSnapshot(query);
                } catch (Throwable t) {
                    snap = StreamHub.Snapshot.error("Internal error", System.currentTimeMillis(), System.nanoTime());
                }
                h.complete(ticket, snap, System.currentTimeMillis(), System.nanoTime(), hubListener);
                return;
            }
            try {
                streamExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        StreamHub.Snapshot snap;
                        try {
                            snap = AeService.loadSnapshot(query);
                        } catch (Throwable t) {
                            snap = StreamHub.Snapshot.failure(System.currentTimeMillis(), System.nanoTime());
                        }
                        completed.add(new Completion(ticket, snap));
                    }
                });
            } catch (RejectedExecutionException e) {
                // 服务端正在停止：结束本次刷新，避免条目永远停留在 in-flight。
                h.complete(ticket, StreamHub.Snapshot.failure(System.currentTimeMillis(), System.nanoTime()),
                        System.currentTimeMillis(), System.nanoTime(), hubListener);
            }
        }
    };

    private TcpServer(int port) throws IOException {
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(port));
        this.ticker = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "AEMobile-tcp-ticker");
                t.setDaemon(true);
                return t;
            }
        });
        final AtomicInteger idx = new AtomicInteger();
        this.streamExecutor = Executors.newFixedThreadPool(STREAM_WORKERS, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "AEMobile-stream-" + idx.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
    }

    /** 共享调度中心（TcpConnection 订阅/退订/断开时使用）。 */
    StreamHub<TcpConnection.Sub> hub() {
        return hub;
    }

    /** 启动；端口被占用等失败仅输出日志，不影响服务器本身 */
    public static synchronized void start(int port) {
        if (instance != null) return;
        try {
            instance = new TcpServer(port);
            instance.begin();
            AEMobile.info("[AEMobile] TCP 服务已启动，端口 " + port);
        } catch (IOException e) {
            instance = null;
            AEMobile.error("[AEMobile] TCP 端口 " + port + " 启动失败：" + e.getMessage());
        }
    }

    public static synchronized void stop() {
        if (instance == null) return;
        instance.shutdown();
        instance = null;
        AEMobile.info("[AEMobile] TCP 服务已停止");
    }

    /**
     * 断开所有用这个 token 鉴权成功的连接（重置绑定码时调）。
     * 旧连接不主动断的话，它还能继续读数据，等于旧码没失效。
     */
    public static void closeByToken(String token) {
        TcpServer server = instance;
        if (server != null) server.closeByTokenImpl(token);
    }

    private void closeByTokenImpl(String token) {
        if (token == null || token.isEmpty()) return;
        for (TcpConnection conn : connections) {
            String current = conn.token();
            if (current != null && current.equalsIgnoreCase(token)) conn.close("token-reset");
        }
    }

    private void begin() {
        Thread accept = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "AEMobile-tcp-accept");
        accept.setDaemon(true);
        accept.start();

        ticker.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                break; // 关闭时 accept 抛 SocketException，正常退出
            }
            if (connections.size() >= MAX_CONNECTIONS) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                continue;
            }
            try {
                TcpConnection conn = new TcpConnection(this, socket);
                connections.add(conn);
                conn.start();
            } catch (IOException e) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void tick() {
        long t0 = System.nanoTime();
        // 1. 先在调度线程交付上一轮已经完成的共享查询结果：按连接独立构帧、序列化、入队。
        Completion done;
        while ((done = completed.poll()) != null) {
            hub.complete(done.ticket, done.snapshot, System.currentTimeMillis(), System.nanoTime(), hubListener);
        }
        int subs = 0;
        Map<String, Integer> activeByOp = new LinkedHashMap<String, Integer>();
        for (TcpConnection conn : connections) {
            if (conn.isClosed()) {
                connections.remove(conn);
                continue;
            }
            if (conn.idleMs() > IDLE_TIMEOUT_MS) {
                conn.close("idle");
                continue;
            }
            try {
                // 只处理聊天流；非聊天流不再在这里同步等待主线程。
                conn.pushDue();
                subs += conn.subCount();
                conn.addActiveCounts(activeByOp);
            } catch (Throwable t) {
                // 单个连接出问题不能影响其它人
                AEMobile.debug("[AEMobile] tick 异常：" + t);
            }
        }
        // 2. 编排：给新订阅交付可用缓存，并为到期源提交一次共享刷新后立即返回。
        hub.poll(System.currentTimeMillis(), System.nanoTime(), hubSubmitter, hubListener);
        // 3. 统计：这一轮调度耗时、各 op 活跃订阅数与去重后的轮询源数。
        Map<String, Integer> sources = hub.activeSourceCounts();
        String[] ops = {"items", "cpus", "details", "tps", "chat"};
        for (String op : ops) {
            Integer a = activeByOp.get(op);
            Integer s = sources.get(op);
            int subsOp = a == null ? 0 : a.intValue();
            int srcOp = s == null ? ("chat".equals(op) && subsOp > 0 ? 1 : 0) : s.intValue();
            Metrics.setStreamInfo(op, subsOp, srcOp);
        }
        Metrics.tick((System.nanoTime() - t0) / 1000000L, connections.size(), subs);
        if (AEMobile.statsEnabled) {
            String err = Metrics.dump(dev.youtiao.aemobile.debug.DebugBridge.serverDir(), AEMobile.statsIntervalSec * 1000L);
            if (err != null) AEMobile.debug("[AEMobile] " + err);
        }
    }

    void remove(TcpConnection conn) {
        connections.remove(conn);
    }

    /** 同一 sid 只允许一条活连接持有：新连接续传时移除旧订阅 */
    void detachSid(String sid, TcpConnection except) {
        for (TcpConnection conn : connections) {
            if (conn != except) conn.detachStream(sid);
        }
    }

    private void shutdown() {
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        for (TcpConnection conn : connections) {
            conn.close("shutdown");
        }
        connections.clear();
        ticker.shutdownNow();
        streamExecutor.shutdownNow();
    }
}

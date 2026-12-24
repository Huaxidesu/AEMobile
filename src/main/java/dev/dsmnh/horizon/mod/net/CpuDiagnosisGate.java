package dev.dsmnh.horizon.mod.net;

/**
 * 零 CPU 诊断的限频器（纯 Java，不访问 AE2）。
 *
 * <p>只有状态指纹变化才允许输出，且两次输出之间至少间隔 {@code minIntervalMs}；
 * 首次观察也会输出一次，便于确认「确实连上了，只是网络里没有可用 CPU」。
 * 状态在限频窗口内发生变化时不更新已输出指纹，窗口过后的下一次调用若仍与已输出状态不同则输出。
 */
public final class CpuDiagnosisGate {

    private final long minIntervalMs;
    private String lastLoggedFingerprint;
    private long lastLoggedAtMs;
    private boolean hasLogged;

    public CpuDiagnosisGate(long minIntervalMs) {
        this.minIntervalMs = Math.max(0L, minIntervalMs);
    }

    /** 当前状态是否应该输出诊断；状态相同或处于限频窗口内返回 false。 */
    public synchronized boolean shouldLog(String fingerprint, long nowMs) {
        if (fingerprint == null) return false;
        if (!hasLogged) {
            hasLogged = true;
            lastLoggedFingerprint = fingerprint;
            lastLoggedAtMs = nowMs;
            return true;
        }
        if (fingerprint.equals(lastLoggedFingerprint)) return false;
        long elapsed = nowMs - lastLoggedAtMs;
        if (elapsed < minIntervalMs) return false;
        lastLoggedFingerprint = fingerprint;
        lastLoggedAtMs = nowMs;
        return true;
    }
}

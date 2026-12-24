package dev.dsmnh.horizon.mod.net;

import java.util.concurrent.atomic.AtomicInteger;

/** B4：零 CPU 诊断的限频与状态变化判定。 */
public final class CpuDiagnosisGateTest {

    private CpuDiagnosisGateTest() {
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static int run() {
        int failed = 0;
        try {
            CpuDiagnosisGate gate = new CpuDiagnosisGate(300_000L);
            check(gate.shouldLog("nodes=1|cpus=0|powered=true", 1_000L), "首次状态应输出诊断");
            check(!gate.shouldLog("nodes=1|cpus=0|powered=true", 2_000L), "状态未变化不应重复输出");
            check(!gate.shouldLog("nodes=2|cpus=0|powered=true", 200_000L), "限频窗口内状态变化不输出");
            check(gate.shouldLog("nodes=2|cpus=0|powered=true", 301_001L), "超过最小区间后状态变化应输出");
            check(!gate.shouldLog("nodes=2|cpus=0|powered=true", 400_000L), "已输出过的状态不应再次输出");
            check(!gate.shouldLog("nodes=2|cpus=0|powered=false", 400_000L), "限频窗口内再次变化不输出");
            check(gate.shouldLog("nodes=2|cpus=0|powered=false", 601_002L), "下一个窗口后仍未恢复的状态应输出");
            check(!gate.shouldLog(null, 700_000L), "空状态指纹不应输出");
            CpuDiagnosisGate noLimit = new CpuDiagnosisGate(0L);
            check(noLimit.shouldLog("a", 10L), "零间隔首次输出");
            check(noLimit.shouldLog("b", 10L), "零间隔时变化立即输出");
            System.out.println("PASS CpuDiagnosisGateTest");
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL CpuDiagnosisGateTest: " + t);
            t.printStackTrace(System.out);
        }
        return failed;
    }
}

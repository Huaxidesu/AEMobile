package dev.dsmnh.horizon.mod.net;

/**
 * 优化相关的离线单元测试入口（不依赖 Minecraft 服务端、不建立网络连接）。
 * 由 src/optimizationTest/run-tests.sh 用 JDK 8 单独编译运行，不进入 Gradle 源码集。
 */
public final class OptimizationTestRunner {

    private OptimizationTestRunner() {
    }

    public static void main(String[] args) {
        int failed = 0;
        failed += CpuDiagnosisGateTest.run();
        failed += MetricsTest.run();
        failed += StreamHubTest.run();
        failed += ClientCapsTest.run();
        if (failed > 0) {
            System.out.println("FAILED: " + failed);
            System.exit(1);
        }
        System.out.println("ALL TESTS PASSED");
    }
}

package dev.youtiao.aemobile.net;

import com.fasterxml.jackson.databind.JsonNode;

/** B3：新旧客户端握手能力协商（声明 slimPayload 才启用精简负载）。 */
public final class ClientCapsTest {

    private ClientCapsTest() {
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static int run() {
        int failed = 0;
        try {
            // 新 App：HELLO 明确声明 caps:[slimPayload]
            check(ClientCaps.supportsSlimPayload(Json.read("{\"v\":3,\"app\":\"AEMobileApp\",\"caps\":[\"slimPayload\"]}")),
                    "声明 slimPayload 的新 App 应启用精简负载");
            check(ClientCaps.supportsSlimPayload(Json.read("{\"caps\":[\"chat\",\"slimPayload\"]}")),
                    "caps 数组中包含 slimPayload 即可");
            // 旧 App：HELLO 不发送 caps 字段
            check(!ClientCaps.supportsSlimPayload(Json.read("{\"v\":3,\"app\":\"AEMobileApp\"}")),
                    "未声明 caps 的旧 App 必须保持旧格式");
            // 声明了其它能力但没有 slimPayload
            check(!ClientCaps.supportsSlimPayload(Json.read("{\"caps\":[\"chat\",\"team\"]}")),
                    "只声明其它能力不应启用精简负载");
            // 畸形/错误类型不能误判
            check(!ClientCaps.supportsSlimPayload(Json.read("{\"caps\":\"slimPayload\"}")),
                    "caps 不是数组时不启用");
            check(!ClientCaps.supportsSlimPayload(Json.read("{\"caps\":[123,\"slimPayload2\"]}")),
                    "文本必须完全等于 slimPayload");
            check(!ClientCaps.supportsSlimPayload(null), "空 HELLO 不启用");
            System.out.println("PASS ClientCapsTest");
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL ClientCapsTest: " + t);
            t.printStackTrace(System.out);
        }
        return failed;
    }
}

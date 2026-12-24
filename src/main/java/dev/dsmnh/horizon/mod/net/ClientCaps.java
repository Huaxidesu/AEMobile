package dev.dsmnh.horizon.mod.net;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * HELLO 里的客户端能力声明解析（B3）。
 *
 * <p>约定：新版 App 在 {@code T_HELLO} 的 payload 中发送可选字段 {@code caps}: ["slimPayload"]。
 * 只有显式声明该值的连接才启用精简响应 DTO（省略 App 不读取的 displayname/icon）；
 * 旧 App 不发送该字段、或发送了其它 caps，均保持原有完整格式。协议版本校验与鉴权不变。
 */
public final class ClientCaps {

    public static final String SLIM_PAYLOAD = "slimPayload";

    private ClientCaps() {
    }

    /** 仅当 {@code caps} 是数组且至少一个元素为文本 {@code "slimPayload"} 时返回 true。 */
    public static boolean supportsSlimPayload(JsonNode hello) {
        if (hello == null) return false;
        JsonNode caps = hello.get("caps");
        if (caps == null || !caps.isArray()) return false;
        for (JsonNode c : caps) {
            if (c != null && c.isTextual() && SLIM_PAYLOAD.equals(c.asText())) return true;
        }
        return false;
    }
}

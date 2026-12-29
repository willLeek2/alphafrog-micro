package world.willfrog.agent.platform.form;

import java.util.Map;
import java.util.Objects;

/**
 * 形态冻结阶段产生的待追加运行事件：事件类型 + payload + 固定去重键。
 *
 * <p>协调器不直接写事件；事件由 {@code AgentRunEventService.createRun} 用幂等写入
 * {@code appendOnce} 统一追加，同一运行同一事件类型最多一条（去重键 {@code form-create:<runId>:<eventType>}）。</p>
 */
public record PendingRunEvent(String eventType, Map<String, Object> payload, String dedupeKey) {

    public PendingRunEvent {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(dedupeKey, "dedupeKey");
    }

    /** 构造带去重键的待追加事件；去重键固定为 {@code form-create:<runId>:<eventType>}。 */
    public static PendingRunEvent of(String runId, String eventType, Map<String, Object> payload) {
        return new PendingRunEvent(eventType, payload, "form-create:" + runId + ":" + eventType);
    }
}

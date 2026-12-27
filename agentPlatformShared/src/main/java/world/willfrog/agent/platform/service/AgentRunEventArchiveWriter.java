package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentRunTraceSettings;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.entity.AgentRunTraceEvent;
import world.willfrog.agent.platform.mapper.AgentRunTraceEventMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 在 {@code NESTED} 保存点内写入运行事件归档行。
 *
 * <p>对裁剪前文本按 {@code EVENT} 自由文本规则替换凭据，计算 SHA-256，再
 * {@code INSERT ... ON CONFLICT DO NOTHING}。冲突时回读已有行并逐项比较正文与事件元数据。
 * 本类不加事务注解。</p>
 */
@Component
@Slf4j
public class AgentRunEventArchiveWriter {

    static final String SOURCE_LIVE = "LIVE";
    static final int TRACE_ID_MAX_LENGTH = 256;

    private static final List<String> TRACE_ID_KEYS = List.of("trace_id", "llm_call_id", "tool_call_id");

    private final AgentRunTraceEventMapper archiveEventMapper;
    private final AgentRunEventArchiveSecretListProvider secretListProvider;
    private final AgentRunTraceSettings runTraceSettings;
    private final ObjectMapper objectMapper;
    private final AtomicLong conflictTotal = new AtomicLong();
    private final AtomicLong failureTotal = new AtomicLong();

    public AgentRunEventArchiveWriter(AgentRunTraceEventMapper archiveEventMapper,
                                      AgentRunEventArchiveSecretListProvider secretListProvider,
                                      AgentRunTraceSettings runTraceSettings,
                                      ObjectMapper objectMapper) {
        this.archiveEventMapper = archiveEventMapper;
        this.secretListProvider = secretListProvider;
        this.runTraceSettings = runTraceSettings;
        this.objectMapper = objectMapper;
    }

    /**
     * 把规范行对应的裁剪前文本写入归档表。
     *
     * @param userId             运行发起人
     * @param canonical          现有事件规范行
     * @param unmaskedPayloadJson 凭据替换前、空白已转为 {@code "{}"} 的裁剪前文本
     */
    public void archive(String userId, AgentRunEvent canonical, String unmaskedPayloadJson) {
        try {
            archiveUnlocked(userId, canonical, unmaskedPayloadJson);
        } catch (ArchiveStepFailure failure) {
            throw failure;
        } catch (Error error) {
            throw error;
        } catch (RuntimeException failure) {
            throw new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_WRITE_FAILED, failure);
        }
    }

    private void archiveUnlocked(String userId, AgentRunEvent canonical, String unmaskedPayloadJson) {
        List<String> secrets = loadSecrets();
        AgentRunTraceCredentialMasker.MaskResult masked = maskPayload(unmaskedPayloadJson, secrets);
        if (masked == null || masked.failed() || masked.content() == null) {
            throw new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_MASK_FAILED,
                    new IllegalStateException("归档凭据替换未确认完成"));
        }
        String maskedPayload = masked.content();
        String digest = sha256Hex(maskedPayload);
        String traceId = extractTraceId(unmaskedPayloadJson);
        OffsetDateTime occurredAt = canonical.getCreatedAt();
        int retentionDays = runTraceSettings == null
                ? AgentRunTraceSettings.DEFAULT_RETENTION_DAYS
                : runTraceSettings.retentionDays();
        OffsetDateTime expiresAt = occurredAt.plusDays(retentionDays);

        AgentRunTraceEvent row = AgentRunTraceEvent.builder()
                .runId(canonical.getRunId())
                .userId(userId)
                .seq(canonical.getSeq())
                .eventType(canonical.getEventType())
                .payloadJson(maskedPayload)
                .payloadTruncated(Boolean.FALSE)
                .payloadDigest(digest)
                .traceId(traceId)
                .source(SOURCE_LIVE)
                .dedupeKey(canonical.getDedupeKey())
                .occurredAt(occurredAt)
                .expiresAt(expiresAt)
                .build();

        int inserted = archiveEventMapper.insertIgnore(row);
        if (inserted == 1) {
            return;
        }
        AgentRunTraceEvent existing = archiveEventMapper.findByRunIdAndSeq(
                canonical.getRunId(), canonical.getSeq());
        if (existing == null) {
            throw new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_WRITE_FAILED,
                    new IllegalStateException("归档冲突后读不到已有行: runId=" + canonical.getRunId()
                            + ", seq=" + canonical.getSeq()));
        }
        List<String> diffs = differingFields(existing, row);
        if (diffs.isEmpty()) {
            return;
        }
        long total = conflictTotal.incrementAndGet();
        log.warn("AF_TRACE_EVENT_ARCHIVE event=ARCHIVE_CONFLICT runId={} seq={} existingDigest={} newDigest={} fields={} conflictTotal={}",
                canonical.getRunId(), canonical.getSeq(), existing.getPayloadDigest(), digest, diffs, total);
        throw new ArchiveConflictException(canonical.getRunId(), canonical.getSeq(), diffs);
    }

    /**
     * 密钥清单读取失败一律标成 {@code ARCHIVE_MASK_FAILED}，包括供应器抛出的普通运行时异常。
     */
    private List<String> loadSecrets() {
        try {
            return secretListProvider.listSecrets();
        } catch (ArchiveStepFailure failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_MASK_FAILED, failure);
        }
    }

    private AgentRunTraceCredentialMasker.MaskResult maskPayload(String unmaskedPayloadJson,
                                                                 List<String> secrets) {
        try {
            return AgentRunTraceCredentialMasker.maskWithResult(
                    AgentRunTraceCredentialMasker.CONTENT_TYPE_EVENT, unmaskedPayloadJson, secrets);
        } catch (RuntimeException failure) {
            throw new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_MASK_FAILED, failure);
        }
    }

    /**
     * 从凭据替换前的裁剪前原始 JSON 依次读取顶层字符串 {@code trace_id}、{@code llm_call_id}、
     * {@code tool_call_id}。只接受非空白且长度不超过 256 的候选，保存原始候选字符串，不去除首尾空白。
     * 超长候选跳过并继续检查下一个；顶层不是对象时返回 {@code null}，不视为归档失败。
     */
    String extractTraceId(String unmaskedPayloadJson) {
        if (unmaskedPayloadJson == null || unmaskedPayloadJson.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(unmaskedPayloadJson);
        } catch (Exception ignored) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        for (String key : TRACE_ID_KEYS) {
            JsonNode value = root.get(key);
            if (value == null || !value.isTextual()) {
                continue;
            }
            String candidate = value.textValue();
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            if (candidate.length() > TRACE_ID_MAX_LENGTH) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    static List<String> differingFields(AgentRunTraceEvent existing, AgentRunTraceEvent incoming) {
        List<String> diffs = new ArrayList<>();
        if (!Objects.equals(existing.getPayloadJson(), incoming.getPayloadJson())) {
            diffs.add("payload_json");
        }
        if (!Objects.equals(existing.getPayloadDigest(), incoming.getPayloadDigest())) {
            diffs.add("payload_digest");
        }
        if (!Objects.equals(existing.getEventType(), incoming.getEventType())) {
            diffs.add("event_type");
        }
        if (!Objects.equals(existing.getUserId(), incoming.getUserId())) {
            diffs.add("user_id");
        }
        if (!Objects.equals(existing.getTraceId(), incoming.getTraceId())) {
            diffs.add("trace_id");
        }
        if (!Objects.equals(existing.getDedupeKey(), incoming.getDedupeKey())) {
            diffs.add("dedupe_key");
        }
        if (!Objects.equals(existing.getOccurredAt(), incoming.getOccurredAt())) {
            diffs.add("occurred_at");
        }
        return diffs;
    }

    static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 不可用", failure);
        }
    }

    long conflictTotal() {
        return conflictTotal.get();
    }

    /**
     * 归档写入失败或凭据替换失败的进程内累计。冲突走 {@link #conflictTotal()}，不计入这里。
     */
    long recordFailure() {
        return failureTotal.incrementAndGet();
    }

    long failureTotal() {
        return failureTotal.get();
    }
}

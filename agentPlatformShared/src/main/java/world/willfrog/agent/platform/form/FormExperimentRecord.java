package world.willfrog.agent.platform.form;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 根运行 ext.form_experiment 的冻结记录（形态锁定的权威事实）。
 *
 * <p>字段与写入顺序按方案 1.3 的示例固定；协调器生成它，专属 SQL 原样落库，
 * 上报器读取并补齐使用上报字段。默认值即旧形态 + 跳过上报。</p>
 */
public final class FormExperimentRecord {

    public static final int SCHEMA_VERSION = 1;

    public static final String SOURCE_EXPERIMENT = "EXPERIMENT";
    public static final String SOURCE_ORDINARY_DEFAULT = "ORDINARY_DEFAULT";
    public static final String SOURCE_ENDED_FIXED = "ENDED_FIXED";
    public static final String SOURCE_HOT_DEFAULT = "HOT_DEFAULT";
    public static final String SOURCE_DEBUG_OVERRIDE = "DEBUG_OVERRIDE";
    public static final String SOURCE_EVALUATION_UNCONFIRMED = "EVALUATION_UNCONFIRMED";

    public static final String USAGE_PENDING = "PENDING";
    public static final String USAGE_RECORDED = "RECORDED";
    public static final String USAGE_UNCONFIRMED = "UNCONFIRMED";
    public static final String USAGE_SKIPPED = "SKIPPED";

    public int schemaVersion = SCHEMA_VERSION;
    public String experimentId = "";
    public long configurationVersion;
    public String candidateId = "";
    public String assignmentId = "";
    public String sourceKind = "";
    /** Racing 返回或读回的原始候选值 JSON 文本；未走实验时为空串。 */
    public String valueJson = "";
    public FormArchitecture applied = FormArchitecture.legacy();
    public String appliedJson = FormArchitecture.legacy().toJson();
    public String toolProfileId = FormArchitecture.legacy().toolProfileId();
    public boolean debugOverride;
    public String pinnedCandidateId = "";
    public boolean fallback;
    public String fallbackReason = "";
    public boolean evaluationUnconfirmed;
    public String usageStatus = USAGE_SKIPPED;
    public String usageAttemptId = "";
    public String usageCallId = "";
    public String usageFirstAttemptAt = "";
    public String usageId = "";
    public String reportedAt = "";
    public String skippedReason = "";
    /** 首次上报前冻结的上报内容（result_json 等）；未冻结时为 null。 */
    public Map<String, Object> usagePayload;

    public FormExperimentRecord copy() {
        FormExperimentRecord copy = new FormExperimentRecord();
        copy.schemaVersion = schemaVersion;
        copy.experimentId = experimentId;
        copy.configurationVersion = configurationVersion;
        copy.candidateId = candidateId;
        copy.assignmentId = assignmentId;
        copy.sourceKind = sourceKind;
        copy.valueJson = valueJson;
        copy.applied = applied;
        copy.appliedJson = appliedJson;
        copy.toolProfileId = toolProfileId;
        copy.debugOverride = debugOverride;
        copy.pinnedCandidateId = pinnedCandidateId;
        copy.fallback = fallback;
        copy.fallbackReason = fallbackReason;
        copy.evaluationUnconfirmed = evaluationUnconfirmed;
        copy.usageStatus = usageStatus;
        copy.usageAttemptId = usageAttemptId;
        copy.usageCallId = usageCallId;
        copy.usageFirstAttemptAt = usageFirstAttemptAt;
        copy.usageId = usageId;
        copy.reportedAt = reportedAt;
        copy.skippedReason = skippedReason;
        copy.usagePayload = usagePayload == null ? null : new LinkedHashMap<>(usagePayload);
        return copy;
    }

    /** 序列化为 ext.form_experiment 的 JSON 对象结构（字段顺序固定）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> appliedMap = new LinkedHashMap<>();
        appliedMap.put("mode", applied.mode());
        appliedMap.put("planningMode", applied.planningMode());
        appliedMap.put("promptBusinessName", applied.promptBusinessName());
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("schema_version", schemaVersion);
        map.put("experiment_id", nvl(experimentId));
        map.put("configuration_version", configurationVersion);
        map.put("candidate_id", nvl(candidateId));
        map.put("assignment_id", nvl(assignmentId));
        map.put("source_kind", nvl(sourceKind));
        map.put("value_json", nvl(valueJson));
        map.put("applied", appliedMap);
        map.put("applied_json", applied.toJson());
        map.put("tool_profile_id", nvl(toolProfileId));
        map.put("debug_override", debugOverride);
        map.put("pinned_candidate_id", nvl(pinnedCandidateId));
        map.put("fallback", fallback);
        map.put("fallback_reason", nvl(fallbackReason));
        map.put("evaluation_unconfirmed", evaluationUnconfirmed);
        map.put("usage_status", nvl(usageStatus));
        map.put("usage_attempt_id", nvl(usageAttemptId));
        map.put("usage_call_id", nvl(usageCallId));
        map.put("usage_first_attempt_at", nvl(usageFirstAttemptAt));
        map.put("usage_id", nvl(usageId));
        map.put("reported_at", nvl(reportedAt));
        map.put("skipped_reason", nvl(skippedReason));
        map.put("usage_payload_json", usagePayload == null ? null : new LinkedHashMap<>(usagePayload));
        return map;
    }

    /** 从 ext.form_experiment 的 Map 结构解析；缺字段按默认值补齐。 */
    @SuppressWarnings("unchecked")
    public static FormExperimentRecord fromMap(Map<?, ?> raw) {
        FormExperimentRecord record = new FormExperimentRecord();
        if (raw == null) {
            return record;
        }
        record.schemaVersion = intValue(raw.get("schema_version"), SCHEMA_VERSION);
        record.experimentId = text(raw.get("experiment_id"));
        record.configurationVersion = longValue(raw.get("configuration_version"));
        record.candidateId = text(raw.get("candidate_id"));
        record.assignmentId = text(raw.get("assignment_id"));
        record.sourceKind = text(raw.get("source_kind"));
        record.valueJson = text(raw.get("value_json"));
        FormArchitecture architecture = architecture(raw.get("applied"));
        if (architecture != null) {
            record.applied = architecture;
        }
        record.appliedJson = text(raw.get("applied_json"));
        if (record.appliedJson.isEmpty()) {
            record.appliedJson = record.applied.toJson();
        }
        record.toolProfileId = text(raw.get("tool_profile_id"));
        if (record.toolProfileId.isEmpty()) {
            record.toolProfileId = record.applied.toolProfileId();
        }
        record.debugOverride = bool(raw.get("debug_override"));
        record.pinnedCandidateId = text(raw.get("pinned_candidate_id"));
        record.fallback = bool(raw.get("fallback"));
        record.fallbackReason = text(raw.get("fallback_reason"));
        record.evaluationUnconfirmed = bool(raw.get("evaluation_unconfirmed"));
        record.usageStatus = text(raw.get("usage_status"));
        if (record.usageStatus.isEmpty()) {
            record.usageStatus = USAGE_SKIPPED;
        }
        record.usageAttemptId = text(raw.get("usage_attempt_id"));
        record.usageCallId = text(raw.get("usage_call_id"));
        record.usageFirstAttemptAt = text(raw.get("usage_first_attempt_at"));
        record.usageId = text(raw.get("usage_id"));
        record.reportedAt = text(raw.get("reported_at"));
        record.skippedReason = text(raw.get("skipped_reason"));
        Object payload = raw.get("usage_payload_json");
        if (payload instanceof Map<?, ?> payloadMap) {
            record.usagePayload = new LinkedHashMap<>((Map<String, Object>) payloadMap);
        }
        return record;
    }

    /** 由 form_experiment 的 Map 结构再按当前 applied 规范写回（用于确认 applied_json 一致）。 */
    public FormExperimentRecord withNormalizedAppliedJson() {
        this.appliedJson = applied.toJson();
        this.toolProfileId = applied.toolProfileId();
        return this;
    }

    private static FormArchitecture architecture(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Object mode = map.get("mode");
        Object planning = map.get("planningMode");
        Object business = map.get("promptBusinessName");
        if (mode instanceof String m && planning instanceof String p && business instanceof String b
                && !m.isBlank() && !p.isBlank() && !b.isBlank()) {
            return new FormArchitecture(m, p, b);
        }
        return null;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static boolean bool(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    /** 旧形态三元组规范 JSON 文本：多个路径共用的安全默认值。 */
    public static String legacyAppliedJson() {
        return FormArchitecture.legacy().toJson();
    }

    /** applied 三元组是否就是旧形态三元组（值相等）。 */
    public boolean appliedIsLegacy() {
        return FormArchitecture.legacy().equals(applied);
    }
}

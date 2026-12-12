package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import world.willfrog.alphafrogmicro.common.racing.error.*;
import world.willfrog.agent.tools.sandboxjob.SandboxTerminalResultView;
import world.willfrog.agent.platform.wait.WaitMember;

/**
 * 成员清理凭证仅保存已核验的终态事实。
 *
 * <p>这里原先直接序列化沙箱协议的结果体；现在只保存中立结果视图里清理真正要用的几个字段：
 * 任务编号、终态名、退出码、资源用量与可重试标记。字段名沿用沙箱协议的同名写法，旧版本写下的
 * 凭证仍能读回。</p>
 */
final class WaitMemberTerminalBlock {
    static final String BLOCK = "terminalModelSendBlock";
    static final String CLEANUP = "terminalCleanup";
    record Saved(ModelSendBlockedException blocked, String status, SandboxTerminalResultView result,
                 String finishedAt) { }

    static String capture(ObjectMapper json, String originalProof, ModelSendBlocked blocked,
                          String runId, String status, SandboxTerminalResultView result, String finishedAt) {
        try {
            ObjectNode proof = (ObjectNode) json.readTree(originalProof);
            ObjectNode minimal = json.createObjectNode();
            minimal.put("taskId", result.taskId());
            minimal.put("status", result.statusName());
            if (result.exitReason() != null) {
                minimal.put("exitReason", result.exitReason());
            }
            if (result.exitCode() != null) {
                minimal.put("exitCode", result.exitCode());
            }
            if (result.usageJson() != null && !result.usageJson().isBlank()) {
                minimal.set("resourceUsage", json.readTree(result.usageJson()));
            }
            if (result.retryable() != null) {
                minimal.put("retryable", result.retryable());
            }
            ObjectNode cleanup = json.createObjectNode();
            cleanup.put("runId", runId); cleanup.put("status", status); cleanup.put("finishedAt", finishedAt);
            cleanup.set("resultJson", minimal);
            if (cleanup.toString().length() > 32768) throw new IllegalArgumentException("terminal cleanup proof too large");
            proof.set(BLOCK, json.valueToTree(ModelSendBlocks.failureMetadata(blocked)));
            proof.set(CLEANUP, cleanup);
            return proof.toString();
        } catch (Exception failure) {
            throw new IllegalStateException("terminal block proof cannot be encoded", failure);
        }
    }

    static Saved read(ObjectMapper json, WaitMember member) {
        try {
            var proof = json.readTree(member.getDispatchProofJson());
            if (proof == null || !proof.has(BLOCK)) return null;
            var blocked = ModelSendBlocks.fromFailureMetadata(json.convertValue(proof.get(BLOCK), Map.class)).orElseThrow();
            var saved = proof.path(CLEANUP);
            JsonNode savedResult = saved.path("resultJson");
            // 旧版本把协议结果体整段写成 JSON 字符串；新版本写成对象。两种都能读。
            JsonNode resultNode = savedResult.isTextual()
                    ? json.readTree(savedResult.asText()) : savedResult;
            String status = saved.path("status").asText();
            String finishedAt = saved.path("finishedAt").asText();
            String taskId = resultNode.path("taskId").asText("");
            SandboxTerminalResultView terminal = new SandboxTerminalResultView(
                    resultNode.path("status").asText(),
                    taskId,
                    resultNode.has("exitCode") ? resultNode.get("exitCode").asInt() : null,
                    null,
                    null,
                    null,
                    resultNode.has("resourceUsage") && !resultNode.get("resourceUsage").isNull()
                            ? resultNode.get("resourceUsage").toString() : null,
                    null,
                    resultNode.has("retryable") ? resultNode.get("retryable").asBoolean() : null,
                    exitReason(resultNode),
                    null,
                    null);
            if (!member.getRunId().equals(saved.path("runId").asText()) || taskId.isBlank()
                    || status.isBlank() || !status.equals(terminal.statusName()) || finishedAt.isBlank()) {
                throw new IllegalArgumentException("terminal cleanup identity mismatch");
            }
            return new Saved(blocked, status, terminal, finishedAt);
        } catch (Exception failure) {
            throw new IllegalStateException("terminal block proof cannot be restored", failure);
        }
    }

    /** 结束分类优先读凭证顶层的显式字段；旧凭证没有它时从资源用量里补读。 */
    private static String exitReason(JsonNode resultNode) {
        if (resultNode.has("exitReason") && !resultNode.get("exitReason").isNull()) {
            String explicit = resultNode.get("exitReason").asText("");
            return explicit.isBlank() ? null : explicit;
        }
        JsonNode usage = resultNode.path("resourceUsage");
        if (!usage.isObject()) {
            return null;
        }
        String fromUsage = usage.path("exitReason").asText("");
        return fromUsage.isBlank() ? null : fromUsage;
    }
}

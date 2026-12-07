package world.willfrog.agentlangchain.tooljob;

import lombok.extern.slf4j.Slf4j;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobQueryOutcome;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobQueryRequest;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobSubmitOutcome;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort.SandboxJobSubmitRequest;
import world.willfrog.agent.tools.sandboxjob.SandboxJobRequestAdapter;

import java.util.function.BooleanSupplier;

/**
 * 已持久保存完整请求的等待成员，按原操作号查询并在确实未找到时原样重发。
 *
 * <p>这里只通过 {@link SandboxJobPort} 与沙箱往返：查询走端口、重发走端口提交，本类不认识
 * 沙箱服务的 RPC 类型。本地只保留一件事——把持久请求解回协议对象，用来核对证明里的身份
 * 与请求正文是否一致；这个解析不发起任何外部调用。</p>
 */
@Slf4j
final class WaitMemberDurableRequestResolver {
    private WaitMemberDurableRequestResolver() {
    }

    static boolean hasValidRequest(WaitMemberDispatchProof proof, SandboxJobRequestAdapter<?> adapter) {
        return proof != null && proof.replayable() && identityMatches(proof, adapter);
    }

    static String resolve(WaitMemberDispatchProof proof, SandboxJobPort port,
                          SandboxJobRequestAdapter<?> adapter) {
        return resolveOutcome(proof, port, adapter).taskId();
    }

    record Resolution(String taskId, String workspaceRefusalCode) {
        static Resolution unavailable() { return new Resolution(null, null); }
        static Resolution task(String taskId) { return new Resolution(taskId, null); }
        static Resolution refused(String code) { return new Resolution(null, code); }
    }

    static Resolution resolveOutcome(WaitMemberDispatchProof proof, SandboxJobPort port,
                                     SandboxJobRequestAdapter<?> adapter) {
        return resolveOutcome(proof, port, adapter, () -> true);
    }

    static Resolution resolveOutcome(WaitMemberDispatchProof proof, SandboxJobPort port,
                                     SandboxJobRequestAdapter<?> adapter,
                                     BooleanSupplier admitReplay) {
        if (proof == null || !proof.replayable()) {
            return Resolution.unavailable();
        }
        if (proof.workspaceRefused()) {
            return Resolution.refused(proof.workspaceRefusalCode());
        }
        if (!identityMatches(proof, adapter)) {
            log.error("等待成员的完整创建请求与持久身份不一致: operation={}", proof.operationId());
            return Resolution.unavailable();
        }
        try {
            SandboxJobQueryOutcome lookup = port.query(SandboxJobQueryRequest.byOperationId(proof.operationId()));
            if (lookup.errorDetailPresent() || !lookup.error().isBlank()) {
                return Resolution.unavailable();
            }
            if (lookup.found()) {
                String task = matchingTask(proof, lookup.taskId(), lookup.requestFingerprint());
                return task == null ? Resolution.unavailable() : Resolution.task(task);
            }
            // 只有权威的“未找到”才能重发；不完整或矛盾的查询结果保留待下一轮核对。
            if (!lookup.taskId().isBlank() || !lookup.requestFingerprint().isBlank()) {
                return Resolution.unavailable();
            }
            // 已存在的任务只查回；只有确认不存在、即将重建时才重新核验查询名额。
            if (!admitReplay.getAsBoolean()) return Resolution.unavailable();
            SandboxJobSubmitOutcome created = port.submit(new SandboxJobSubmitRequest(
                    proof.operationId(), proof.requestFingerprint(), proof.createRequestJson()));
            if (!created.workspaceRefusalCode().isEmpty()) {
                // 首轮查询在提交之前；另一次相同操作可能已受理，拒绝后必须再查。
                SandboxJobQueryOutcome after = port.query(
                        SandboxJobQueryRequest.byOperationId(proof.operationId()));
                if (after.errorDetailPresent() || !after.error().isBlank()) {
                    return Resolution.unavailable();
                }
                if (after.found()) {
                    String task = matchingTask(proof, after.taskId(), after.requestFingerprint());
                    return task == null ? Resolution.unavailable() : Resolution.task(task);
                }
                return after.taskId().isBlank() && after.requestFingerprint().isBlank()
                        ? Resolution.refused(created.workspaceRefusalCode()) : Resolution.unavailable();
            }
            if (!created.error().isBlank()) {
                return Resolution.unavailable();
            }
            String task = matchingTask(proof, created.taskId(), created.requestFingerprint());
            return task == null ? Resolution.unavailable() : Resolution.task(task);
        } catch (RuntimeException remoteFailure) {
            log.warn("等待成员查询或重发暂不可用: operation={} reason={}",
                    proof.operationId(), remoteFailure.getMessage());
            return Resolution.unavailable();
        }
    }

    private static String matchingTask(WaitMemberDispatchProof proof,
                                       String taskId, String fingerprint) {
        if (taskId == null || taskId.isBlank()
                || !proof.requestFingerprint().equals(fingerprint)) {
            log.error("等待成员取回的任务身份与持久请求不一致: operation={}", proof.operationId());
            return null;
        }
        return taskId;
    }

    /** 冻存请求的身份核对交给工具自己的适配器，本类不认识任何沙箱 RPC 类型。 */
    private static boolean identityMatches(WaitMemberDispatchProof proof,
                                           SandboxJobRequestAdapter<?> adapter) {
        if (adapter == null) {
            return false;
        }
        try {
            return adapter.durableIdentityMatches(proof.createRequestJson(),
                    proof.operationId(), proof.requestFingerprint());
        } catch (RuntimeException invalidRequest) {
            return false;
        }
    }
}

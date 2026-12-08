package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResultAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservation;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservationState;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisResourceUsage;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisTerminalEnvelope;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisTerminalRecorder;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisUpsertOutcome;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.tools.sandboxjob.SandboxTerminalResultView;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 等待成员的收尾：把一条已经拿到结论的后台作业的用量记下来。
 *
 * <p>V1.5 需求 02 删除了 Java 侧的容量准入，所以这里不再有任何「还名额」的动作：排队与并发上限由
 * Python 沙箱服务自己负责，Java 这边只在作业结束时落一条用量记录，供观测与对账看。用量是另一样
 * 东西：这次调用实际用了多少资源，连同预估值与资源档位凭证一起写进终态信封。派发证明里那份
 * 资源档位凭证（含任务号与预估）与结果体是组织信封的全部依据，所以接结果的那一路把证明带到
 * 收尾这里。</p>
 *
 * <p>顺序照搬同步执行那条已经验过的路：把凭证规范成「终态已确认」→ 组织一份终态信封（含预估值、
 * 资源档位凭证、实际用量、结果摘要）→ 把用量记录幂等写进去。用量记录是幂等的（同样的内容返回
 * 「早就在了」），进程在写进去之后、成员终态写出去之前退出，下一轮拿同一份证明重做一遍即可。</p>
 *
 * <p>写用量不成功时不吞掉：返回没成的原因，由调用方把这条成员按退避推后、下一轮重来。成员行上的
 * 终态因此只在用量落定之后才写出去——先写成员终态再收尾的话，进程在两步之间退出就再也没人回来
 * 收尾了（那条成员已经不在「执行中」的扫描口径里）。</p>
 */
@Service
@Slf4j
public class WaitMemberSettlement {

    /** 结果摘要写进信封时的上限：信封自己要求不超过 16 KB。 */
    private static final int MAX_PREVIEW_BYTES = DataAnalysisTerminalEnvelope.MAX_RESULT_PREVIEW_BYTES;

    private final DataAnalysisTerminalRecorder terminalRecorder;
    private final ObjectMapper objectMapper;

    public WaitMemberSettlement(DataAnalysisTerminalRecorder terminalRecorder,
                                ObjectMapper objectMapper) {
        this.terminalRecorder = terminalRecorder;
        this.objectMapper = objectMapper;
    }

    /** 一次收尾的结果：成了没有；没成时给一句能查的原因。 */
    public record Outcome(boolean ok, String reason) {

        static Outcome success() {
            return new Outcome(true, null);
        }

        static Outcome blocked(String reason) {
            return new Outcome(false, reason);
        }
    }

    /**
     * 收尾一条已经拿到结论的成员。
     *
     * @param member   成员行（取工具名、调用身份等身份字段）
     * @param proof    派发证明（取资源档位凭证与预估）
     * @param statusName 沙箱给的终态名
     * @param result   沙箱的终态结果体
     * @param preview  交给模型的那份结果正文（写进信封时按上限截断）
     * @param finishedAt Sandbox 为该任务保存的终态时刻；重试时必须保持相同
     */
    public Outcome settle(WaitMember member,
                          WaitMemberDispatchProof proof,
                          String statusName,
                          SandboxTerminalResultView result,
                          String preview,
                          String finishedAt) {
        return settleCore(member, proof, statusName, result, preview, finishedAt, null, null);
    }

    public Outcome settlePrompt(WaitMember member, WaitMemberDispatchProof proof, String statusName,
                                SandboxTerminalResultView result, SandboxJobResultAdapter.ResolvedPromptResult resolved,
                                String finishedAt) {
        if (resolved == null || resolved.output() == null) {
            throw new world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException(
                    world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked.PROMPT_SOURCE_MISSING,
                    "wait-member-terminal-result");
        }
        return settleCore(member, proof, statusName, result, resolved.output().text(), finishedAt, resolved, null);
    }

    public Outcome settleBlocked(WaitMember member, WaitMemberDispatchProof proof, String statusName,
                                 SandboxTerminalResultView result, String finishedAt,
                                 world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked blocked) {
        if (blocked == null) throw new IllegalArgumentException("terminal block required");
        return settleCore(member, proof, statusName, result, null, finishedAt, null, blocked);
    }

    private Outcome settleCore(WaitMember member, WaitMemberDispatchProof proof, String statusName,
                                SandboxTerminalResultView result, String preview, String finishedAt,
                                SandboxJobResultAdapter.ResolvedPromptResult resolved,
                                world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked blocked) {
        DataAnalysisReservation stored;
        DataAnalysisEstimate estimate;
        try {
            stored = objectMapper.readValue(proof.reservationJson(), DataAnalysisReservation.class);
            estimate = objectMapper.readValue(proof.estimateJson(), DataAnalysisEstimate.class);
        } catch (Exception e) {
            return Outcome.blocked("reservation_unreadable");
        }
        // 成员的 toolCallId 是模型原文；资源档位凭证中的 toolCallId 带有工作项分段后缀。
        // 外部操作身份由 Run、持久工具调用身份和尝试次数生成，并已随成员和证明分别落库。
        // 核对这三份持久身份，不能把模型原文直接与资源档位凭证里的持久身份比较。
        if (!stored.operationId().equals(proof.operationId())
                || !stored.identity().runId().equals(member.getRunId())
                || !proof.operationId().equals(member.getExternalOperationId())) {
            return Outcome.blocked("reservation_identity_mismatch");
        }
        if (statusName == null || result == null) {
            return Outcome.blocked("terminal_result_missing");
        }
        return recordUsageWithEnvelope(member, stored, estimate, statusName, result, preview, finishedAt, resolved, blocked);
    }

    /**
     * 沙箱明确拒绝创建、原操作号权威无任务时，没有任务终态与资源用量可记录：
     * 核对证明确实属于这条成员、且确实停在「准备中」之后，直接算收尾完成。
     */
    public Outcome settleWorkspaceRefusal(WaitMember member, WaitMemberDispatchProof proof) {
        if (member == null || proof == null || !proof.workspaceRefused()
                || !proof.operationId().equals(member.getExternalOperationId())) {
            return Outcome.blocked("workspace_refusal_identity_mismatch");
        }
        DataAnalysisReservation preparing;
        try {
            preparing = objectMapper.readValue(proof.reservationJson(), DataAnalysisReservation.class);
        } catch (Exception unreadable) {
            return Outcome.blocked("reservation_unreadable");
        }
        if (preparing.state() != DataAnalysisReservationState.PREPARING
                || preparing.taskId() != null
                || !preparing.operationId().equals(proof.operationId())
                || !preparing.identity().runId().equals(member.getRunId())) {
            return Outcome.blocked("reservation_identity_mismatch");
        }
        return Outcome.success();
    }

    /**
     * 沙箱权威查无此作业时按「没启动过」收尾：创建请求从未生效，没有任务终态与资源用量可记录。
     *
     * <p>这是取消停机路径里「请求快照已落库、沙箱任务编号还没证实」那个分支的收尾：
     * 核对证明属于这条成员、且确实还没绑定任务，停机工人再把任务行的停止状态收成已确认。</p>
     */
    public Outcome settleNotStarted(WaitMember member, WaitMemberDispatchProof proof) {
        if (member == null || proof == null || !proof.operationId().equals(member.getExternalOperationId())) {
            return Outcome.blocked("predispatch_abort_identity_mismatch");
        }
        DataAnalysisReservation preparing;
        try {
            preparing = objectMapper.readValue(proof.reservationJson(), DataAnalysisReservation.class);
        } catch (Exception unreadable) {
            return Outcome.blocked("reservation_unreadable");
        }
        // 只有「还没绑定任务」的凭证能按派发前中止收尾；已经绑定任务的凭证必须走终态结算。
        if (preparing.state() != DataAnalysisReservationState.PREPARING
                || preparing.taskId() != null
                || proof.taskId() != null
                || !preparing.operationId().equals(proof.operationId())
                || !preparing.identity().runId().equals(member.getRunId())) {
            return Outcome.blocked("predispatch_abort_identity_mismatch");
        }
        return Outcome.success();
    }

    /** 有结论的作业：规范凭证、组织信封、把用量记下来。写入幂等。 */
    private Outcome recordUsageWithEnvelope(WaitMember member,
                                            DataAnalysisReservation stored,
                                            DataAnalysisEstimate estimate,
                                            String statusName,
                                            SandboxTerminalResultView result,
                                            String preview,
                                            String finishedAt, SandboxJobResultAdapter.ResolvedPromptResult resolved,
                                            world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked blocked) {
        String taskId = result.taskId();
        if (taskId == null || taskId.isBlank()) {
            return Outcome.blocked("terminal_without_task_id");
        }
        DataAnalysisReservation attached = stored.state() == DataAnalysisReservationState.PREPARING
                ? transition(stored, DataAnalysisReservationState.TASK_ATTACHED, taskId)
                : stored;
        // 创建前请求证明只含 PREPARING。Sandbox 后来确认了任务（包括取消墓碑）时，
        // 按真实状态机先绑 taskId，再确认终态。
        DataAnalysisReservation confirmed = transition(attached,
                DataAnalysisReservationState.TERMINAL_CONFIRMED, taskId);
        // 信封要求资源档位凭证处在「终态已确认」；它是写用量记录的唯一依据。
        DataAnalysisTerminalEnvelope envelope = envelope(member, confirmed, estimate,
                statusName, result, preview, finishedAt, resolved, blocked);
        if (envelope == null) {
            return Outcome.blocked("envelope_unbuildable");
        }
        return recordUsage(member, confirmed, envelope);
    }

    /** 用量记录：按操作身份幂等写入，同样的内容重复写返回「早就在了」。 */
    private Outcome recordUsage(WaitMember member,
                                DataAnalysisReservation reservation,
                                DataAnalysisTerminalEnvelope envelope) {
        try {
            DataAnalysisUpsertOutcome outcome = terminalRecorder.upsert(envelope);
            if (outcome == DataAnalysisUpsertOutcome.INSERTED
                    || outcome == DataAnalysisUpsertOutcome.ALREADY_PRESENT_SAME) {
                return Outcome.success();
            }
            log.warn("成员的用量记录没有写进去，这一轮不下结论：member={} operation={} outcome={}",
                    member.getMemberIdentity(), reservation.operationId(), outcome);
            return Outcome.blocked("usage:" + outcome);
        } catch (RuntimeException e) {
            log.warn("成员的用量记录写入出错，这一轮不下结论：member={} operation={} reason={}",
                    member.getMemberIdentity(), reservation.operationId(), e.getMessage());
            return Outcome.blocked("usage_error");
        }
    }

    /**
     * 组织终态信封：预估值、资源档位凭证、实际用量、结果摘要一起构成这次调用的账。
     *
     * <p>摘要按信封自己的上限截断：信封要的是「能看个大概」的预览，整份正文在成员行的结果里。</p>
     */
    private DataAnalysisTerminalEnvelope envelope(WaitMember member,
                                                  DataAnalysisReservation reservation,
                                                  DataAnalysisEstimate estimate,
                                                  String statusName,
                                                  SandboxTerminalResultView result,
                                                  String preview,
                                                  String finishedAt, SandboxJobResultAdapter.ResolvedPromptResult resolved,
                                                  world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked blocked) {
        try {
            Instant terminalAt = parseSandboxFinishedAt(finishedAt);
            DataAnalysisResourceUsage usage = usageOf(reservation, result);
            boolean success = blocked == null && (resolved == null
                    ? "SUCCEEDED".equals(statusName) && zeroOrAbsent(result.exitCode()) : resolved.success());
            String rawRef = blankToNull(result.rawRef());
            String errorCode = blocked != null ? blocked.code() : resolved == null ? blankToNull(result.errorDetail()) : resolved.errorCode();
            if (!success && errorCode == null) {
                errorCode = statusName;
            }
            String trimmedPreview = trimPreview(preview);
            if (success && trimmedPreview == null && rawRef == null) {
                trimmedPreview = "(preview unavailable)";
            }
            return new DataAnalysisTerminalEnvelope(
                    member.getRunId(),
                    reservation.identity().toolCallId(),
                    reservation.identity().attempt(),
                    reservation.operationId(),
                    reservation.taskId(),
                    statusName,
                    success,
                    trimmedPreview,
                    rawRef,
                    errorCode,
                    success ? null : "SUCCEEDED".equals(statusName) ? "business failure: " + errorCode : "sandbox " + statusName,
                    Boolean.TRUE.equals(result.retryable()),
                    estimate,
                    reservation,
                    usage,
                    terminalAt,
                    true, resolved != null && java.util.Objects.equals(trimmedPreview, preview)
                            ? BackgroundPromptResults.encode(resolved.output()) : null);
        } catch (Exception e) {
            log.warn("成员的终态信封组织不出来：member={} reason={}", member.getMemberIdentity(), e.getMessage());
            return null;
        }
    }

    private static Instant parseSandboxFinishedAt(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Sandbox 终态缺少完成时刻");
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (RuntimeException withOffset) {
            // Python Sandbox 使用 UTC datetime.utcnow()，旧 HTTP 生产者可能不给时区后缀。
            return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
        }
    }

    private DataAnalysisResourceUsage usageOf(DataAnalysisReservation reservation,
                                              SandboxTerminalResultView result) throws Exception {
        if (result.usageJson() == null) {
            return DataAnalysisResourceUsage.missing(reservation.resourceClass());
        }
        return ToolJobResourceUsageParser.parse(objectMapper, reservation.resourceClass(),
                result.usageJson());
    }

    private static DataAnalysisReservation transition(DataAnalysisReservation current,
                                                      DataAnalysisReservationState state,
                                                      String taskId) {
        return new DataAnalysisReservation(current.reservationId(), current.identity(),
                current.resourceClass(), current.capacityUnits(), state, taskId, current.acquiredAt());
    }

    /** 摘要按信封上限（16 KB）截断：按字节算，宁可少留一段，也不能让信封校验不过。 */
    private static String trimPreview(String preview) {
        if (preview == null) {
            return null;
        }
        byte[] bytes = preview.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= MAX_PREVIEW_BYTES) {
            return preview;
        }
        String suffix = "…(截断)";
        int budget = MAX_PREVIEW_BYTES - suffix.getBytes(StandardCharsets.UTF_8).length;
        int end = budget;
        while (end > 0 && new String(bytes, 0, end, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8).length > budget) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8) + suffix;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * 终态结果没带退出码时按 0 看待。
     *
     * <p>协议里退出码是标量字段，没有这个字段时读出来就是 0；中立视图用 null 表示「响应没带」，
     * 这里把两种表示对齐，保持成功判定与既有语义一致。</p>
     */
    private static boolean zeroOrAbsent(Integer exitCode) {
        return exitCode == null || exitCode == 0;
    }
}

package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisEstimate;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisOperationIdentity;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservation;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisReservationState;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisResourceClass;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisTerminalEnvelope;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisTerminalRecorder;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisUpsertOutcome;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.service.DataAnalysisObservabilityService;
import world.willfrog.agentlangchain.tools.DurableToolCallIds;
import world.willfrog.agent.tools.sandboxjob.SandboxTerminalResultView;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 等待成员的收尾：用量记下来。
 *
 * <p>V1.5 需求 02 删除了 Java 侧的容量准入账本，收尾不再有任何「还名额」的动作，只在作业结束时
 * 把用量按终态信封幂等写进去。这里量四件事：正常终态把凭证规范到「终态已确认」并组织终态信封写入；
 * 准备凭证（PREPARING）遇到取消墓碑时先补绑任务号再确认终态；用量没写进去就不下结论（返回原因、
 * 由调用方推后重来）；身份对不上、证明读不出来、缺终态结果这些守住归属的校验照旧。</p>
 */
class WaitMemberSettlementTest {

    private static final String RUN_ID = "run-settlement";
    private static final String TOOL_CALL_ID = "call-1";
    private static final int ATTEMPT = 1;
    private static final String TASK_ID = "task-9";
    private static final String FINISHED_AT = "2026-09-25T02:03:04.123456";

    /** 与生产同一套模块：凭证里带时刻，读它要认 Java 时间类型。 */
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private DataAnalysisTerminalRecorder terminalRecorder;
    private WaitMemberSettlement settlement;
    private WaitMember member;
    private DataAnalysisReservation reservation;

    @BeforeEach
    void setUp() {
        terminalRecorder = Mockito.mock(DataAnalysisTerminalRecorder.class);
        settlement = new WaitMemberSettlement(terminalRecorder, objectMapper);
        member = new WaitMember();
        member.setId(41L);
        member.setRunId(RUN_ID);
        member.setGroupId(7L);
        member.setMemberIdentity("node-1:s1:call-1");
        member.setToolName("executePython");
        member.setToolCallId(TOOL_CALL_ID);
        member.setExternalOperationId(operationId());
        reservation = new DataAnalysisReservation(operationId(),
                new DataAnalysisOperationIdentity(RUN_ID, TOOL_CALL_ID, ATTEMPT),
                DataAnalysisResourceClass.STANDARD, 2,
                DataAnalysisReservationState.TASK_ATTACHED, TASK_ID, Instant.now());
    }

    /** 正常终态：凭证规范到终态已确认，用量按同一份信封幂等写进去。 */
    @Test
    void aTerminalResultRecordsUsageWithTheConfirmedEnvelope() throws Exception {
        when(terminalRecorder.upsert(any())).thenReturn(DataAnalysisUpsertOutcome.INSERTED);

        WaitMemberSettlement.Outcome outcome = settlement.settle(member, proof(reservation),
                "SUCCEEDED", result("SUCCEEDED", 0, "done", null), "{\"stdout\":\"done\"}", FINISHED_AT);

        assertThat(outcome.ok()).isTrue();
        ArgumentCaptor<DataAnalysisTerminalEnvelope> recorded =
                ArgumentCaptor.forClass(DataAnalysisTerminalEnvelope.class);
        verify(terminalRecorder).upsert(recorded.capture());
        DataAnalysisTerminalEnvelope envelope = recorded.getValue();
        assertThat(envelope.reservation().state())
                .as("写用量的凭证必须处在终态已确认")
                .isEqualTo(DataAnalysisReservationState.TERMINAL_CONFIRMED);
        assertThat(envelope.taskId()).isEqualTo(TASK_ID);
        assertThat(envelope.operationId()).isEqualTo(operationId());
        assertThat(envelope.terminalAt()).isEqualTo(Instant.parse("2026-09-25T02:03:04.123456Z"));
        assertThat(envelope.success()).isTrue();
        assertThat(envelope.background()).as("这是后台作业的结果接回").isTrue();
    }

    /** 沙箱明确拒绝创建时按工作区拒绝收尾：直接完成，不凭空补一条任务用量。 */
    @Test
    void aDurableWorkspaceRefusalSettlesWithoutInventingTaskUsage() throws Exception {
        DataAnalysisReservation preparing = new DataAnalysisReservation(
                reservation.reservationId(), reservation.identity(), reservation.resourceClass(),
                reservation.capacityUnits(), DataAnalysisReservationState.PREPARING, null,
                reservation.acquiredAt());
        WaitMemberDispatchProof proof = new WaitMemberDispatchProof(
                WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, operationId(), null,
                "sha256:fingerprint", "{}", "{}", objectMapper.writeValueAsString(preparing),
                "2026-09-29T00:00:00Z", "{\"operationId\":\"" + operationId() + "\"}")
                .withWorkspaceRefusal("WORKSPACE_DIRTY");

        assertThat(settlement.settleWorkspaceRefusal(member, proof).ok()).isTrue();

        verify(terminalRecorder, never()).upsert(any());
    }

    /** 模型可在后续分段复用同一个调用编号；两次真实任务分别按持久操作身份结清。 */
    @Test
    void firstAndLaterPythonMembersWithTheSameRawCallIdSettleTheirOwnReservations() {
        String rawCallId = "executePython_1";
        NodeWorkItemIdentity firstSegment = new NodeWorkItemIdentity(RUN_ID, 0, "node-1", 0, 0);
        NodeWorkItemIdentity laterSegment = new NodeWorkItemIdentity(RUN_ID, 0, "node-1", 0, 1);
        String firstDurableId = DurableToolCallIds.forTool("executePython", rawCallId, firstSegment);
        String laterDurableId = DurableToolCallIds.forTool("executePython", rawCallId, laterSegment);
        assertThat(firstDurableId).isNotEqualTo(rawCallId).isNotEqualTo(laterDurableId);

        DataAnalysisReservation first = reservationFor(firstDurableId, "task-first");
        DataAnalysisReservation later = reservationFor(laterDurableId, "task-later");
        WaitMember firstMember = memberFor(rawCallId, first.operationId(), 41L, 7L);
        WaitMember laterMember = memberFor(rawCallId, later.operationId(), 42L, 8L);
        when(terminalRecorder.upsert(any())).thenReturn(DataAnalysisUpsertOutcome.INSERTED);

        assertThat(settlement.settle(firstMember, proof(first), "SUCCEEDED",
                result("task-first", "SUCCEEDED", 0, "first", null), "first", FINISHED_AT).ok()).isTrue();
        assertThat(settlement.settle(laterMember, proof(later), "SUCCEEDED",
                result("task-later", "SUCCEEDED", 0, "later", null), "later", FINISHED_AT).ok()).isTrue();

        ArgumentCaptor<DataAnalysisTerminalEnvelope> recorded =
                ArgumentCaptor.forClass(DataAnalysisTerminalEnvelope.class);
        verify(terminalRecorder, org.mockito.Mockito.times(2)).upsert(recorded.capture());
        assertThat(recorded.getAllValues()).extracting(DataAnalysisTerminalEnvelope::operationId)
                .containsExactly(first.operationId(), later.operationId());
        assertThat(recorded.getAllValues()).extracting(DataAnalysisTerminalEnvelope::taskId)
                .containsExactly("task-first", "task-later");
    }

    /** 凭证换成别的持久操作身份时仍须拒绝，不能为了兼容模型原文而放松归属。 */
    @Test
    void reservationFromAnotherSegmentCannotSettleTheMember() {
        String rawCallId = "executePython_1";
        String firstDurableId = DurableToolCallIds.forTool("executePython", rawCallId,
                new NodeWorkItemIdentity(RUN_ID, 0, "node-1", 0, 0));
        String laterDurableId = DurableToolCallIds.forTool("executePython", rawCallId,
                new NodeWorkItemIdentity(RUN_ID, 0, "node-1", 0, 1));
        WaitMember firstMember = memberFor(rawCallId,
                new DataAnalysisOperationIdentity(RUN_ID, firstDurableId, ATTEMPT).operationId(), 41L, 7L);
        DataAnalysisReservation later = reservationFor(laterDurableId, "task-later");

        WaitMemberSettlement.Outcome outcome = settlement.settle(firstMember, proof(later), "SUCCEEDED",
                result("task-later", "SUCCEEDED", 0, "later", null), "later", FINISHED_AT);

        assertThat(outcome.ok()).isFalse();
        assertThat(outcome.reason()).isEqualTo("reservation_identity_mismatch");
        verify(terminalRecorder, never()).upsert(any());
    }

    /** 用量记录没写进去：不下结论，等下一轮重做（写入是幂等的）。 */
    @Test
    void aFailedUsageRecordBlocksTheSettlement() {
        when(terminalRecorder.upsert(any())).thenReturn(DataAnalysisUpsertOutcome.CONFLICT);

        WaitMemberSettlement.Outcome outcome = settlement.settle(member, proof(reservation),
                "SUCCEEDED", result("SUCCEEDED", 0, "done", null), "out", FINISHED_AT);

        assertThat(outcome.ok()).isFalse();
        assertThat(outcome.reason()).startsWith("usage:");
    }

    /** 准备凭证先落库、取消先于建任务：Sandbox 的取消墓碑有真实终态结果，应按终态记录用量。 */
    @Test
    void aPreCreateCancellationTombstoneIsSettledWithTerminalUsage() {
        DataAnalysisReservation preparing = new DataAnalysisReservation(operationId(),
                reservation.identity(), DataAnalysisResourceClass.STANDARD, 2,
                DataAnalysisReservationState.PREPARING, null, Instant.now());
        when(terminalRecorder.upsert(any())).thenReturn(DataAnalysisUpsertOutcome.INSERTED);

        WaitMemberSettlement.Outcome outcome = settlement.settle(member, proof(preparing),
                "CANCELED", result("CANCELED", 0, "", "canceled before create"),
                "canceled before create", FINISHED_AT);

        assertThat(outcome.ok()).isTrue();
        ArgumentCaptor<DataAnalysisTerminalEnvelope> recorded =
                ArgumentCaptor.forClass(DataAnalysisTerminalEnvelope.class);
        verify(terminalRecorder).upsert(recorded.capture());
        DataAnalysisTerminalEnvelope envelope = recorded.getValue();
        assertThat(envelope.reservation().state())
                .as("准备凭证在收尾时补绑任务号并确认终态")
                .isEqualTo(DataAnalysisReservationState.TERMINAL_CONFIRMED);
        assertThat(envelope.taskId()).isEqualTo(TASK_ID);
        assertThat(envelope.success()).isFalse();
    }

    /** 准备凭证遇取消墓碑：用量第一次没写进去不下结论，重试写成功后照样结清。 */
    @Test
    void preparingTombstoneSettlesAfterUsageWriteRetrySucceeds() {
        DataAnalysisReservation preparing = new DataAnalysisReservation(operationId(),
                reservation.identity(), DataAnalysisResourceClass.STANDARD, 2,
                DataAnalysisReservationState.PREPARING, null, Instant.now());
        when(terminalRecorder.upsert(any()))
                .thenReturn(DataAnalysisUpsertOutcome.CONFLICT, DataAnalysisUpsertOutcome.INSERTED);

        WaitMemberDispatchProof preproof = proof(preparing);
        SandboxTerminalResultView tombstone = result("CANCELED", -1, "", "canceled before create");
        WaitMemberSettlement.Outcome first = settlement.settle(member, preproof,
                "CANCELED", tombstone, "canceled before create", FINISHED_AT);
        assertThat(first.ok()).isFalse();
        assertThat(first.reason()).startsWith("usage:");

        WaitMemberSettlement.Outcome retry = settlement.settle(member, preproof,
                "CANCELED", tombstone, "canceled before create", FINISHED_AT);
        assertThat(retry.ok()).isTrue();
        verify(terminalRecorder, org.mockito.Mockito.times(2)).upsert(any());
    }

    /** 用量已进 Run 快照、成员还没落终态时，重试必须读到同一完成时间并命中真实幂等记录。 */
    @Test
    void retryAfterUsageInsertUsesStableSandboxFinishedAt() {
        AgentRunMapper runMapper = Mockito.mock(AgentRunMapper.class);
        AgentRunStateStore cache = Mockito.mock(AgentRunStateStore.class);
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setSnapshotJson("{}");
        when(runMapper.findById(RUN_ID)).thenReturn(run);
        when(runMapper.casUpdateDataAnalysisObservability(eq(RUN_ID), isNull(), anyString()))
                .thenAnswer(invocation -> {
                    String snapshot = invocation.getArgument(2);
                    run.setSnapshotJson("{\"data_analysis_observability\":" + snapshot + "}");
                    return 1;
                });
        DataAnalysisObservabilityService realRecorder =
                new DataAnalysisObservabilityService(runMapper, cache, objectMapper);
        WaitMemberSettlement realSettlement = new WaitMemberSettlement(realRecorder, objectMapper);
        WaitMemberDispatchProof storedProof = proof(reservation);
        SandboxTerminalResultView terminal = result("SUCCEEDED", 0, "done", null);

        // 模拟第一次用量已写成功，随后成员终态写库失败：再次调用相同结算流程。
        assertThat(realSettlement.settle(member, storedProof, "SUCCEEDED", terminal,
                "done", FINISHED_AT).ok()).isTrue();
        assertThat(realSettlement.settle(member, storedProof, "SUCCEEDED", terminal,
                "done", FINISHED_AT).ok()).isTrue();
        verify(runMapper, org.mockito.Mockito.times(1))
                .casUpdateDataAnalysisObservability(eq(RUN_ID), isNull(), anyString());
    }

    /** 没有 Sandbox 终态结果时不写任何用量。 */
    @Test
    void missingTerminalResultCannotSettle() {
        WaitMemberSettlement.Outcome outcome = settlement.settle(
                member, proof(reservation), null, null, "", FINISHED_AT);

        assertThat(outcome.ok()).isFalse();
        assertThat(outcome.reason()).isEqualTo("terminal_result_missing");
        verify(terminalRecorder, never()).upsert(any());
    }

    /** 缺 Sandbox 完成时刻时终态信封组织不出来：不下结论。 */
    @Test
    void missingSandboxFinishedAtCannotSettle() {
        WaitMemberSettlement.Outcome outcome = settlement.settle(member, proof(reservation),
                "SUCCEEDED", result("SUCCEEDED", 0, "done", null), "done", "");
        assertThat(outcome.ok()).isFalse();
        assertThat(outcome.reason()).isEqualTo("envelope_unbuildable");
        verify(terminalRecorder, never()).upsert(any());
    }

    /** 结果正文超过信封上限：摘要按上限截断，收尾照样完成。 */
    @Test
    void anOversizedPreviewIsTrimmedToTheEnvelopeLimit() {
        when(terminalRecorder.upsert(any())).thenReturn(DataAnalysisUpsertOutcome.INSERTED);
        String huge = "x".repeat(DataAnalysisTerminalEnvelope.MAX_RESULT_PREVIEW_BYTES + 5000);

        assertThat(settlement.settle(member, proof(reservation), "SUCCEEDED",
                result("SUCCEEDED", 0, "done", null), huge, FINISHED_AT).ok()).isTrue();

        ArgumentCaptor<DataAnalysisTerminalEnvelope> recorded =
                ArgumentCaptor.forClass(DataAnalysisTerminalEnvelope.class);
        verify(terminalRecorder).upsert(recorded.capture());
        assertThat(recorded.getValue().resultPreview().getBytes(java.nio.charset.StandardCharsets.UTF_8)
                .length)
                .isLessThanOrEqualTo(DataAnalysisTerminalEnvelope.MAX_RESULT_PREVIEW_BYTES);
    }

    /** 证明里的凭证读不出来：不猜、不写用量，退回重来。 */
    @Test
    void anUnreadableProofBlocksTheSettlement() {
        WaitMemberDispatchProof broken = new WaitMemberDispatchProof(
                WaitMemberDispatchProof.CURRENT_SCHEMA_VERSION, operationId(), TASK_ID,
                "sha256:fingerprint", "{}", "{}", "{不是 JSON",
                OffsetDateTime.now().toString());

        WaitMemberSettlement.Outcome outcome = settlement.settle(member, broken, "SUCCEEDED",
                result("SUCCEEDED", 0, "done", null), "out", FINISHED_AT);

        assertThat(outcome.ok()).isFalse();
        assertThat(outcome.reason()).isEqualTo("reservation_unreadable");
    }

    /** 沙箱权威查无作业：按派发前中止收尾，不写用量。 */
    @Test
    void preDispatchAbortSettlesWithoutUsage() {
        DataAnalysisReservation preparing = new DataAnalysisReservation(operationId(),
                new DataAnalysisOperationIdentity(RUN_ID, TOOL_CALL_ID, ATTEMPT),
                DataAnalysisResourceClass.STANDARD, 2,
                DataAnalysisReservationState.PREPARING, null, Instant.now());

        WaitMemberSettlement.Outcome outcome = settlement.settleNotStarted(member, proof(preparing));

        assertThat(outcome.ok()).isTrue();
        verify(terminalRecorder, never()).upsert(any());
    }

    /** 已经绑定任务的凭证不能按派发前中止收尾，否则会把真实作业的账赖掉。 */
    @Test
    void preDispatchAbortRefusesAnAttachedReservation() {
        WaitMemberSettlement.Outcome outcome = settlement.settleNotStarted(member, proof(reservation));

        assertThat(outcome.ok()).isFalse();
        assertThat(outcome.reason()).isEqualTo("predispatch_abort_identity_mismatch");
        verify(terminalRecorder, never()).upsert(any());
    }

    private String operationId() {
        return new DataAnalysisOperationIdentity(RUN_ID, TOOL_CALL_ID, ATTEMPT).operationId();
    }

    private WaitMemberDispatchProof proof(DataAnalysisReservation stored) {
        return new WaitMemberDispatchProof(WaitMemberDispatchProof.CURRENT_SCHEMA_VERSION,
                stored.operationId(), stored.taskId(), "sha256:fingerprint",
                "{\"code\":\"print(1)\"}",
                toJson(new DataAnalysisEstimate(1L, 1024L, 1, 1.0d, 0, List.of(),
                        DataAnalysisResourceClass.STANDARD, 2)),
                toJson(stored), OffsetDateTime.now().toString());
    }

    private DataAnalysisReservation reservationFor(String durableCallId, String taskId) {
        DataAnalysisOperationIdentity identity = new DataAnalysisOperationIdentity(RUN_ID, durableCallId, ATTEMPT);
        return new DataAnalysisReservation(identity.reservationId(), identity,
                DataAnalysisResourceClass.STANDARD, 2, DataAnalysisReservationState.TASK_ATTACHED,
                taskId, Instant.now());
    }

    private WaitMember memberFor(String rawCallId, String externalOperationId, long id, long groupId) {
        WaitMember candidate = new WaitMember();
        candidate.setId(id);
        candidate.setGroupId(groupId);
        candidate.setRunId(RUN_ID);
        candidate.setMemberIdentity("node-1:" + groupId + ":" + rawCallId);
        candidate.setToolName("executePython");
        candidate.setToolCallId(rawCallId);
        candidate.setExternalOperationId(externalOperationId);
        return candidate;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static SandboxTerminalResultView result(String status, int exitCode, String stdout, String error) {
        return result(TASK_ID, status, exitCode, stdout, error);
    }

    private static SandboxTerminalResultView result(String taskId, String status, int exitCode, String stdout,
                                                    String error) {
        return new SandboxTerminalResultView(status, taskId, exitCode, stdout == null ? "" : stdout,
                "", null, null, error, null, null, null, null);
    }
}

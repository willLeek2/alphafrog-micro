package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ExperimentUsageReceipt;
import world.willfrog.racing.idl.RecordExperimentUsageRequest;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * 顶层主运行结束后的幂等使用上报（方案 3.6）：确定性编号、固定差异原因与安全默认原因、
 * 跳过条件、根/子运行判定、旧运行不写状态、内容冻结与重试复用、事件采集、失败标未确认、
 * 补偿重评收口、写库 0 行处理与首次尝试时间固化语义。
 */
class FormExperimentUsageReporterTest {

    private static final String RUN_ID = "run-root-1";
    private static final String USER = "user-1";
    private static final String EXP_ID = "exp-1";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-30T10:00:00Z");
    private static final FormArchitecture SKILL = new FormArchitecture(
            FormArchitecture.MODE_SKILL_ON_DEMAND,
            FormArchitecture.PLANNING_DIRECT,
            "alphafrog.agent.skill");

    private AgentRunMapper runMapper;
    private AgentRunEventMapper eventMapper;
    private AgentExperimentClient experimentClient;
    private SkillCatalogDigestProvider digestProvider;
    private ObjectProvider<SkillCatalogDigestProvider> skillDigestProvider;
    private ObjectMapper objectMapper;
    private FormExperimentUsageReporter reporter;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        eventMapper = mock(AgentRunEventMapper.class);
        experimentClient = mock(AgentExperimentClient.class,
                withSettings().mockMaker("mock-maker-inline"));
        digestProvider = mock(SkillCatalogDigestProvider.class);
        skillDigestProvider = (ObjectProvider<SkillCatalogDigestProvider>) mock(ObjectProvider.class);
        objectMapper = new ObjectMapper();
        reporter = new FormExperimentUsageReporter(
                runMapper, eventMapper, experimentClient, skillDigestProvider, objectMapper);
        reporter.setClock(Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC));
        reporter.setRetryBackoffMillis(0L);

        when(skillDigestProvider.getIfAvailable()).thenReturn(digestProvider);
        when(digestProvider.currentDigest(any()))
                .thenReturn(SkillCatalogDigestProvider.Digest.available("sha256:digest-1"));
        when(eventMapper.listByRunIdAndType(anyString(), anyString())).thenReturn(List.of());
        when(eventMapper.countEventsByTypeForRootTree(anyString(), anyString())).thenReturn(0);
        when(experimentClient.recordUsage(anyString(), anyString(), any(RecordExperimentUsageRequest.class)))
                .thenReturn(receipt("usage-1"));
        when(runMapper.markUsageFirstAttempt(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(1);
        when(runMapper.confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(1);
    }

    // ------------------------------------------------------------------
    // 固定文案与 sameJson 语义
    // ------------------------------------------------------------------

    @Test
    void fourFixedDifferenceReasonsAndSafetyDefaultReasonHaveExactText() {
        assertThat(FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE)
                .isEqualTo("候选方案值非法，回退旧形态");
        assertThat(FormExperimentUsageReporter.DIFFERENCE_UNCONFIRMED_ADOPTED)
                .isEqualTo("评估结果未确认期间按旧形态执行");
        assertThat(FormExperimentCoordinator.FALLBACK_REASON_PINNED_INVALID)
                .isEqualTo("指定候选方案值非法，创建被拒绝");
        assertThat(FormExperimentCoordinator.FALLBACK_REASON_PINNED_CONFLICT)
                .isEqualTo("指定候选与既有分配冲突，创建被拒绝");
        assertThat(FormExperimentCoordinator.SAFETY_DEFAULT_REASON)
                .isEqualTo("候选方案不可用，按安全默认（旧形态）执行");

        assertThat(FormExperimentUsageReporter.EVENT_SKILL_DOCUMENT_READ).isEqualTo("SKILL_DOCUMENT_READ");
        assertThat(FormExperimentUsageReporter.EVENT_TOOL_CALL_FINISHED).isEqualTo("TOOL_CALL_FINISHED");
    }

    @Test
    void sameJsonComparesSemanticsIgnoringOrderWhitespaceAndNumericForm() throws Exception {
        assertThat(FormExperimentUsageReporter.sameJson(
                objectMapper.readTree("{\"a\":1,\"b\":[true,null]}"),
                objectMapper.readTree("{ \"b\" : [ true , null ] , \"a\" : 1.00 }"))).isTrue();
        assertThat(FormExperimentUsageReporter.sameJson(
                objectMapper.readTree("1"), objectMapper.readTree("1.000"))).isTrue();
        assertThat(FormExperimentUsageReporter.sameJson(
                objectMapper.readTree("{\"a\":1}"), objectMapper.readTree("{\"a\":2}"))).isFalse();
        assertThat(FormExperimentUsageReporter.sameJson(
                objectMapper.readTree("{\"a\":1}"), objectMapper.readTree("{\"a\":1,\"b\":2}"))).isFalse();
        assertThat(FormExperimentUsageReporter.sameJson(
                objectMapper.readTree("[1,2]"), objectMapper.readTree("[2,1]"))).isFalse();
        assertThat(FormExperimentUsageReporter.sameJson(null, null)).isTrue();
        assertThat(FormExperimentUsageReporter.sameJson(null, objectMapper.readTree("{}"))).isFalse();
    }

    @Test
    void semanticallySameValueJsonLeavesDifferenceReasonAndSafetyDefaultEmpty() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        // 与旧形态语义相同但空白与键序不同；即使冻结原因写着非法回退，也不得填差异原因。
        record.valueJson = "{ \"promptBusinessName\" : \"alphafrog.agent\", "
                + "\"mode\" : \"LEGACY_ALL_TOOLS\", \"planningMode\" : \"planned\" }";
        record.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE;
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getSafetyDefault()).isFalse();
        assertThat(call.request().getDifferenceReason()).isEmpty();
        assertThat(call.request().getSafetyDefaultReason()).isEmpty();
        assertThat(call.request().getAdoptedValueJson()).isEqualTo(record.valueJson);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-1");
    }

    @Test
    void differentValueJsonFillsSafetyDefaultAndFixedDifferenceReason() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        record.valueJson = SKILL.toJson();
        record.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE;
        when(runMapper.findById(RUN_ID))
                .thenReturn(runWithExt(RUN_ID, AgentRunStatus.COMPLETED, "not-json-ext"));

        assertThat(reporter.reportRootSync(RUN_ID, FreezeOutcome.of(record, null, null, null))).isTrue();

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.callId()).isEqualTo(expectedCallId(RUN_ID, EXP_ID));
        assertThat(call.request().getUsageAttemptId()).isEqualTo(expectedAttemptId(RUN_ID, EXP_ID));
        assertThat(call.request().getExperimentId()).isEqualTo(EXP_ID);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-1");
        assertThat(call.request().getAdoptedValueJson()).isEqualTo(FormArchitecture.legacy().toJson());
        assertThat(call.request().getSafetyDefault()).isTrue();
        assertThat(call.request().getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(call.request().getDifferenceReason())
                .isEqualTo("候选方案值非法，回退旧形态");
        assertThat(call.request().getOccurredAt()).isEqualTo(nowIso());
        verify(runMapper, never()).confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString());
        verify(runMapper, never()).markUsageFirstAttempt(
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void trailingContentInValueJsonIsTreatedAsDifferentAndRejectedFromSemanticEquality() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        record.valueJson = FormArchitecture.legacy().toJson() + " {\"extra\":1}";
        record.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE;
        when(runMapper.findById(RUN_ID))
                .thenReturn(runWithExt(RUN_ID, AgentRunStatus.COMPLETED, "not-json-ext"));

        assertThat(reporter.reportRootSync(RUN_ID, FreezeOutcome.of(record, null, null, null))).isTrue();

        RecordExperimentUsageRequest request = singleUsageCall(RUN_ID).request();
        assertThat(request.getSafetyDefault()).isTrue();
        assertThat(request.getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(request.getDifferenceReason())
                .isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE);
        assertThat(request.getAdoptedValueJson()).isEqualTo(FormArchitecture.legacy().toJson());
    }

    @Test
    void unconfirmedFallbackReasonMapsToUnconfirmedDifferenceReasonAfterCompensationCloses()
            throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        record.sourceKind = FormExperimentRecord.SOURCE_EVALUATION_UNCONFIRMED;
        record.valueJson = SKILL.toJson();
        record.fallback = true;
        record.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_UNCONFIRMED;
        record.evaluationUnconfirmed = false;
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        RecordExperimentUsageRequest request = singleUsageCall(RUN_ID).request();
        assertThat(request.getSafetyDefault()).isTrue();
        assertThat(request.getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(request.getDifferenceReason())
                .isEqualTo(FormExperimentUsageReporter.DIFFERENCE_UNCONFIRMED_ADOPTED);
    }

    @Test
    void pinnedInvalidAndPinnedConflictUseTheirOwnFixedDifferenceReasons() throws Exception {
        String invalidRun = "run-pinned-invalid";
        String conflictRun = "run-pinned-conflict";

        FormExperimentRecord invalid = baseRecord("exp-a", "assign-a");
        invalid.valueJson = SKILL.toJson();
        invalid.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_PINNED_INVALID;
        FormExperimentRecord conflict = baseRecord("exp-b", "assign-b");
        conflict.valueJson = SKILL.toJson();
        conflict.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_PINNED_CONFLICT;

        when(runMapper.findById(invalidRun)).thenReturn(runWithExt(invalidRun, AgentRunStatus.COMPLETED, null));
        when(runMapper.findById(conflictRun)).thenReturn(runWithExt(conflictRun, AgentRunStatus.COMPLETED, null));

        assertThat(reporter.reportRootSync(invalidRun, FreezeOutcome.of(invalid, null, null, null))).isTrue();
        assertThat(reporter.reportRootSync(conflictRun, FreezeOutcome.of(conflict, null, null, null))).isTrue();

        ArgumentCaptor<String> callIds = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<RecordExperimentUsageRequest> requests =
                ArgumentCaptor.forClass(RecordExperimentUsageRequest.class);
        verify(experimentClient, times(2)).recordUsage(anyString(), callIds.capture(), requests.capture());

        assertThat(callIds.getAllValues()).containsExactly(
                expectedCallId(invalidRun, "exp-a"), expectedCallId(conflictRun, "exp-b"));
        RecordExperimentUsageRequest invalidRequest = requests.getAllValues().get(0);
        RecordExperimentUsageRequest conflictRequest = requests.getAllValues().get(1);
        assertThat(invalidRequest.getDifferenceReason()).isEqualTo("指定候选方案值非法，创建被拒绝");
        assertThat(conflictRequest.getDifferenceReason()).isEqualTo("指定候选与既有分配冲突，创建被拒绝");
        assertThat(invalidRequest.getSafetyDefault()).isTrue();
        assertThat(invalidRequest.getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(conflictRequest.getSafetyDefault()).isTrue();
        assertThat(conflictRequest.getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(invalidRequest.getUsageAttemptId()).isEqualTo(expectedAttemptId(invalidRun, "exp-a"));
        assertThat(conflictRequest.getUsageAttemptId()).isEqualTo(expectedAttemptId(conflictRun, "exp-b"));
    }

    // ------------------------------------------------------------------
    // 跳过条件与根/子运行判定
    // ------------------------------------------------------------------

    @Test
    void debugOverrideSkipsWithDebugOverrideReason() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        record.debugOverride = true;
        record.usageAttemptId = "att-debug";
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        PatchCall patch = singlePatch(RUN_ID, USER);
        assertThat(patch.attemptId()).isEqualTo("att-debug");
        assertThat(patch.firstAttemptAt()).isEqualTo(nowIso());
        assertThat(patch.patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(patch.patch().path("skipped_reason").asText())
                .isEqualTo(FormExperimentCoordinator.SKIPPED_DEBUG_OVERRIDE);
        verify(runMapper, never()).markUsageFirstAttempt(
                anyString(), anyString(), anyString(), anyString());
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
        verifyNoInteractions(eventMapper);
    }

    @Test
    void missingExperimentSkipsWithNoExperimentReason() throws Exception {
        FormExperimentRecord record = baseRecord("", "assign-1");
        record.sourceKind = FormExperimentRecord.SOURCE_HOT_DEFAULT;
        record.usageAttemptId = "att-no-exp";
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        PatchCall patch = singlePatch(RUN_ID, USER);
        assertThat(patch.attemptId()).isEqualTo("att-no-exp");
        assertThat(patch.patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(patch.patch().path("skipped_reason").asText())
                .isEqualTo(FormExperimentCoordinator.SKIPPED_NO_EXPERIMENT);
        verify(runMapper, never()).markUsageFirstAttempt(
                anyString(), anyString(), anyString(), anyString());
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
    }

    @Test
    void blankAssignmentSkipsWithNoAssignmentReasonEvenWhenExperimentPresent() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "   ");
        record.sourceKind = FormExperimentRecord.SOURCE_ORDINARY_DEFAULT;
        record.usageAttemptId = "att-no-assign";
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        PatchCall patch = singlePatch(RUN_ID, USER);
        assertThat(patch.attemptId()).isEqualTo("att-no-assign");
        assertThat(patch.patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(patch.patch().path("skipped_reason").asText())
                .isEqualTo(FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT);
        verify(runMapper, never()).markUsageFirstAttempt(
                anyString(), anyString(), anyString(), anyString());
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
    }

    @Test
    void nonBlankAssignmentWithOrdinaryDefaultSourceIsNotSkipped() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-ordinary");
        record.sourceKind = FormExperimentRecord.SOURCE_ORDINARY_DEFAULT;
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-ordinary");
        assertThat(call.request().getSafetyDefault()).isFalse();
        verify(runMapper, times(2)).confirmFormExperimentUsage(
                eq(RUN_ID), eq(USER), eq(expectedAttemptId(RUN_ID, EXP_ID)),
                anyString(), eq(nowIso()));
    }

    @Test
    void childRunAndForeignRootRunAreSkippedWithoutWrites() throws Exception {
        String childRun = "run-child";
        String foreignRootRun = "run-foreign-root";
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        record.usageAttemptId = "att-skip-child";

        when(runMapper.findById(childRun)).thenReturn(runWithExt(
                childRun, AgentRunStatus.COMPLETED,
                extJson(record, Map.of(RootFormLock.CHILD_RUN, true))));
        when(runMapper.findById(foreignRootRun)).thenReturn(runWithExt(
                foreignRootRun, AgentRunStatus.COMPLETED,
                extJson(record, Map.of(RootFormLock.ROOT_RUN_ID, "some-other-root"))));

        assertThat(reporter.reportRootSync(childRun)).isFalse();
        assertThat(reporter.reportRootSync(foreignRootRun)).isFalse();

        verify(runMapper).findById(childRun);
        verify(runMapper).findById(foreignRootRun);
        verify(runMapper, never()).findByIdAndUser(anyString(), anyString());
        verify(runMapper, never()).markUsageFirstAttempt(
                anyString(), anyString(), anyString(), anyString());
        verify(runMapper, never()).confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString());
        verifyNoInteractions(eventMapper, experimentClient);
    }

    @Test
    void rootRunWithRootRunIdEqualToSelfIsReported() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of(RootFormLock.ROOT_RUN_ID, RUN_ID));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getExperimentId()).isEqualTo(EXP_ID);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-1");
    }

    @Test
    void legacyRunWithoutFormExperimentIsSkippedWithoutWrites() {
        when(runMapper.findById(RUN_ID)).thenReturn(runWithExt(
                RUN_ID, AgentRunStatus.COMPLETED, "{\"prompt_business_name\":\"alphafrog.agent\"}"));

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        verify(runMapper).findById(RUN_ID);
        verifyNoMoreInteractions(runMapper);
        verifyNoInteractions(eventMapper, experimentClient);
    }

    @Test
    void alreadyRecordedOrSkippedRunIsNoOpWithoutWrites() throws Exception {
        String recordedRun = "run-recorded";
        String skippedRun = "run-skipped";
        FormExperimentRecord recorded = baseRecord(EXP_ID, "assign-1");
        recorded.usageStatus = FormExperimentRecord.USAGE_RECORDED;
        FormExperimentRecord skipped = baseRecord(EXP_ID, "assign-1");
        skipped.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
        skipped.skippedReason = FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT;

        when(runMapper.findById(recordedRun))
                .thenReturn(runWithExt(recordedRun, AgentRunStatus.COMPLETED, extJson(recorded, Map.of())));
        when(runMapper.findById(skippedRun))
                .thenReturn(runWithExt(skippedRun, AgentRunStatus.COMPLETED, extJson(skipped, Map.of())));

        assertThat(reporter.reportRootSync(recordedRun)).isFalse();
        assertThat(reporter.reportRootSync(skippedRun)).isFalse();

        verify(runMapper).findById(recordedRun);
        verify(runMapper).findById(skippedRun);
        verify(runMapper, never()).markUsageFirstAttempt(
                anyString(), anyString(), anyString(), anyString());
        verify(runMapper, never()).confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString());
        verifyNoInteractions(eventMapper, experimentClient);
    }

    // ------------------------------------------------------------------
    // 上报成功、内容冻结、重试与失败
    // ------------------------------------------------------------------

    @Test
    void reportSuccessFreezesPayloadWritesRecordedAndUsesDeterministicIds() throws Exception {
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = EXP_ID;
        record.assignmentId = "assign-1";
        record.candidateId = "cand-1";
        record.configurationVersion = 2;
        record.sourceKind = FormExperimentRecord.SOURCE_EXPERIMENT;
        record.applied = SKILL;
        record.appliedJson = SKILL.toJson();
        record.valueJson = SKILL.toJson();
        record.toolProfileId = SKILL.toolProfileId();
        record.usageStatus = FormExperimentRecord.USAGE_PENDING;
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        when(eventMapper.listByRunIdAndType(RUN_ID, "SKILL_DOCUMENT_READ")).thenReturn(Arrays.asList(
                event("{\"skill\":\"fund-nav\",\"path\":\"fund-nav/SKILL.md\"}"),
                event("{\"skill\":\"stock-market\",\"path\":\"stock-market/SKILL.md\"}"),
                event("{\"skill\":\"fund-nav\",\"path\":\"fund-nav/other.md\"}"),
                event("not-json"),
                event("{\"skill\":\"   \"}"),
                event("{\"path\":\"no-skill\"}")));
        when(eventMapper.countEventsByTypeForRootTree(RUN_ID, "TOOL_CALL_FINISHED")).thenReturn(12);
        when(experimentClient.recordUsage(anyString(), anyString(), any(RecordExperimentUsageRequest.class)))
                .thenReturn(receipt("usage-9"));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        String expectedAttempt = expectedAttemptId(RUN_ID, EXP_ID);
        String expectedCall = expectedCallId(RUN_ID, EXP_ID);
        verify(runMapper).findById(RUN_ID);
        verify(runMapper).markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso());
        verify(eventMapper).listByRunIdAndType(RUN_ID, "SKILL_DOCUMENT_READ");
        verify(eventMapper).countEventsByTypeForRootTree(RUN_ID, "TOOL_CALL_FINISHED");

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.callId()).isEqualTo(expectedCall);
        RecordExperimentUsageRequest request = call.request();
        assertThat(request.getExperimentId()).isEqualTo(EXP_ID);
        assertThat(request.getAssignmentId()).isEqualTo("assign-1");
        assertThat(request.getUsageAttemptId()).isEqualTo(expectedAttempt);
        assertThat(request.getOccurredAt()).isEqualTo(nowIso());
        assertThat(request.getSafetyDefault()).isFalse();
        assertThat(request.getDifferenceReason()).isEmpty();
        assertThat(request.getSafetyDefaultReason()).isEmpty();
        assertThat(request.getAdoptedValueJson()).isEqualTo(SKILL.toJson());

        JsonNode result = objectMapper.readTree(request.getResultJson());
        assertThat(result.path("platform").asText()).isEqualTo("alphafrog");
        assertThat(result.path("schema_version").asInt()).isEqualTo(1);
        assertThat(result.path("run_status").asText()).isEqualTo("COMPLETED");
        assertThat(result.path("tool_profile_id").asText()).isEqualTo(SKILL.toolProfileId());
        assertThat(result.path("skill_catalog_digest").asText()).isEqualTo("sha256:digest-1");
        assertThat(result.path("skill_catalog_digest_error").asText()).isEmpty();
        assertThat(result.path("skills_read").toString()).isEqualTo("[\"fund-nav\",\"stock-market\"]");
        assertThat(result.path("tool_calls_used").asInt()).isEqualTo(12);

        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(2);
        PatchCall freeze = patches.get(0);
        assertThat(freeze.attemptId()).isEqualTo(expectedAttempt);
        assertThat(freeze.firstAttemptAt()).isEqualTo(nowIso());
        assertThat(fieldNames(freeze.patch())).containsExactly("usage_payload_json");
        JsonNode frozen = freeze.patch().path("usage_payload_json");
        assertThat(frozen.path("skills_read").toString()).isEqualTo("[\"fund-nav\",\"stock-market\"]");
        assertThat(frozen.path("tool_calls_used").asInt()).isEqualTo(12);

        PatchCall recorded = patches.get(1);
        assertThat(recorded.attemptId()).isEqualTo(expectedAttempt);
        assertThat(recorded.firstAttemptAt()).isEqualTo(nowIso());
        assertThat(recorded.patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_RECORDED);
        assertThat(recorded.patch().path("usage_id").asText()).isEqualTo("usage-9");
        assertThat(recorded.patch().path("reported_at").asText()).isEqualTo(nowIso());
        assertThat(recorded.patch().path("skipped_reason").asText()).isEmpty();
        assertThat(recorded.patch().has("usage_first_attempt_at")).isFalse();
    }

    @Test
    void failedReportMarksUnconfirmedAndRetryReusesFrozenPayloadAndFirstAttemptAt() throws Exception {
        FormExperimentRecord initial = baseRecord(EXP_ID, "assign-1");
        initial.sourceKind = FormExperimentRecord.SOURCE_EXPERIMENT;
        AtomicReference<String> extRef = new AtomicReference<>(extJson(initial, Map.of()));
        when(runMapper.findById(RUN_ID)).thenAnswer(
                invocation -> runWithExt(RUN_ID, AgentRunStatus.COMPLETED, extRef.get()));

        when(eventMapper.listByRunIdAndType(RUN_ID, "SKILL_DOCUMENT_READ"))
                .thenReturn(List.of(event("{\"skill\":\"fund-nav\"}")));
        when(eventMapper.countEventsByTypeForRootTree(RUN_ID, "TOOL_CALL_FINISHED")).thenReturn(3);
        when(experimentClient.recordUsage(anyString(), anyString(), any(RecordExperimentUsageRequest.class)))
                .thenThrow(RacingCallException.failure("PERSISTENCE_UNCONFIRMED", "lost"));

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        String expectedAttempt = expectedAttemptId(RUN_ID, EXP_ID);
        String expectedCall = expectedCallId(RUN_ID, EXP_ID);
        verify(runMapper).markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso());

        ArgumentCaptor<String> callIds = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<RecordExperimentUsageRequest> requests =
                ArgumentCaptor.forClass(RecordExperimentUsageRequest.class);
        verify(experimentClient, times(3)).recordUsage(eq(RUN_ID), callIds.capture(), requests.capture());
        assertThat(callIds.getAllValues()).containsOnly(expectedCall);
        for (RecordExperimentUsageRequest request : requests.getAllValues()) {
            assertThat(request.getUsageAttemptId()).isEqualTo(expectedAttempt);
            assertThat(request.getOccurredAt()).isEqualTo(nowIso());
            JsonNode result = objectMapper.readTree(request.getResultJson());
            assertThat(result.path("tool_calls_used").asInt()).isEqualTo(3);
            assertThat(result.path("skills_read").toString()).isEqualTo("[\"fund-nav\"]");
        }

        List<PatchCall> firstRoundPatches = allPatches(RUN_ID, USER);
        assertThat(firstRoundPatches).hasSize(2);
        PatchCall freeze = firstRoundPatches.get(0);
        assertThat(fieldNames(freeze.patch())).containsExactly("usage_payload_json");
        JsonNode frozenPayloadNode = freeze.patch().path("usage_payload_json");
        PatchCall unconfirmed = firstRoundPatches.get(1);
        assertThat(unconfirmed.patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_UNCONFIRMED);
        assertThat(unconfirmed.patch().has("usage_first_attempt_at")).isFalse();

        // 模拟下一轮重试：库里保留冻结内容与已固化的首次尝试时间，状态为 UNCONFIRMED。
        @SuppressWarnings("unchecked")
        Map<String, Object> frozenPayload =
                objectMapper.convertValue(frozenPayloadNode, LinkedHashMap.class);
        FormExperimentRecord frozenRecord = baseRecord(EXP_ID, "assign-1");
        frozenRecord.usageStatus = FormExperimentRecord.USAGE_UNCONFIRMED;
        frozenRecord.usageAttemptId = expectedAttempt;
        frozenRecord.usageCallId = expectedCall;
        frozenRecord.usageFirstAttemptAt = nowIso();
        frozenRecord.usagePayload = frozenPayload;
        extRef.set(extJson(frozenRecord, Map.of()));

        when(runMapper.markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso())).thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER))
                .thenAnswer(invocation -> runWithExt(RUN_ID, AgentRunStatus.COMPLETED, extRef.get()));
        when(digestProvider.currentDigest(any()))
                .thenReturn(SkillCatalogDigestProvider.Digest.available("sha256:changed"));
        when(experimentClient.recordUsage(anyString(), anyString(), any(RecordExperimentUsageRequest.class)))
                .thenReturn(receipt("usage-2"));
        clearInvocations(experimentClient, eventMapper, runMapper);

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        verifyNoInteractions(eventMapper);
        verify(runMapper).findByIdAndUser(RUN_ID, USER);
        verify(runMapper).markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso());
        UsageCall retryCall = singleUsageCall(RUN_ID);
        assertThat(retryCall.callId()).isEqualTo(expectedCall);
        assertThat(retryCall.request().getUsageAttemptId()).isEqualTo(expectedAttempt);
        JsonNode retryResult = objectMapper.readTree(retryCall.request().getResultJson());
        assertThat(retryResult).isEqualTo(frozenPayloadNode);
        assertThat(retryResult.path("skill_catalog_digest").asText()).isEqualTo("sha256:digest-1");

        List<PatchCall> retryPatches = allPatches(RUN_ID, USER);
        assertThat(retryPatches).hasSize(1);
        PatchCall retryRecorded = retryPatches.get(0);
        assertThat(retryRecorded.attemptId()).isEqualTo(expectedAttempt);
        assertThat(retryRecorded.firstAttemptAt()).isEqualTo(nowIso());
        assertThat(retryRecorded.patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_RECORDED);
        assertThat(retryRecorded.patch().path("usage_id").asText()).isEqualTo("usage-2");
        assertThat(retryRecorded.patch().has("usage_first_attempt_at")).isFalse();
        assertThat(retryRecorded.patch().has("usage_payload_json")).isFalse();
    }

    @Test
    void explicitRejectionMarksUnconfirmedWithoutRetry() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.recordUsage(anyString(), anyString(), any(RecordExperimentUsageRequest.class)))
                .thenThrow(RacingCallException.failure("INVALID_ARGUMENT", "rejected"));

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        verify(experimentClient, times(1)).recordUsage(
                eq(RUN_ID), eq(expectedCallId(RUN_ID, EXP_ID)), any(RecordExperimentUsageRequest.class));
        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(2);
        assertThat(patches.get(0).patch().has("usage_payload_json")).isTrue();
        assertThat(patches.get(1).patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_UNCONFIRMED);
    }

    @Test
    void digestProviderReceivesPersistedLaneTagOnBothReportPaths() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        AgentRun laneRun = runWithExt(RUN_ID, AgentRunStatus.COMPLETED, extJson(record, Map.of()));
        laneRun.setLaneTag("v18-p01a");
        when(runMapper.findById(RUN_ID)).thenReturn(laneRun);
        when(digestProvider.currentDigest("v18-p01a"))
                .thenReturn(SkillCatalogDigestProvider.Digest.available("sha256:lane-digest"));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        verify(digestProvider).currentDigest("v18-p01a");
        UsageCall call = singleUsageCall(RUN_ID);
        JsonNode result = objectMapper.readTree(call.request().getResultJson());
        assertThat(result.path("skill_catalog_digest").asText()).isEqualTo("sha256:lane-digest");

        // 内存重载路径同样用读到的根运行泳道标签读取摘要。
        clearInvocations(digestProvider, experimentClient);
        FormExperimentRecord reload = baseRecord(EXP_ID, "assign-2");
        assertThat(reporter.reportRootSync(RUN_ID, FreezeOutcome.of(reload, null, null, null))).isTrue();
        verify(digestProvider).currentDigest("v18-p01a");
    }

    // ------------------------------------------------------------------
    // 事件采集
    // ------------------------------------------------------------------

    @Test
    void collectsDistinctSkillsInOrderAndUsesRootTreeToolCallCount() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        record.toolProfileId = "";
        when(runMapper.findById(RUN_ID)).thenReturn(null);
        when(skillDigestProvider.getIfAvailable()).thenReturn(null);
        when(eventMapper.listByRunIdAndType(RUN_ID, "SKILL_DOCUMENT_READ")).thenReturn(Arrays.asList(
                event("{\"skill\":\"fund-nav\"}"),
                event("{\"skill\":\"stock-market\"}"),
                event("{\"skill\":\"fund-nav\"}"),
                event("broken-json"),
                event("{\"skill\":\"  \"}"),
                event("{\"skill\":123}"),
                event("{}")));
        when(eventMapper.countEventsByTypeForRootTree(RUN_ID, "TOOL_CALL_FINISHED")).thenReturn(27);

        assertThat(reporter.reportRootSync(RUN_ID, FreezeOutcome.of(record, null, null, null))).isTrue();

        UsageCall call = singleUsageCall(RUN_ID);
        JsonNode result = objectMapper.readTree(call.request().getResultJson());
        assertThat(result.path("skills_read").toString()).isEqualTo("[\"fund-nav\",\"stock-market\"]");
        assertThat(result.path("tool_calls_used").asInt()).isEqualTo(27);
        assertThat(result.path("tool_profile_id").asText())
                .isEqualTo(FormArchitecture.legacy().toolProfileId());
        assertThat(result.path("skill_catalog_digest").asText()).isEmpty();
        assertThat(result.path("skill_catalog_digest_error").asText())
                .isEqualTo("skill_catalog_digest_provider_unavailable");
        assertThat(result.path("run_status").asText()).isEqualTo("FAILED");
        verify(eventMapper).listByRunIdAndType(RUN_ID, "SKILL_DOCUMENT_READ");
        verify(eventMapper).countEventsByTypeForRootTree(RUN_ID, "TOOL_CALL_FINISHED");
    }

    @Test
    void databaseOverloadReadsFormExperimentFromExtById() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        verify(runMapper).findById(RUN_ID);
        verify(runMapper, never()).findByIdAndUser(anyString(), anyString());
        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getExperimentId()).isEqualTo(EXP_ID);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-1");
    }

    @Test
    void inMemoryReloadDoesNotReadExtViaFindByIdAndUserOrPersist() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        when(runMapper.findById(RUN_ID)).thenReturn(
                runWithExt(RUN_ID, AgentRunStatus.COMPLETED, "{not-valid-json"));

        assertThat(reporter.reportRootSync(RUN_ID, FreezeOutcome.of(record, null, null, null))).isTrue();

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.callId()).isEqualTo(expectedCallId(RUN_ID, EXP_ID));
        assertThat(call.request().getUsageAttemptId()).isEqualTo(expectedAttemptId(RUN_ID, EXP_ID));
        JsonNode result = objectMapper.readTree(call.request().getResultJson());
        assertThat(result.path("run_status").asText()).isEqualTo("COMPLETED");
        verify(runMapper).findById(RUN_ID);
        verify(runMapper, never()).findByIdAndUser(anyString(), anyString());
        verify(runMapper, never()).markUsageFirstAttempt(
                anyString(), anyString(), anyString(), anyString());
        verify(runMapper, never()).confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString());
    }

    // ------------------------------------------------------------------
    // 首次尝试时间与写库 0 行
    // ------------------------------------------------------------------

    @Test
    void markUsageFirstAttemptZeroRowsAlreadyFrozenContinuesNormal() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        String expectedAttempt = expectedAttemptId(RUN_ID, EXP_ID);
        record.usageAttemptId = expectedAttempt;
        record.usageCallId = expectedCallId(RUN_ID, EXP_ID);
        record.usageFirstAttemptAt = "2026-12-01T00:00:00Z";
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(runMapper.markUsageFirstAttempt(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER)).thenReturn(
                runWithExt(RUN_ID, AgentRunStatus.COMPLETED, extJson(record, Map.of())));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        verify(runMapper).markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso());
        verify(runMapper).findByIdAndUser(RUN_ID, USER);
        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getUsageAttemptId()).isEqualTo(expectedAttempt);
        for (PatchCall patch : allPatches(RUN_ID, USER)) {
            assertThat(patch.firstAttemptAt()).isEqualTo(nowIso());
            assertThat(patch.patch().has("usage_first_attempt_at")).isFalse();
        }
    }

    @Test
    void markUsageFirstAttemptZeroRowsConditionMismatchWarnsButContinues() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        String expectedAttempt = expectedAttemptId(RUN_ID, EXP_ID);
        record.usageAttemptId = expectedAttempt;
        record.usageCallId = expectedCallId(RUN_ID, EXP_ID);
        record.usageFirstAttemptAt = "";
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(runMapper.markUsageFirstAttempt(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER)).thenReturn(
                runWithExt(RUN_ID, AgentRunStatus.COMPLETED, extJson(record, Map.of())));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        verify(runMapper).markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso());
        verify(runMapper).findByIdAndUser(RUN_ID, USER);
        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getUsageAttemptId()).isEqualTo(expectedAttempt);
        for (PatchCall patch : allPatches(RUN_ID, USER)) {
            assertThat(patch.firstAttemptAt()).isEqualTo(nowIso());
            assertThat(patch.patch().has("usage_first_attempt_at")).isFalse();
        }
    }

    @Test
    void payloadFreezeZeroRowsAbandonsReportAsWriteFailure() throws Exception {
        FormExperimentRecord record = baseRecord(EXP_ID, "assign-1");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(runMapper.confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(0);

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        String expectedAttempt = expectedAttemptId(RUN_ID, EXP_ID);
        verify(runMapper).markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso());
        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(1);
        assertThat(patches.get(0).attemptId()).isEqualTo(expectedAttempt);
        assertThat(fieldNames(patches.get(0).patch())).containsExactly("usage_payload_json");
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
    }

    // ------------------------------------------------------------------
    // 补偿重评与补偿任务
    // ------------------------------------------------------------------

    @Test
    void compensationValidAssignmentClosesUnconfirmedWithUnconfirmedDifferenceReason() throws Exception {
        FormExperimentRecord record = unconfirmedRecord("cand-p");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("cand-p")))
                .thenReturn(evaluationValue(SKILL.toJson(), "assign-9", "cand-9", 3,
                        ValueSourceKind.EXPERIMENT));
        when(experimentClient.recordUsage(anyString(), anyString(), any(RecordExperimentUsageRequest.class)))
                .thenReturn(receipt("usage-3"));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson(), "cand-p");
        verify(experimentClient, never()).evaluate(
                anyString(), anyString(), anyString(), anyString());

        String expectedAttempt = expectedAttemptId(RUN_ID, EXP_ID);
        verify(runMapper).markUsageFirstAttempt(RUN_ID, USER, expectedAttempt, nowIso());

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-9");
        assertThat(call.request().getSafetyDefault()).isTrue();
        assertThat(call.request().getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(call.request().getDifferenceReason())
                .isEqualTo("评估结果未确认期间按旧形态执行");

        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(3);
        JsonNode closePatch = patches.get(0).patch();
        assertThat(closePatch.path("assignment_id").asText()).isEqualTo("assign-9");
        assertThat(closePatch.path("candidate_id").asText()).isEqualTo("cand-9");
        assertThat(closePatch.path("configuration_version").asLong()).isEqualTo(3L);
        assertThat(closePatch.path("value_json").asText()).isEqualTo(SKILL.toJson());
        assertThat(closePatch.path("source_kind").asText()).isEqualTo("EXPERIMENT");
        assertThat(closePatch.path("evaluation_unconfirmed").asBoolean()).isFalse();
        assertThat(closePatch.has("usage_status")).isFalse();
        assertThat(closePatch.has("fallback_reason")).isFalse();
        assertThat(closePatch.has("usage_first_attempt_at")).isFalse();
        assertThat(patches.get(1).patch().has("usage_payload_json")).isTrue();
        assertThat(patches.get(2).patch().path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_RECORDED);
        assertThat(patches.get(2).patch().path("usage_id").asText()).isEqualTo("usage-3");
    }

    @Test
    void compensationValidNoAssignmentMarksSkippedNoAssignment() throws Exception {
        FormExperimentRecord record = unconfirmedRecord("cand-p");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("cand-p")))
                .thenReturn(evaluationValue(SKILL.toJson(), "", null, 0,
                        ValueSourceKind.ORDINARY_DEFAULT));

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        verify(experimentClient, never()).evaluate(
                anyString(), anyString(), anyString(), anyString());
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(1);
        JsonNode patch = patches.get(0).patch();
        assertThat(patch.path("assignment_id").asText()).isEmpty();
        assertThat(patch.path("evaluation_unconfirmed").asBoolean()).isFalse();
        assertThat(patch.path("usage_status").asText())
                .isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(patch.path("skipped_reason").asText())
                .isEqualTo(FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT);
    }

    @Test
    void compensationInvalidCandidateFallsBackAndUsesInvalidCandidateReason() throws Exception {
        FormExperimentRecord record = unconfirmedRecord("cand-p");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("cand-p")))
                .thenReturn(evaluationValue("{\"mode\":\"BROKEN\"}", "assign-bad", "cand-bad", 7,
                        ValueSourceKind.EXPERIMENT));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-bad");
        assertThat(call.request().getSafetyDefault()).isTrue();
        assertThat(call.request().getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(call.request().getDifferenceReason()).isEqualTo("候选方案值非法，回退旧形态");
        assertThat(call.request().getAdoptedValueJson()).isEqualTo(FormArchitecture.legacy().toJson());

        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(3);
        JsonNode closePatch = patches.get(0).patch();
        assertThat(closePatch.path("fallback_reason").asText())
                .isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE);
        assertThat(closePatch.path("evaluation_unconfirmed").asBoolean()).isFalse();
        assertThat(closePatch.path("assignment_id").asText()).isEqualTo("assign-bad");
    }

    @Test
    void compensationConflictReadsBackExistingAssignmentWithoutPinnedCandidate() throws Exception {
        FormExperimentRecord record = unconfirmedRecord("cand-p");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("cand-p")))
                .thenThrow(RacingCallException.failure("CONFLICT", "already assigned"));
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson())))
                .thenReturn(evaluationValue(SKILL.toJson(), "assign-existing", "cand-existing", 4,
                        ValueSourceKind.EXPERIMENT));

        assertThat(reporter.reportRootSync(RUN_ID)).isTrue();

        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson(), "cand-p");
        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson());

        UsageCall call = singleUsageCall(RUN_ID);
        assertThat(call.request().getAssignmentId()).isEqualTo("assign-existing");
        assertThat(call.request().getSafetyDefault()).isTrue();
        assertThat(call.request().getSafetyDefaultReason())
                .isEqualTo(FormExperimentCoordinator.SAFETY_DEFAULT_REASON);
        assertThat(call.request().getDifferenceReason())
                .isEqualTo("评估结果未确认期间按旧形态执行");

        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(3);
        JsonNode closePatch = patches.get(0).patch();
        assertThat(closePatch.path("assignment_id").asText()).isEqualTo("assign-existing");
        assertThat(closePatch.path("candidate_id").asText()).isEqualTo("cand-existing");
        assertThat(closePatch.path("configuration_version").asLong()).isEqualTo(4L);
        assertThat(closePatch.path("source_kind").asText()).isEqualTo("EXPERIMENT");
        assertThat(closePatch.path("evaluation_unconfirmed").asBoolean()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "PINNED_CANDIDATE_NOT_ALLOWED",
            "PINNED_CANDIDATE_NOT_ELIGIBLE",
            "INVALID_ARGUMENT"
    })
    void compensationPinnedCandidateRejectedDoesNotCallOrdinaryEvaluateAndStaysUnconfirmed(String code) {
        FormExperimentRecord record = unconfirmedRecord("cand-p");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("cand-p")))
                .thenThrow(RacingCallException.failure(code, "rejected"));

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson(), "cand-p");
        verify(experimentClient, never()).evaluate(
                anyString(), anyString(), anyString(), anyString());
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
        verify(runMapper, never()).confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString());
        verify(runMapper).markUsageFirstAttempt(
                eq(RUN_ID), eq(USER), eq(expectedAttemptId(RUN_ID, EXP_ID)), eq(nowIso()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PERSISTENCE_UNCONFIRMED", "UNAVAILABLE", "DEADLINE_EXCEEDED"})
    void compensationRetryableEvaluateFailureStaysUnconfirmed(String code) {
        FormExperimentRecord record = unconfirmedRecord("");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("")))
                .thenThrow(RacingCallException.failure(code, "no conclusion"));

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson(), "");
        verify(experimentClient, never()).evaluate(
                anyString(), anyString(), anyString(), anyString());
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
        verify(runMapper, never()).confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void compensationConflictReadbackRetryableStaysUnconfirmed() {
        FormExperimentRecord record = unconfirmedRecord("cand-p");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("cand-p")))
                .thenThrow(RacingCallException.failure("CONFLICT", "already assigned"));
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson())))
                .thenThrow(RacingCallException.failure("PERSISTENCE_UNCONFIRMED", "no conclusion"));

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson(), "cand-p");
        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson());
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
        verify(runMapper, never()).confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void compensationWritePatchZeroRowsAbandonsReport() {
        FormExperimentRecord record = unconfirmedRecord("cand-p");
        stubRun(record, AgentRunStatus.COMPLETED, Map.of());
        when(experimentClient.evaluate(
                eq(RUN_ID), eq(EXP_ID), eq(FormArchitecture.legacy().toJson()),
                eq(FormExperimentCoordinator.ordinaryDefaultSourceJson()), eq("cand-p")))
                .thenReturn(evaluationValue(SKILL.toJson(), "assign-9", "cand-9", 3,
                        ValueSourceKind.EXPERIMENT));
        when(runMapper.confirmFormExperimentUsage(
                anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(0);

        assertThat(reporter.reportRootSync(RUN_ID)).isFalse();

        verify(experimentClient).evaluate(
                RUN_ID, EXP_ID, FormArchitecture.legacy().toJson(),
                FormExperimentCoordinator.ordinaryDefaultSourceJson(), "cand-p");
        verify(experimentClient, never()).recordUsage(
                anyString(), anyString(), any(RecordExperimentUsageRequest.class));
        List<PatchCall> patches = allPatches(RUN_ID, USER);
        assertThat(patches).hasSize(1);
        assertThat(patches.get(0).patch().path("assignment_id").asText()).isEqualTo("assign-9");
        assertThat(patches.get(0).patch().path("evaluation_unconfirmed").asBoolean()).isFalse();
    }

    @Test
    void compensatePendingScansWithSevenDayWindow() {
        String expectedWindowStart =
                OffsetDateTime.ofInstant(FIXED_INSTANT, ZoneOffset.UTC).minusDays(7).toString();
        when(runMapper.countExpiredPendingFormUsage(expectedWindowStart)).thenReturn(2);
        when(runMapper.selectRootsWithPendingFormUsage(20, expectedWindowStart)).thenReturn(List.of());

        reporter.compensatePending();

        verify(runMapper).countExpiredPendingFormUsage(expectedWindowStart);
        verify(runMapper).selectRootsWithPendingFormUsage(20, expectedWindowStart);
        verifyNoInteractions(eventMapper, experimentClient);
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static FormExperimentRecord baseRecord(String experimentId, String assignmentId) {
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = experimentId;
        record.assignmentId = assignmentId;
        record.sourceKind = FormExperimentRecord.SOURCE_EXPERIMENT;
        record.applied = FormArchitecture.legacy();
        record.appliedJson = FormArchitecture.legacy().toJson();
        record.toolProfileId = FormArchitecture.legacy().toolProfileId();
        record.valueJson = FormArchitecture.legacy().toJson();
        record.usageStatus = FormExperimentRecord.USAGE_PENDING;
        record.usageAttemptId = "";
        record.usageCallId = "";
        return record;
    }

    private static FormExperimentRecord unconfirmedRecord(String pinnedCandidateId) {
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = EXP_ID;
        record.sourceKind = FormExperimentRecord.SOURCE_EVALUATION_UNCONFIRMED;
        record.applied = FormArchitecture.legacy();
        record.appliedJson = FormArchitecture.legacy().toJson();
        record.toolProfileId = FormArchitecture.legacy().toolProfileId();
        record.valueJson = "";
        record.pinnedCandidateId = pinnedCandidateId == null ? "" : pinnedCandidateId;
        record.fallback = true;
        record.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_UNCONFIRMED;
        record.evaluationUnconfirmed = true;
        record.usageStatus = FormExperimentRecord.USAGE_UNCONFIRMED;
        record.usageAttemptId = "";
        record.usageCallId = "";
        record.usageFirstAttemptAt = "2026-12-29T00:00:00Z";
        return record;
    }

    private void stubRun(FormExperimentRecord record, AgentRunStatus status, Map<String, Object> extra) {
        when(runMapper.findById(RUN_ID))
                .thenReturn(runWithExt(RUN_ID, status, extJson(record, extra)));
    }

    private String extJson(FormExperimentRecord record, Map<String, Object> extra) {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put(RootFormLock.FORM_EXPERIMENT, record.toMap());
        if (extra != null) {
            ext.putAll(extra);
        }
        try {
            return objectMapper.writeValueAsString(ext);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static AgentRun runWithExt(String runId, AgentRunStatus status, String ext) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setUserId(USER);
        run.setStatus(status);
        run.setExt(ext);
        return run;
    }

    private static AgentRunEvent event(String payloadJson) {
        AgentRunEvent event = new AgentRunEvent();
        event.setPayloadJson(payloadJson);
        return event;
    }

    private static ExperimentUsageReceipt receipt(String usageId) {
        return ExperimentUsageReceipt.newBuilder().setUsageId(usageId).build();
    }

    private static EvaluationValue evaluationValue(String valueJson, String assignmentId,
                                                   String candidateId, long configurationVersion,
                                                   ValueSourceKind kind) {
        world.willfrog.racing.idl.ValueSource.Builder source =
                world.willfrog.racing.idl.ValueSource.newBuilder().setKind(kind);
        if (candidateId != null && !candidateId.isEmpty()) {
            source.setCandidateId(candidateId);
        }
        if (configurationVersion > 0) {
            source.setConfigurationVersion(configurationVersion);
        }
        return EvaluationValue.newBuilder()
                .setValueJson(valueJson == null ? "" : valueJson)
                .setAssignmentId(assignmentId == null ? "" : assignmentId)
                .setSource(source)
                .build();
    }

    private static String expectedAttemptId(String runId, String experimentId) {
        return UUID.nameUUIDFromBytes(
                ("alphafrog-form-usage:" + runId + ":" + experimentId)
                        .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String expectedCallId(String runId, String experimentId) {
        return "form-usage:" + runId + ":" + experimentId;
    }

    private static String nowIso() {
        return OffsetDateTime.ofInstant(FIXED_INSTANT, ZoneOffset.UTC).toString();
    }

    private record UsageCall(String callId, RecordExperimentUsageRequest request) {
    }

    private record PatchCall(String attemptId, JsonNode patch, String firstAttemptAt) {
    }

    private UsageCall singleUsageCall(String runId) {
        ArgumentCaptor<String> callIds = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<RecordExperimentUsageRequest> requests =
                ArgumentCaptor.forClass(RecordExperimentUsageRequest.class);
        verify(experimentClient).recordUsage(eq(runId), callIds.capture(), requests.capture());
        return new UsageCall(callIds.getValue(), requests.getValue());
    }

    private List<PatchCall> allPatches(String runId, String userId) {
        ArgumentCaptor<String> attempts = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> patchJsons = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> firstAttemptAts = ArgumentCaptor.forClass(String.class);
        verify(runMapper, org.mockito.Mockito.atLeastOnce()).confirmFormExperimentUsage(
                eq(runId), eq(userId), attempts.capture(), patchJsons.capture(), firstAttemptAts.capture());
        List<PatchCall> calls = new ArrayList<>();
        List<String> attemptValues = attempts.getAllValues();
        List<String> patchValues = patchJsons.getAllValues();
        List<String> firstAtValues = firstAttemptAts.getAllValues();
        for (int i = 0; i < patchValues.size(); i++) {
            try {
                calls.add(new PatchCall(attemptValues.get(i),
                        objectMapper.readTree(patchValues.get(i)), firstAtValues.get(i)));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }
        return calls;
    }

    private PatchCall singlePatch(String runId, String userId) {
        List<PatchCall> patches = allPatches(runId, userId);
        assertThat(patches).hasSize(1);
        return patches.get(0);
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}

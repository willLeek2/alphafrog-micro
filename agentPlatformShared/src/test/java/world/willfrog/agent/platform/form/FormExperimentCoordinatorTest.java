package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * {@link FormExperimentCoordinator} 的行为测试：mock Racing 客户端与运行 Mapper，
 * 覆盖创建参数校验、实验编号解析、普通路径、离线指定候选路径、调试覆盖路径与提前写入。
 */
class FormExperimentCoordinatorTest {

    private static final String RUN_ID = "run-1";
    private static final String USER_ID = "user-1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String LEGACY_JSON = FormArchitecture.legacy().toJson();
    private static final String ORDINARY_SOURCE_JSON = FormExperimentCoordinator.ordinaryDefaultSourceJson();
    private static final String BINDING_JSON = "{\"root\":{\"rootId\":\"r1\"}}";
    private static final String DEFAULT_EXT =
            "{\"experiment_context\":{\"root\":{\"rootId\":\"r1\"}},\"context_json\":\"{}\"}";

    private static final String SKILL_DIRECT_JSON =
            "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"direct\",\"promptBusinessName\":\"alphafrog.agent.skill\"}";
    private static final String SKILL_PLANNED_JSON =
            "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent.skill.planned\"}";
    private static final String INVALID_SKILL_DEFAULT_JSON =
            "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"direct\",\"promptBusinessName\":\"alphafrog.agent\"}";
    private static final String INVALID_LEGACY_DIRECT_JSON =
            "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":\"direct\",\"promptBusinessName\":\"alphafrog.agent\"}";

    private static final String PINNED_CONTEXT_JSON =
            "{\"architectureExperimentId\":\"exp-pin\",\"pinnedCandidateId\":\"cand-p\"}";

    private static final String ALL_SKILL_EXCLUSIVE_TOOLS_JSON =
            "[\"listFiles\",\"readFile\",\"writeFile\",\"editFile\",\"deleteFile\",\"grepFiles\",\"queryBusinessData\"]";
    private static final String SKILL_DIRECT_TOOLS_JSON =
            "[\"executePython\",\"searchWeb\",\"listFiles\",\"readFile\",\"editFile\",\"deleteFile\",\"grepFiles\",\"queryBusinessData\"]";
    private static final String SKILL_PLANNED_TOOLS_JSON =
            "[\"executePython\",\"listFiles\",\"readFile\",\"writeFile\",\"editFile\",\"deleteFile\",\"grepFiles\",\"queryBusinessData\"]";
    private static final String PINNED_SKILL_TOOLS_JSON =
            "[\"executePython\",\"listFiles\",\"readFile\",\"writeFile\",\"editFile\",\"deleteFile\",\"grepFiles\",\"queryBusinessData\"]";

    private AgentRunMapper runMapper;
    private AgentExperimentClient experimentClient;
    private AgentLlmLocalConfigLoader configLoader;
    private FormExperimentCoordinator coordinator;

    @BeforeEach
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        experimentClient = newExperimentClient();
        configLoader = mock(AgentLlmLocalConfigLoader.class);
        when(configLoader.current()).thenReturn(Optional.empty());
        coordinator = newCoordinator(runMapper, experimentClient, configLoader);
    }

    // ------------------------------------------------------------------
    // validateCreateParams
    // ------------------------------------------------------------------

    @Test
    void validateCreateParamsAcceptsOverrideAlone() {
        String camelContext = "{\"architectureOverride\":" + SKILL_DIRECT_JSON + "}";
        String snakeContext = "{\"architecture_override\":" + SKILL_DIRECT_JSON + "}";
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams(camelContext, JSON))
                .doesNotThrowAnyException();
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams(snakeContext, JSON))
                .doesNotThrowAnyException();
    }

    @Test
    void validateCreateParamsAcceptsExperimentIdWithPinnedCandidateId() {
        String camelContext = "{\"architectureExperimentId\":\"exp-1\",\"pinnedCandidateId\":\"cand-1\"}";
        String snakeContext = "{\"architecture_experiment_id\":\"exp-1\",\"pinned_candidate_id\":\"cand-1\"}";
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams(camelContext, JSON))
                .doesNotThrowAnyException();
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams(snakeContext, JSON))
                .doesNotThrowAnyException();
    }

    @Test
    void validateCreateParamsAcceptsNoDebugParams() {
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams(null, JSON))
                .doesNotThrowAnyException();
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams("", JSON))
                .doesNotThrowAnyException();
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams("{}", JSON))
                .doesNotThrowAnyException();
        assertThatCode(() -> FormExperimentCoordinator.validateCreateParams("{\"other\":\"value\"}", JSON))
                .doesNotThrowAnyException();
    }

    @Test
    void validateCreateParamsRejectsOverrideMixedWithExperimentIdOrPinned() {
        List<String> contexts = List.of(
                "{\"architectureOverride\":" + SKILL_DIRECT_JSON + ",\"architectureExperimentId\":\"exp-1\"}",
                "{\"architectureOverride\":" + SKILL_DIRECT_JSON + ",\"pinnedCandidateId\":\"cand-1\"}",
                "{\"architectureOverride\":" + SKILL_DIRECT_JSON
                        + ",\"architectureExperimentId\":\"exp-1\",\"pinnedCandidateId\":\"cand-1\"}");
        for (String context : contexts) {
            assertThatThrownBy(() -> FormExperimentCoordinator.validateCreateParams(context, JSON))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("架构调试参数组合无效")
                    .hasMessageContaining("architectureOverride");
        }
    }

    @Test
    void validateCreateParamsRejectsExperimentIdAloneAndPinnedAlone() {
        assertThatThrownBy(() -> FormExperimentCoordinator.validateCreateParams(
                "{\"architectureExperimentId\":\"exp-1\"}", JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("离线指定候选需要同时提供 architectureExperimentId 与 pinnedCandidateId");
        assertThatThrownBy(() -> FormExperimentCoordinator.validateCreateParams(
                "{\"pinnedCandidateId\":\"cand-1\"}", JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("离线指定候选需要同时提供 architectureExperimentId 与 pinnedCandidateId");
    }

    @Test
    void validateCreateParamsRejectsInvalidOverrideValue() {
        List<String> invalidContexts = List.of(
                "{\"architectureOverride\":" + INVALID_SKILL_DEFAULT_JSON + "}",
                "{\"architectureOverride\":" + INVALID_LEGACY_DIRECT_JSON + "}",
                "{\"architectureOverride\":\"not-json\"}");
        for (String context : invalidContexts) {
            assertThatThrownBy(() -> FormExperimentCoordinator.validateCreateParams(context, JSON))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("架构调试覆盖取值非法：");
        }
    }

    @Test
    void validateCreateParamsRejectsNonStringDebugParameter() {
        assertThatThrownBy(() -> FormExperimentCoordinator.validateCreateParams(
                "{\"architectureExperimentId\":123,\"pinnedCandidateId\":\"cand-1\"}", JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("架构调试参数 architectureExperimentId 必须是字符串");
        assertThatThrownBy(() -> FormExperimentCoordinator.validateCreateParams(
                "{\"architectureExperimentId\":\"exp-1\",\"pinnedCandidateId\":123}", JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("架构调试参数 pinnedCandidateId 必须是字符串");
    }

    // ------------------------------------------------------------------
    // resolveArchitectureExperimentId
    // ------------------------------------------------------------------

    @Test
    void resolveArchitectureExperimentIdHotConfigWinsOverFallbackAndIsTrimmed() {
        coordinator.setArchitectureExperimentIdFallback("exp-fallback");
        hotExperimentId("  exp-hot  ");
        assertThat(coordinator.resolveArchitectureExperimentId()).isEqualTo("exp-hot");
    }

    @Test
    void resolveArchitectureExperimentIdHotConfigBlankIsEmptyEvenWithFallback() {
        coordinator.setArchitectureExperimentIdFallback("exp-fallback");
        hotExperimentId("   ");
        assertThat(coordinator.resolveArchitectureExperimentId()).isEqualTo("");
    }

    @Test
    void resolveArchitectureExperimentIdUsesFallbackWhenHotConfigMissingOrNull() {
        coordinator.setArchitectureExperimentIdFallback("  exp-fallback  ");
        assertThat(coordinator.resolveArchitectureExperimentId()).isEqualTo("exp-fallback");

        AgentLlmProperties propertiesWithoutExperiment = new AgentLlmProperties();
        propertiesWithoutExperiment.setArchitectureExperimentId(null);
        when(configLoader.current()).thenReturn(Optional.of(propertiesWithoutExperiment));
        assertThat(coordinator.resolveArchitectureExperimentId()).isEqualTo("exp-fallback");

        coordinator.setArchitectureExperimentIdFallback("");
        assertThat(coordinator.resolveArchitectureExperimentId()).isEqualTo("");

        coordinator.setArchitectureExperimentIdFallback(null);
        when(configLoader.current()).thenReturn(Optional.empty());
        assertThat(coordinator.resolveArchitectureExperimentId()).isEqualTo("");
    }

    // ------------------------------------------------------------------
    // 普通路径（分支 c）
    // ------------------------------------------------------------------

    @Test
    void freezeFormWithoutHotExperimentIdFreezesHotDefaultWithoutCallingRacing() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("");

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.schemaVersion).isEqualTo(FormExperimentRecord.SCHEMA_VERSION);
        assertThat(record.experimentId).isEmpty();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_HOT_DEFAULT);
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.toolProfileId).isEqualTo(FormArchitecture.legacy().toolProfileId());
        assertThat(record.fallback).isFalse();
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_NO_EXPERIMENT);
        assertThat(record.usageAttemptId).isEmpty();
        assertThat(record.usageCallId).isEmpty();
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).isEmpty();
        verifyNoInteractions(experimentClient);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormOrdinaryExperimentWithAssignmentFreezesSkillArchitectureAndPendingUsage() {
        stubRun(runMapper, extWithContextJson("{}", Map.of(
                "allowed_tools", List.of("executePython", "searchWeb", "getStockInfo"),
                "denied_tools", List.of("writeFile"))));
        hotExperimentId("exp-1");
        EvaluationValue value = evaluation(SKILL_DIRECT_JSON, "asg-1", ValueSourceKind.EXPERIMENT, "cand-b", 3L);
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON)).thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-1");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EXPERIMENT);
        assertThat(record.assignmentId).isEqualTo("asg-1");
        assertThat(record.candidateId).isEqualTo("cand-b");
        assertThat(record.configurationVersion).isEqualTo(3L);
        assertThat(record.valueJson).isEqualTo(SKILL_DIRECT_JSON);
        assertThat(record.pinnedCandidateId).isEmpty();
        assertThat(record.fallback).isFalse();
        assertThat(record.fallbackReason).isEmpty();
        assertThat(record.evaluationUnconfirmed).isFalse();
        assertThat(record.applied).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        assertThat(record.appliedJson).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill").toJson());
        assertThat(record.toolProfileId).isEqualTo("SKILL_ON_DEMAND:direct:alphafrog.agent.skill");
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(record.skippedReason).isEmpty();
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-1"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-1");
        assertThat(record.usageFirstAttemptAt).isEmpty();
        assertThat(outcome.promptBusinessNameParam()).isEqualTo("alphafrog.agent.skill");
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isEqualTo(SKILL_DIRECT_TOOLS_JSON);
        assertThat(outcome.pendingEvents()).isEmpty();
        verify(experimentClient).evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormOrdinaryExperimentSkillPlannedWithEmptyCapabilitySnapshotKeepsOnlyWorkspaceTools() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        EvaluationValue value = evaluation(SKILL_PLANNED_JSON, "asg-2", ValueSourceKind.EXPERIMENT, "cand-planned", 5L);
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON)).thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormArchitecture expected = new FormArchitecture(
                "SKILL_ON_DEMAND", "planned", "alphafrog.agent.skill.planned");
        assertThat(outcome.formExperiment().applied).isEqualTo(expected);
        assertThat(outcome.formExperiment().toolProfileId)
                .isEqualTo("SKILL_ON_DEMAND:planned:alphafrog.agent.skill.planned");
        assertThat(outcome.formExperiment().usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(outcome.promptBusinessNameParam()).isEqualTo("alphafrog.agent.skill.planned");
        assertThat(outcome.allowedToolsJson()).isEqualTo(ALL_SKILL_EXCLUSIVE_TOOLS_JSON);
        assertThat(outcome.pendingEvents()).isEmpty();
    }

    @Test
    void freezeFormOrdinaryDefaultWithAssignmentKeepsUsagePending() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        EvaluationValue value = evaluation(LEGACY_JSON, "asg-od", ValueSourceKind.ORDINARY_DEFAULT, null, 2L);
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON)).thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_ORDINARY_DEFAULT);
        assertThat(record.assignmentId).isEqualTo("asg-od");
        assertThat(record.candidateId).isEmpty();
        assertThat(record.configurationVersion).isEqualTo(2L);
        assertThat(record.valueJson).isEqualTo(LEGACY_JSON);
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.fallback).isFalse();
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(record.skippedReason).isEmpty();
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-1"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-1");
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.pendingEvents()).isEmpty();
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormOrdinaryDefaultWithoutAssignmentMarksUsageSkippedNoAssignment() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        EvaluationValue value = evaluation(LEGACY_JSON, "", ValueSourceKind.ORDINARY_DEFAULT, null, 2L);
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON)).thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_ORDINARY_DEFAULT);
        assertThat(record.assignmentId).isEmpty();
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT);
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-1"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-1");
        assertThat(outcome.pendingEvents()).isEmpty();
    }

    @Test
    void freezeFormEndedFixedWithoutAssignmentMarksUsageSkippedNoAssignment() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        EvaluationValue value = evaluation(SKILL_PLANNED_JSON, "", ValueSourceKind.ENDED_FIXED, null, 90L);
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON)).thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_ENDED_FIXED);
        assertThat(record.assignmentId).isEmpty();
        assertThat(record.candidateId).isEmpty();
        assertThat(record.configurationVersion).isEqualTo(90L);
        assertThat(record.applied).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "planned", "alphafrog.agent.skill.planned"));
        assertThat(record.toolProfileId).isEqualTo("SKILL_ON_DEMAND:planned:alphafrog.agent.skill.planned");
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT);
        assertThat(outcome.promptBusinessNameParam()).isEqualTo("alphafrog.agent.skill.planned");
        assertThat(outcome.allowedToolsJson()).isEqualTo(ALL_SKILL_EXCLUSIVE_TOOLS_JSON);
        assertThat(outcome.pendingEvents()).isEmpty();
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormOrdinaryInvalidCandidateValueFallsBackAndEmitsFallbackEvent() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        EvaluationValue value = evaluation(
                INVALID_SKILL_DEFAULT_JSON, "asg-bad", ValueSourceKind.EXPERIMENT, "cand-x", 4L);
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON)).thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-1");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EXPERIMENT);
        assertThat(record.assignmentId).isEqualTo("asg-bad");
        assertThat(record.candidateId).isEqualTo("cand-x");
        assertThat(record.configurationVersion).isEqualTo(4L);
        assertThat(record.valueJson).isEqualTo(INVALID_SKILL_DEFAULT_JSON);
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.toolProfileId).isEqualTo(FormArchitecture.legacy().toolProfileId());
        assertThat(record.fallback).isTrue();
        assertThat(record.fallbackReason).isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE);
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(record.skippedReason).isEmpty();
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-1"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-1");
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).hasSize(1);
        PendingRunEvent event = outcome.pendingEvents().get(0);
        assertThat(event.eventType()).isEqualTo(FormExperimentCoordinator.EVENT_FORM_FALLBACK);
        assertThat(event.dedupeKey()).isEqualTo("form-create:" + RUN_ID + ":" + FormExperimentCoordinator.EVENT_FORM_FALLBACK);
        assertThat(event.payload())
                .containsEntry("run_id", RUN_ID)
                .containsEntry("experiment_id", "exp-1")
                .containsEntry("reason", FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE)
                .containsEntry("source_kind", FormExperimentRecord.SOURCE_EXPERIMENT)
                .containsEntry("assignment_id", "asg-bad")
                .containsEntry("candidate_id", "cand-x")
                .containsEntry("value_json", INVALID_SKILL_DEFAULT_JSON)
                .containsEntry("applied", LEGACY_JSON)
                .hasSize(8);
        verify(experimentClient, times(1)).evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormOrdinaryNonRetryableRacingFailureFallsBackAndEmitsEvaluateFailedEvent() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                .thenThrow(RacingCallException.failure("NOT_FOUND", "实验不存在或已经删除"));

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-1");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_HOT_DEFAULT);
        assertThat(record.assignmentId).isEmpty();
        assertThat(record.valueJson).isEmpty();
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.fallback).isTrue();
        assertThat(record.fallbackReason)
                .isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_EVALUATE_UNAVAILABLE);
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_EVALUATE_UNAVAILABLE);
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-1"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-1");
        assertThat(record.evaluationUnconfirmed).isFalse();
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).hasSize(1);
        PendingRunEvent event = outcome.pendingEvents().get(0);
        assertThat(event.eventType()).isEqualTo(FormExperimentCoordinator.EVENT_EVALUATE_FAILED);
        assertThat(event.dedupeKey())
                .isEqualTo("form-create:" + RUN_ID + ":" + FormExperimentCoordinator.EVENT_EVALUATE_FAILED);
        assertThat(event.payload())
                .containsEntry("run_id", RUN_ID)
                .containsEntry("experiment_id", "exp-1")
                .containsEntry("code", "NOT_FOUND")
                .containsEntry("message", "实验不存在或已经删除")
                .hasSize(4);
        verify(experimentClient, times(1)).evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * 方案 1.4 分支 c：PERSISTENCE_UNCONFIRMED / UNAVAILABLE 属于无结论失败，最多重试 3 次仍无法确认时，
     * 应与分支 b 一致冻结 EVALUATION_UNCONFIRMED（不是回退为 evaluate_unavailable）。
     */
    @Test
    void freezeFormOrdinaryRetryableRacingFailureRetriesThreeTimesThenUnconfirmed() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                .thenThrow(RacingCallException.failure("PERSISTENCE_UNCONFIRMED", "保存未确认"));

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-1");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EVALUATION_UNCONFIRMED);
        assertThat(record.pinnedCandidateId).isEmpty();
        assertThat(record.assignmentId).isEmpty();
        assertThat(record.evaluationUnconfirmed).isTrue();
        assertThat(record.fallback).isTrue();
        assertThat(record.fallbackReason).isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_UNCONFIRMED);
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_UNCONFIRMED);
        assertThat(record.usageFirstAttemptAt).isNotBlank();
        assertThat(OffsetDateTime.parse(record.usageFirstAttemptAt)).isNotNull();
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-1"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-1");
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).hasSize(1);
        PendingRunEvent event = outcome.pendingEvents().get(0);
        assertThat(event.eventType()).isEqualTo(FormExperimentCoordinator.EVENT_EVALUATE_UNCONFIRMED);
        assertThat(event.dedupeKey())
                .isEqualTo("form-create:" + RUN_ID + ":" + FormExperimentCoordinator.EVENT_EVALUATE_UNCONFIRMED);
        assertThat(event.payload())
                .containsEntry("run_id", RUN_ID)
                .containsEntry("experiment_id", "exp-1")
                .containsEntry("reason", FormExperimentCoordinator.FALLBACK_REASON_UNCONFIRMED)
                .containsEntry("pinned_candidate_id", "")
                .hasSize(4);
        verify(experimentClient, times(3)).evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormOrdinaryRetryableFailureRecoversOnThirdAttempt() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        EvaluationValue value = evaluation(SKILL_DIRECT_JSON, "asg-1", ValueSourceKind.EXPERIMENT, "cand-b", 3L);
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                .thenThrow(RacingCallException.failure("UNAVAILABLE", "实验平台暂不可用"))
                .thenThrow(RacingCallException.failure("PERSISTENCE_UNCONFIRMED", "保存未确认"))
                .thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.assignmentId).isEqualTo("asg-1");
        assertThat(record.applied).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        assertThat(record.fallback).isFalse();
        assertThat(record.evaluationUnconfirmed).isFalse();
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(outcome.pendingEvents()).isEmpty();
        verify(experimentClient, times(3)).evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON);
    }

    @Test
    void freezeFormOrdinaryTransportFailureRetriesThreeTimesThenUnconfirmed() {
        stubRun(runMapper, DEFAULT_EXT);
        hotExperimentId("exp-1");
        when(experimentClient.evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                .thenThrow(new IllegalStateException("rpc timeout"));

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EVALUATION_UNCONFIRMED);
        assertThat(record.evaluationUnconfirmed).isTrue();
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_UNCONFIRMED);
        assertThat(record.usageFirstAttemptAt).isNotBlank();
        assertThat(outcome.pendingEvents()).hasSize(1);
        assertThat(outcome.pendingEvents().get(0).eventType())
                .isEqualTo(FormExperimentCoordinator.EVENT_EVALUATE_UNCONFIRMED);
        verify(experimentClient, times(3)).evaluate(RUN_ID, "exp-1", LEGACY_JSON, ORDINARY_SOURCE_JSON);
    }

    // ------------------------------------------------------------------
    // 离线指定候选路径（分支 b）
    // ------------------------------------------------------------------

    @Test
    void freezeFormPinnedCandidateFreezesReturnedAssignmentWithPinnedCandidateId() {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON, Map.of(
                "allowed_tools", List.of("executePython"),
                "denied_tools", List.of())));
        hotExperimentId("exp-hot-ignored");
        EvaluationValue value = evaluation(SKILL_DIRECT_JSON, "asg-pin", ValueSourceKind.EXPERIMENT, "cand-p", 7L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-pin");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EXPERIMENT);
        assertThat(record.assignmentId).isEqualTo("asg-pin");
        assertThat(record.candidateId).isEqualTo("cand-p");
        assertThat(record.configurationVersion).isEqualTo(7L);
        assertThat(record.valueJson).isEqualTo(SKILL_DIRECT_JSON);
        assertThat(record.pinnedCandidateId).isEqualTo("cand-p");
        assertThat(record.fallback).isFalse();
        assertThat(record.applied).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        assertThat(record.toolProfileId).isEqualTo("SKILL_ON_DEMAND:direct:alphafrog.agent.skill");
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-pin"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-pin");
        assertThat(outcome.promptBusinessNameParam()).isEqualTo("alphafrog.agent.skill");
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isEqualTo(PINNED_SKILL_TOOLS_JSON);
        assertThat(outcome.pendingEvents()).isEmpty();
        verify(experimentClient).evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p");
        verify(experimentClient, never()).evaluate(anyString(), anyString(), anyString(), anyString());
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormPinnedRetryKeepsSamePinnedCandidateId() {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON));
        EvaluationValue value = evaluation(SKILL_DIRECT_JSON, "asg-pin", ValueSourceKind.EXPERIMENT, "cand-p", 7L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenThrow(RacingCallException.failure("PERSISTENCE_UNCONFIRMED", "保存未确认"))
                .thenThrow(RacingCallException.failure("UNAVAILABLE", "实验平台暂不可用"))
                .thenReturn(value);

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        assertThat(outcome.formExperiment().applied).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        assertThat(outcome.formExperiment().fallback).isFalse();
        assertThat(outcome.formExperiment().usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(outcome.pendingEvents()).isEmpty();
        ArgumentCaptor<String> pinnedCaptor = ArgumentCaptor.forClass(String.class);
        verify(experimentClient, times(3)).evaluate(
                eq(RUN_ID), eq("exp-pin"), eq(LEGACY_JSON), eq(ORDINARY_SOURCE_JSON), pinnedCaptor.capture());
        assertThat(pinnedCaptor.getAllValues()).containsExactly("cand-p", "cand-p", "cand-p");
        verify(experimentClient, never()).evaluate(anyString(), anyString(), anyString(), anyString());
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormPinnedInvalidValueRejectsAndWritesEarlyConfirm() throws Exception {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON));
        EvaluationValue value = evaluation(
                INVALID_SKILL_DEFAULT_JSON, "asg-bad", ValueSourceKind.EXPERIMENT, "cand-p", 8L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenReturn(value);
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(1);

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coordinator.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo(FormExperimentCoordinator.FORM_CANDIDATE_INVALID);
        assertThat(failure.getMessage()).isEqualTo(
                "指定候选方案值非法，创建被拒绝：SKILL_ON_DEMAND 不能使用默认业务标识 alphafrog.agent");
        assertThat(failure.hasReportableOutcome()).isTrue();
        FreezeOutcome outcome = failure.freezeOutcome();
        assertThat(outcome).isNotNull();
        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-pin");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EXPERIMENT);
        assertThat(record.assignmentId).isEqualTo("asg-bad");
        assertThat(record.candidateId).isEqualTo("cand-p");
        assertThat(record.configurationVersion).isEqualTo(8L);
        assertThat(record.valueJson).isEqualTo(INVALID_SKILL_DEFAULT_JSON);
        assertThat(record.pinnedCandidateId).isEqualTo("cand-p");
        assertThat(record.fallback).isTrue();
        assertThat(record.fallbackReason).isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_PINNED_INVALID);
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.toolProfileId).isEqualTo(FormArchitecture.legacy().toolProfileId());
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(record.skippedReason).isEmpty();
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-pin"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-pin");
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).isEmpty();

        ArgumentCaptor<String> formCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                formCaptor.capture(), isNull(), isNull(), isNull());
        Map<String, Object> written = JSON.readValue(
                formCaptor.getValue(), new TypeReference<Map<String, Object>>() { });
        assertThat(written)
                .containsEntry("schema_version", 1)
                .containsEntry("experiment_id", "exp-pin")
                .containsEntry("configuration_version", 8)
                .containsEntry("candidate_id", "cand-p")
                .containsEntry("assignment_id", "asg-bad")
                .containsEntry("source_kind", FormExperimentRecord.SOURCE_EXPERIMENT)
                .containsEntry("value_json", INVALID_SKILL_DEFAULT_JSON)
                .containsEntry("applied_json", LEGACY_JSON)
                .containsEntry("tool_profile_id", FormArchitecture.legacy().toolProfileId())
                .containsEntry("debug_override", false)
                .containsEntry("pinned_candidate_id", "cand-p")
                .containsEntry("fallback", true)
                .containsEntry("fallback_reason", FormExperimentCoordinator.FALLBACK_REASON_PINNED_INVALID)
                .containsEntry("evaluation_unconfirmed", false)
                .containsEntry("usage_status", FormExperimentRecord.USAGE_PENDING)
                .containsEntry("usage_attempt_id", expectedUsageAttemptId("exp-pin"))
                .containsEntry("usage_call_id", "form-usage:" + RUN_ID + ":exp-pin")
                .containsEntry("skipped_reason", "");
    }

    @Test
    void freezeFormPinnedInvalidValueWithoutExperimentContextSkipsEarlyConfirmButCarriesOutcome() {
        stubRun(runMapper, extWithoutExperimentContext(PINNED_CONTEXT_JSON));
        EvaluationValue value = evaluation(
                INVALID_SKILL_DEFAULT_JSON, "asg-bad", ValueSourceKind.EXPERIMENT, "cand-p", 8L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenReturn(value);

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coordinator.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo(FormExperimentCoordinator.FORM_CANDIDATE_INVALID);
        assertThat(failure.hasReportableOutcome()).isTrue();
        FreezeOutcome outcome = failure.freezeOutcome();
        assertThat(outcome.formExperiment().fallback).isTrue();
        assertThat(outcome.formExperiment().fallbackReason)
                .isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_PINNED_INVALID);
        assertThat(outcome.formExperiment().applied).isEqualTo(FormArchitecture.legacy());
        assertThat(outcome.formExperiment().pinnedCandidateId).isEqualTo("cand-p");
        assertThat(outcome.formExperiment().usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(outcome.pendingEvents()).isEmpty();
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormPinnedInvalidValueWithoutAssignmentMarksUsageSkippedNoAssignment() {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON));
        EvaluationValue value = evaluation(
                INVALID_SKILL_DEFAULT_JSON, "", ValueSourceKind.EXPERIMENT, "cand-p", 8L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenReturn(value);
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(1);

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coordinator.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo(FormExperimentCoordinator.FORM_CANDIDATE_INVALID);
        FreezeOutcome outcome = failure.freezeOutcome();
        assertThat(outcome).isNotNull();
        assertThat(outcome.formExperiment().assignmentId).isEmpty();
        assertThat(outcome.formExperiment().usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(outcome.formExperiment().skippedReason)
                .isEqualTo(FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT);
        assertThat(outcome.formExperiment().usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-pin"));
        verify(runMapper).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull());
    }

    @Test
    void freezeFormPinnedRejectionPropagatesRacingCodeWithoutOutcomeOrEarlyConfirm() {
        for (String code : List.of(
                "PINNED_CANDIDATE_NOT_ALLOWED",
                "PINNED_CANDIDATE_NOT_ELIGIBLE",
                "INVALID_ARGUMENT",
                "NOT_FOUND")) {
            assertPinnedRejection(code, "Racing拒绝-" + code, "Racing拒绝-" + code);
        }
    }

    @Test
    void freezeFormPinnedRejectionUsesChineseFallbackMessageWhenRacingMessageBlank() {
        assertPinnedRejection("PINNED_CANDIDATE_NOT_ALLOWED", "",
                "当前调用身份未获准指定候选方案");
        assertPinnedRejection("PINNED_CANDIDATE_NOT_ELIGIBLE", "   ",
                "当前环境不允许写入新分配");
        assertPinnedRejection("NOT_FOUND", "",
                "实验不存在或已经删除，不能建立新分配");
        assertPinnedRejection("INVALID_ARGUMENT", "",
                "指定的候选方案不存在或候选值为空");
        assertPinnedRejection("FORBIDDEN", "",
                "指定候选方案被实验平台拒绝：FORBIDDEN");
    }

    @Test
    void freezeFormPinnedConflictReadsBackExistingAssignmentAndRejectsWithOutcome() throws Exception {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON));
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenThrow(RacingCallException.failure("CONFLICT", "该运行已存在其他分配"));
        EvaluationValue readback = evaluation(
                SKILL_DIRECT_JSON, "asg-existing", ValueSourceKind.EXPERIMENT, "cand-other", 11L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                .thenReturn(readback);
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(1);

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coordinator.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo(FormExperimentCoordinator.PINNED_CANDIDATE_CONFLICT);
        assertThat(failure.getMessage()).isEqualTo("该运行已分配到其他候选方案，与指定的候选冲突");
        assertThat(failure.hasReportableOutcome()).isTrue();
        FreezeOutcome outcome = failure.freezeOutcome();
        assertThat(outcome).isNotNull();
        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-pin");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EXPERIMENT);
        assertThat(record.assignmentId).isEqualTo("asg-existing");
        assertThat(record.candidateId).isEqualTo("cand-other");
        assertThat(record.configurationVersion).isEqualTo(11L);
        assertThat(record.valueJson).isEqualTo(SKILL_DIRECT_JSON);
        assertThat(record.pinnedCandidateId).isEqualTo("cand-p");
        assertThat(record.fallback).isTrue();
        assertThat(record.fallbackReason).isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_PINNED_CONFLICT);
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.toolProfileId).isEqualTo(FormArchitecture.legacy().toolProfileId());
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-pin"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-pin");
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).isEmpty();

        verify(experimentClient, times(1))
                .evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p");
        verify(experimentClient, times(1))
                .evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON);
        ArgumentCaptor<String> formCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                formCaptor.capture(), isNull(), isNull(), isNull());
        Map<String, Object> written = JSON.readValue(
                formCaptor.getValue(), new TypeReference<Map<String, Object>>() { });
        assertThat(written)
                .containsEntry("experiment_id", "exp-pin")
                .containsEntry("source_kind", FormExperimentRecord.SOURCE_EXPERIMENT)
                .containsEntry("assignment_id", "asg-existing")
                .containsEntry("candidate_id", "cand-other")
                .containsEntry("configuration_version", 11)
                .containsEntry("value_json", SKILL_DIRECT_JSON)
                .containsEntry("pinned_candidate_id", "cand-p")
                .containsEntry("fallback", true)
                .containsEntry("fallback_reason", FormExperimentCoordinator.FALLBACK_REASON_PINNED_CONFLICT)
                .containsEntry("applied_json", LEGACY_JSON)
                .containsEntry("usage_status", FormExperimentRecord.USAGE_PENDING);
    }

    @Test
    void freezeFormPinnedConflictReadbackOrdinaryDefaultKeepsSourceKind() {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON));
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenThrow(RacingCallException.failure("CONFLICT", "该运行已存在其他分配"));
        EvaluationValue readback = evaluation(
                LEGACY_JSON, "asg-od", ValueSourceKind.ORDINARY_DEFAULT, null, 4L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                .thenReturn(readback);
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(1);

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coordinator.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo(FormExperimentCoordinator.PINNED_CANDIDATE_CONFLICT);
        FreezeOutcome outcome = failure.freezeOutcome();
        assertThat(outcome).isNotNull();
        assertThat(outcome.formExperiment().sourceKind)
                .isEqualTo(FormExperimentRecord.SOURCE_ORDINARY_DEFAULT);
        assertThat(outcome.formExperiment().assignmentId).isEqualTo("asg-od");
        assertThat(outcome.formExperiment().candidateId).isEmpty();
        assertThat(outcome.formExperiment().configurationVersion).isEqualTo(4L);
        assertThat(outcome.formExperiment().valueJson).isEqualTo(LEGACY_JSON);
        assertThat(outcome.formExperiment().fallback).isTrue();
        assertThat(outcome.formExperiment().fallbackReason)
                .isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_PINNED_CONFLICT);
        assertThat(outcome.formExperiment().usageStatus).isEqualTo(FormExperimentRecord.USAGE_PENDING);
    }

    @Test
    void freezeFormPinnedConflictReadbackFailureRejectsWithoutOutcome() {
        List<RuntimeException> readFailures = List.of(
                RacingCallException.failure("UNAVAILABLE", "读回暂不可用"),
                new IllegalStateException("read timeout"));
        for (RuntimeException readFailure : readFailures) {
            AgentRunMapper mapper = mock(AgentRunMapper.class);
            AgentExperimentClient client = newExperimentClient();
            FormExperimentCoordinator coord = newCoordinator(
                    mapper, client, mock(AgentLlmLocalConfigLoader.class));
            stubRun(mapper, extWithContextJson(PINNED_CONTEXT_JSON));
            when(client.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                    .thenThrow(RacingCallException.failure("CONFLICT", "该运行已存在其他分配"));
            when(client.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                    .thenThrow(readFailure);

            FormExperimentException failure = assertThrows(FormExperimentException.class,
                    () -> coord.freezeForm(RUN_ID, USER_ID));

            assertThat(failure.code()).isEqualTo(FormExperimentCoordinator.PINNED_CANDIDATE_CONFLICT);
            assertThat(failure.getMessage()).isEqualTo("该运行已分配到其他候选方案，与指定的候选冲突");
            assertThat(failure.freezeOutcome()).isNull();
            assertThat(failure.hasReportableOutcome()).isFalse();
            verify(client, times(1))
                    .evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p");
            verify(client, times(1))
                    .evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON);
            verify(mapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
        }
    }

    @Test
    void freezeFormPinnedRetryableThenConflictReadsBackExistingAssignment() {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON));
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenThrow(RacingCallException.failure("PERSISTENCE_UNCONFIRMED", "保存未确认"))
                .thenThrow(RacingCallException.failure("CONFLICT", "该运行已存在其他分配"));
        EvaluationValue readback = evaluation(
                LEGACY_JSON, "asg-existing", ValueSourceKind.EXPERIMENT, "cand-other", 11L);
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON))
                .thenReturn(readback);
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(1);

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coordinator.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo(FormExperimentCoordinator.PINNED_CANDIDATE_CONFLICT);
        assertThat(failure.freezeOutcome()).isNotNull();
        assertThat(failure.freezeOutcome().formExperiment().assignmentId).isEqualTo("asg-existing");
        assertThat(failure.freezeOutcome().formExperiment().fallbackReason)
                .isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_PINNED_CONFLICT);
        verify(experimentClient, times(2))
                .evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p");
        verify(experimentClient, times(1))
                .evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON);
        verify(runMapper).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull());
    }

    @Test
    void freezeFormPinnedUnconfirmedRetainsPinnedCandidateIdAndSetsFirstAttemptAt() {
        stubRun(runMapper, extWithContextJson(PINNED_CONTEXT_JSON));
        when(experimentClient.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenThrow(RacingCallException.failure("PERSISTENCE_UNCONFIRMED", "保存未确认"));

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.experimentId).isEqualTo("exp-pin");
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_EVALUATION_UNCONFIRMED);
        assertThat(record.pinnedCandidateId).isEqualTo("cand-p");
        assertThat(record.evaluationUnconfirmed).isTrue();
        assertThat(record.fallback).isTrue();
        assertThat(record.fallbackReason).isEqualTo(FormExperimentCoordinator.FALLBACK_REASON_UNCONFIRMED);
        assertThat(record.assignmentId).isEmpty();
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.toolProfileId).isEqualTo(FormArchitecture.legacy().toolProfileId());
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_UNCONFIRMED);
        assertThat(record.usageFirstAttemptAt).isNotBlank();
        assertThat(OffsetDateTime.parse(record.usageFirstAttemptAt)).isNotNull();
        assertThat(record.usageAttemptId).isEqualTo(expectedUsageAttemptId("exp-pin"));
        assertThat(record.usageCallId).isEqualTo("form-usage:" + RUN_ID + ":exp-pin");
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.debugOverrideJsonParam()).isNull();
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).hasSize(1);
        PendingRunEvent event = outcome.pendingEvents().get(0);
        assertThat(event.eventType()).isEqualTo(FormExperimentCoordinator.EVENT_EVALUATE_UNCONFIRMED);
        assertThat(event.dedupeKey())
                .isEqualTo("form-create:" + RUN_ID + ":" + FormExperimentCoordinator.EVENT_EVALUATE_UNCONFIRMED);
        assertThat(event.payload())
                .containsEntry("run_id", RUN_ID)
                .containsEntry("experiment_id", "exp-pin")
                .containsEntry("reason", FormExperimentCoordinator.FALLBACK_REASON_UNCONFIRMED)
                .containsEntry("pinned_candidate_id", "cand-p")
                .hasSize(4);
        ArgumentCaptor<String> pinnedCaptor = ArgumentCaptor.forClass(String.class);
        verify(experimentClient, times(3)).evaluate(
                eq(RUN_ID), eq("exp-pin"), eq(LEGACY_JSON), eq(ORDINARY_SOURCE_JSON), pinnedCaptor.capture());
        assertThat(pinnedCaptor.getAllValues()).containsExactly("cand-p", "cand-p", "cand-p");
        verify(experimentClient, never()).evaluate(anyString(), anyString(), anyString(), anyString());
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // 管理员本地调试覆盖路径（分支 a）
    // ------------------------------------------------------------------

    @Test
    void freezeFormDebugOverrideFreezesSkillArchitectureWithoutCallingRacing() {
        String contextJson = "{\"architectureOverride\":" + SKILL_PLANNED_JSON + "}";
        stubRun(runMapper, extWithContextJson(contextJson, Map.of(
                "allowed_tools", List.of("executePython", "searchWeb"),
                "denied_tools", List.of("searchWeb"))));
        hotExperimentId("exp-hot-ignored");

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_DEBUG_OVERRIDE);
        assertThat(record.debugOverride).isTrue();
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_DEBUG_OVERRIDE);
        assertThat(record.experimentId).isEmpty();
        assertThat(record.assignmentId).isEmpty();
        assertThat(record.valueJson).isEmpty();
        assertThat(record.fallback).isFalse();
        assertThat(record.evaluationUnconfirmed).isFalse();
        assertThat(record.applied).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "planned", "alphafrog.agent.skill.planned"));
        assertThat(record.appliedJson).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "planned", "alphafrog.agent.skill.planned").toJson());
        assertThat(record.toolProfileId).isEqualTo("SKILL_ON_DEMAND:planned:alphafrog.agent.skill.planned");
        assertThat(record.usageAttemptId).isEmpty();
        assertThat(record.usageCallId).isEmpty();
        assertThat(outcome.promptBusinessNameParam()).isEqualTo("alphafrog.agent.skill.planned");
        assertThat(outcome.debugOverrideJsonParam()).isEqualTo("\"true\"");
        assertThat(outcome.allowedToolsJson()).isEqualTo(SKILL_PLANNED_TOOLS_JSON);
        assertThat(outcome.pendingEvents()).isEmpty();
        verifyNoInteractions(experimentClient);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormDebugOverrideAcceptsOverrideGivenAsJsonText() {
        String contextJson;
        try {
            contextJson = JSON.writeValueAsString(Map.of("architectureOverride", SKILL_DIRECT_JSON));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        stubRun(runMapper, extWithContextJson(contextJson));

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_DEBUG_OVERRIDE);
        assertThat(record.debugOverride).isTrue();
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_DEBUG_OVERRIDE);
        assertThat(record.applied).isEqualTo(
                new FormArchitecture("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        assertThat(outcome.promptBusinessNameParam()).isEqualTo("alphafrog.agent.skill");
        assertThat(outcome.debugOverrideJsonParam()).isEqualTo("\"true\"");
        assertThat(outcome.allowedToolsJson()).isEqualTo(ALL_SKILL_EXCLUSIVE_TOOLS_JSON);
        assertThat(outcome.pendingEvents()).isEmpty();
        verifyNoInteractions(experimentClient);
    }

    @Test
    void freezeFormDebugOverrideLegacyArchitectureKeepsOptionalParamsNull() {
        String contextJson = "{\"architectureOverride\":" + LEGACY_JSON + "}";
        stubRun(runMapper, extWithContextJson(contextJson));

        FreezeOutcome outcome = coordinator.freezeForm(RUN_ID, USER_ID);

        FormExperimentRecord record = outcome.formExperiment();
        assertThat(record.sourceKind).isEqualTo(FormExperimentRecord.SOURCE_DEBUG_OVERRIDE);
        assertThat(record.debugOverride).isTrue();
        assertThat(record.usageStatus).isEqualTo(FormExperimentRecord.USAGE_SKIPPED);
        assertThat(record.skippedReason).isEqualTo(FormExperimentCoordinator.SKIPPED_DEBUG_OVERRIDE);
        assertThat(record.applied).isEqualTo(FormArchitecture.legacy());
        assertThat(record.appliedJson).isEqualTo(LEGACY_JSON);
        assertThat(record.toolProfileId).isEqualTo(FormArchitecture.legacy().toolProfileId());
        assertThat(outcome.promptBusinessNameParam()).isNull();
        assertThat(outcome.debugOverrideJsonParam()).isEqualTo("\"true\"");
        assertThat(outcome.allowedToolsJson()).isNull();
        assertThat(outcome.pendingEvents()).isEmpty();
        verifyNoInteractions(experimentClient);
    }

    @Test
    void freezeFormDebugOverrideInvalidValueThrowsInvalidArgument() {
        List<String> invalidContexts = List.of(
                "{\"architectureOverride\":" + INVALID_SKILL_DEFAULT_JSON + "}",
                "{\"architectureOverride\":" + INVALID_LEGACY_DIRECT_JSON + "}",
                "{\"architectureOverride\":\"not-json\"}");
        for (String contextJson : invalidContexts) {
            AgentRunMapper mapper = mock(AgentRunMapper.class);
            AgentExperimentClient client = newExperimentClient();
            FormExperimentCoordinator coord = newCoordinator(
                    mapper, client, mock(AgentLlmLocalConfigLoader.class));
            stubRun(mapper, extWithContextJson(contextJson));

            FormExperimentException failure = assertThrows(FormExperimentException.class,
                    () -> coord.freezeForm(RUN_ID, USER_ID));

            assertThat(failure.code()).isEqualTo("INVALID_ARGUMENT");
            assertThat(failure.getMessage()).startsWith("架构调试覆盖取值非法：");
            assertThat(failure.freezeOutcome()).isNull();
            verifyNoInteractions(client);
            verify(mapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
        }
    }

    // ------------------------------------------------------------------
    // 通用失败与 context_json 参数类型错误
    // ------------------------------------------------------------------

    @Test
    void freezeFormRunNotFoundThrowsRunNotFound() {
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(null);

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coordinator.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo("RUN_NOT_FOUND");
        assertThat(failure.getMessage()).isEqualTo("运行不存在，无法冻结形态");
        assertThat(failure.freezeOutcome()).isNull();
        verifyNoInteractions(experimentClient);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormInvalidExtJsonThrowsInvalidArgument() {
        for (String invalidExt : Arrays.asList("{not-json", "", "[]", null)) {
            stubRun(runMapper, invalidExt);

            FormExperimentException failure = assertThrows(FormExperimentException.class,
                    () -> coordinator.freezeForm(RUN_ID, USER_ID));

            assertThat(failure.code()).isEqualTo("INVALID_ARGUMENT");
            assertThat(failure.getMessage()).isEqualTo("根运行扩展信息无法读取");
            assertThat(failure.freezeOutcome()).isNull();
        }
        verifyNoInteractions(experimentClient);
        verify(runMapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezeFormRejectsNonStringDebugParameterInContextJson() {
        List<String> contexts = List.of(
                "{\"architectureExperimentId\":123,\"pinnedCandidateId\":\"cand-p\"}",
                "{\"architectureExperimentId\":\"exp-pin\",\"pinnedCandidateId\":true}");
        for (String contextJson : contexts) {
            AgentRunMapper mapper = mock(AgentRunMapper.class);
            AgentExperimentClient client = newExperimentClient();
            FormExperimentCoordinator coord = newCoordinator(
                    mapper, client, mock(AgentLlmLocalConfigLoader.class));
            stubRun(mapper, extWithContextJson(contextJson));

            FormExperimentException failure = assertThrows(FormExperimentException.class,
                    () -> coord.freezeForm(RUN_ID, USER_ID));

            assertThat(failure.code()).isEqualTo("INVALID_ARGUMENT");
            assertThat(failure.getMessage()).startsWith("架构调试参数 ");
            assertThat(failure.freezeOutcome()).isNull();
            verifyNoInteractions(client);
            verify(mapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
        }
    }

    // ------------------------------------------------------------------
    // confirmFormExperiment：早写与重试
    // ------------------------------------------------------------------

    @Test
    void confirmFormExperimentWritesBindingAndNormalizesBlankOptionalParams() throws Exception {
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(1);

        boolean written = coordinator.confirmFormExperiment(
                RUN_ID, USER_ID, BINDING_JSON, sampleOutcome());

        assertThat(written).isTrue();
        ArgumentCaptor<String> formCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                formCaptor.capture(), isNull(), isNull(), isNull());
        Map<String, Object> form = JSON.readValue(
                formCaptor.getValue(), new TypeReference<Map<String, Object>>() { });
        assertThat(form)
                .containsEntry("experiment_id", "exp-1")
                .containsEntry("assignment_id", "asg-1")
                .containsEntry("source_kind", FormExperimentRecord.SOURCE_EXPERIMENT)
                .containsEntry("usage_status", FormExperimentRecord.USAGE_PENDING)
                .containsEntry("applied_json", LEGACY_JSON);
    }

    @Test
    void confirmFormExperimentExtractsBindingFromExperimentContext() throws Exception {
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(1);
        JsonNode ext = JSON.readTree(DEFAULT_EXT);

        boolean written = coordinator.confirmFormExperiment(RUN_ID, USER_ID, ext, sampleOutcome());

        assertThat(written).isTrue();
        verify(runMapper).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull());
    }

    @Test
    void confirmFormExperimentRetriesOnceAfterZeroRowsAndSucceeds() {
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(0, 1);

        boolean written = coordinator.confirmFormExperiment(
                RUN_ID, USER_ID, BINDING_JSON, sampleOutcome());

        assertThat(written).isTrue();
        verify(runMapper, times(2)).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull());
    }

    @Test
    void confirmFormExperimentReturnsFalseAfterTwoZeroRowAttempts() {
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull())).thenReturn(0);

        boolean written = coordinator.confirmFormExperiment(
                RUN_ID, USER_ID, BINDING_JSON, sampleOutcome());

        assertThat(written).isFalse();
        verify(runMapper, times(2)).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull());
    }

    @Test
    void confirmFormExperimentRetriesOnceAfterExceptionAndSucceeds() {
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull()))
                .thenThrow(new IllegalStateException("db down"))
                .thenReturn(1);

        boolean written = coordinator.confirmFormExperiment(
                RUN_ID, USER_ID, BINDING_JSON, sampleOutcome());

        assertThat(written).isTrue();
        verify(runMapper, times(2)).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull());
    }

    @Test
    void confirmFormExperimentReturnsFalseAfterTwoExceptions() {
        when(runMapper.confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull()))
                .thenThrow(new IllegalStateException("db down"));

        boolean written = coordinator.confirmFormExperiment(
                RUN_ID, USER_ID, BINDING_JSON, sampleOutcome());

        assertThat(written).isFalse();
        verify(runMapper, times(2)).confirmFormExperiment(eq(RUN_ID), eq(USER_ID), eq(BINDING_JSON),
                anyString(), isNull(), isNull(), isNull());
    }

    @Test
    void confirmFormExperimentWithBlankBindingReturnsFalseWithoutMapperCall() {
        FreezeOutcome outcome = sampleOutcome();

        assertThat(coordinator.confirmFormExperiment(RUN_ID, USER_ID, (String) null, outcome)).isFalse();
        assertThat(coordinator.confirmFormExperiment(RUN_ID, USER_ID, "", outcome)).isFalse();
        assertThat(coordinator.confirmFormExperiment(RUN_ID, USER_ID, "   ", outcome)).isFalse();

        verifyNoInteractions(runMapper);
    }

    @Test
    void confirmFormExperimentWithoutExperimentContextReturnsFalseWithoutMapperCall() throws Exception {
        JsonNode ext = JSON.readTree("{\"context_json\":\"{}\"}");

        boolean written = coordinator.confirmFormExperiment(RUN_ID, USER_ID, ext, sampleOutcome());

        assertThat(written).isFalse();
        verifyNoInteractions(runMapper);
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static AgentExperimentClient newExperimentClient() {
        return mock(AgentExperimentClient.class, withSettings().mockMaker("mock-maker-inline"));
    }

    private static FormExperimentCoordinator newCoordinator(AgentRunMapper mapper,
                                                             AgentExperimentClient client,
                                                             AgentLlmLocalConfigLoader loader) {
        FormExperimentCoordinator created = new FormExperimentCoordinator(mapper, client, loader, JSON);
        created.setRetryBackoffMillis(0L);
        created.setArchitectureExperimentIdFallback("");
        return created;
    }

    private void hotExperimentId(String experimentId) {
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.setArchitectureExperimentId(experimentId);
        when(configLoader.current()).thenReturn(Optional.of(properties));
    }

    private static void stubRun(AgentRunMapper mapper, String extJson) {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setExt(extJson);
        when(mapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);
    }

    private static String extWithContextJson(String contextJson) {
        return extWithContextJson(contextJson, Map.of());
    }

    private static String extWithContextJson(String contextJson, Map<String, Object> extra) {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("experiment_context", Map.of("root", Map.of("rootId", "r1")));
        if (contextJson != null) {
            ext.put("context_json", contextJson);
        }
        if (extra != null) {
            ext.putAll(extra);
        }
        try {
            return JSON.writeValueAsString(ext);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String extWithoutExperimentContext(String contextJson) {
        try {
            return JSON.writeValueAsString(Map.of("context_json", contextJson));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static EvaluationValue evaluation(String valueJson, String assignmentId, ValueSourceKind kind,
                                              String candidateId, long configurationVersion) {
        ValueSource.Builder source = ValueSource.newBuilder()
                .setKind(kind)
                .setConfigurationScopeInstanceId("scope-1")
                .setConfigurationVersion(configurationVersion);
        if (candidateId != null) {
            source.setCandidateId(candidateId);
        }
        return EvaluationValue.newBuilder()
                .setValueJson(valueJson)
                .setAssignmentId(assignmentId)
                .setSource(source)
                .build();
    }

    private static String expectedUsageAttemptId(String experimentId) {
        return UUID.nameUUIDFromBytes(("alphafrog-form-usage:" + RUN_ID + ":" + experimentId)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static FreezeOutcome sampleOutcome() {
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = "exp-1";
        record.assignmentId = "asg-1";
        record.sourceKind = FormExperimentRecord.SOURCE_EXPERIMENT;
        record.usageStatus = FormExperimentRecord.USAGE_PENDING;
        record.applied = FormArchitecture.legacy();
        record.appliedJson = LEGACY_JSON;
        record.toolProfileId = FormArchitecture.legacy().toolProfileId();
        return new FreezeOutcome(record, "  ", "", "   ", List.of());
    }

    private static void assertPinnedRejection(String code, String racingMessage, String expectedMessage) {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentExperimentClient client = newExperimentClient();
        FormExperimentCoordinator coord = newCoordinator(
                mapper, client, mock(AgentLlmLocalConfigLoader.class));
        stubRun(mapper, extWithContextJson(PINNED_CONTEXT_JSON));
        when(client.evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p"))
                .thenThrow(RacingCallException.failure(code, racingMessage));

        FormExperimentException failure = assertThrows(FormExperimentException.class,
                () -> coord.freezeForm(RUN_ID, USER_ID));

        assertThat(failure.code()).isEqualTo(code);
        assertThat(failure.getMessage()).isEqualTo(expectedMessage);
        assertThat(failure.freezeOutcome()).isNull();
        assertThat(failure.hasReportableOutcome()).isFalse();
        verify(client, times(1))
                .evaluate(RUN_ID, "exp-pin", LEGACY_JSON, ORDINARY_SOURCE_JSON, "cand-p");
        verify(client, never()).evaluate(anyString(), anyString(), anyString(), anyString());
        verify(mapper, never()).confirmFormExperiment(any(), any(), any(), any(), any(), any(), any());
    }
}

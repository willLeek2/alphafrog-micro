package world.willfrog.alphafrogmicro.common.racing;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.racing.idl.EvaluateReply;
import world.willfrog.racing.idl.EvaluateRequest;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ExperimentResultPage;
import world.willfrog.racing.idl.ExperimentResultRow;
import world.willfrog.racing.idl.QueryExperimentResultReply;
import world.willfrog.racing.idl.QueryExperimentResultRequest;
import world.willfrog.racing.idl.RacingError;
import world.willfrog.racing.idl.RacingService;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.TargetIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RacingExperimentClientTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String ORDINARY_DEFAULT_JSON = "7";
    private static final String ORDINARY_DEFAULT_SOURCE_JSON = "{\"origin\":\"business\"}";

    @AfterEach
    void restoreLane() {
        LaneContext.clear();
    }

    @Test
    void evaluateAcceptsOrdinaryDefaultWithoutAssignmentId() {
        EvaluationValue value = evaluation(ValueSourceKind.ORDINARY_DEFAULT, "");
        RacingService service = mock(RacingService.class);
        when(service.evaluate(any())).thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        EvaluationValue actual = client(service).evaluate(context(), "exp-1",
                ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON);
        assertEquals("7", actual.getValueJson());
        assertEquals("", actual.getAssignmentId());
        assertEquals(ValueSourceKind.ORDINARY_DEFAULT, actual.getSource().getKind());
    }

    @Test
    void evaluateAcceptsOrdinaryDefaultWithAssignmentId() {
        EvaluationValue value = evaluation(ValueSourceKind.ORDINARY_DEFAULT, "assign-1");
        RacingService service = mock(RacingService.class);
        when(service.evaluate(any())).thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        EvaluationValue actual = client(service).evaluate(context(), "exp-1",
                ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON);
        assertEquals("7", actual.getValueJson());
        assertEquals("assign-1", actual.getAssignmentId());
        assertEquals(ValueSourceKind.ORDINARY_DEFAULT, actual.getSource().getKind());
    }

    @Test
    void evaluateRejectsExperimentWithoutAssignmentId() {
        EvaluationValue value = evaluation(ValueSourceKind.EXPERIMENT, "");
        RacingService service = mock(RacingService.class);
        when(service.evaluate(any())).thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> client(service).evaluate(context(), "exp-1",
                        ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON));
        assertEquals("PERSISTENCE_UNCONFIRMED", failure.error().getCode());
        assertEquals("实验候选回复缺少已保存分配或明确版本", failure.error().getMessage());
    }

    @Test
    void evaluateRejectsEndedFixedWithAssignmentId() {
        EvaluationValue value = evaluation(ValueSourceKind.ENDED_FIXED, "assign-1");
        RacingService service = mock(RacingService.class);
        when(service.evaluate(any())).thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> client(service).evaluate(context(), "exp-1",
                        ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON));
        assertEquals("PERSISTENCE_UNCONFIRMED", failure.error().getCode());
        assertEquals("已结束回复的固定值来源无效", failure.error().getMessage());
    }

    @Test
    void evaluateWithPinnedCandidateWritesFieldAndAcceptsMatchingCandidate() {
        EvaluationValue value = pinnedEvaluation("cand-a", "assign-1");
        RacingService service = mock(RacingService.class);
        org.mockito.ArgumentCaptor<EvaluateRequest> captured =
                org.mockito.ArgumentCaptor.forClass(EvaluateRequest.class);
        when(service.evaluate(captured.capture()))
                .thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        EvaluationValue actual = client(service).evaluate(context(), "exp-offline",
                ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON, "cand-a");
        assertEquals("cand-a", captured.getValue().getPinnedCandidateId());
        assertEquals("assign-1", actual.getAssignmentId());
        assertEquals("cand-a", actual.getSource().getCandidateId());
    }

    @Test
    void evaluateWithoutPinnedCandidateLeavesFieldEmpty() {
        EvaluationValue value = evaluation(ValueSourceKind.ORDINARY_DEFAULT, "");
        RacingService service = mock(RacingService.class);
        org.mockito.ArgumentCaptor<EvaluateRequest> captured =
                org.mockito.ArgumentCaptor.forClass(EvaluateRequest.class);
        when(service.evaluate(captured.capture()))
                .thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        client(service).evaluate(context(), "exp-1", ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON);
        assertEquals("", captured.getValue().getPinnedCandidateId());
    }

    @Test
    void evaluateWithPinnedCandidateRejectsMismatchedCandidateAsUnconfirmed() {
        EvaluationValue value = pinnedEvaluation("cand-b", "assign-1");
        RacingService service = mock(RacingService.class);
        when(service.evaluate(any())).thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> client(service).evaluate(context(), "exp-offline",
                        ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON, "cand-a"));
        assertEquals("PERSISTENCE_UNCONFIRMED", failure.error().getCode());
    }

    @Test
    void evaluateWithPinnedCandidateRejectsOrdinaryDefaultReply() {
        EvaluationValue value = evaluation(ValueSourceKind.ORDINARY_DEFAULT, "assign-1");
        RacingService service = mock(RacingService.class);
        when(service.evaluate(any())).thenReturn(EvaluateReply.newBuilder().setValue(value).build());
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> client(service).evaluate(context(), "exp-offline",
                        ORDINARY_DEFAULT_JSON, ORDINARY_DEFAULT_SOURCE_JSON, "cand-a"));
        assertEquals("PERSISTENCE_UNCONFIRMED", failure.error().getCode());
    }

    @Test
    void readExperimentResultFeedbackQueriesByUsageIdAndParsesRows() {
        RacingService service = mock(RacingService.class);
        org.mockito.ArgumentCaptor<QueryExperimentResultRequest> captured =
                org.mockito.ArgumentCaptor.forClass(QueryExperimentResultRequest.class);
        ExperimentResultRow row = ExperimentResultRow.newBuilder()
                .setUsageId("usage-1").setExperimentId("exp-1")
                .setResultJson("{\"judge_score\":88}").build();
        when(service.queryExperimentResult(captured.capture())).thenReturn(
                QueryExperimentResultReply.newBuilder()
                        .setPage(ExperimentResultPage.newBuilder().addRows(row).build()).build());
        List<ExperimentResultRow> rows = client(service).readExperimentResultFeedback("usage-1");
        assertEquals(1, rows.size());
        assertEquals("usage-1", rows.get(0).getUsageId());
        QueryExperimentResultRequest request = captured.getValue();
        assertEquals("beta", request.getEnvironment());
        assertEquals("platform-1", request.getScopeInstanceId());
        assertEquals("usage-1", request.getUsageId());
        assertEquals(1, request.getLimit());
        assertEquals(0, request.getOffset());
        assertFalse(request.getIncludeDeleted());
        assertEquals("", request.getExperimentId());
        assertFalse(request.hasConfigurationVersion());
        assertEquals("", request.getAdoptedValueJson());
    }

    @Test
    void readExperimentResultFeedbackReturnsEmptyListWhenNoRows() {
        RacingService service = mock(RacingService.class);
        when(service.queryExperimentResult(any())).thenReturn(
                QueryExperimentResultReply.newBuilder()
                        .setPage(ExperimentResultPage.getDefaultInstance()).build());
        assertTrue(client(service).readExperimentResultFeedback("usage-none").isEmpty());
    }

    @Test
    void readExperimentResultFeedbackPropagatesBusinessError() {
        RacingService service = mock(RacingService.class);
        when(service.queryExperimentResult(any())).thenReturn(
                QueryExperimentResultReply.newBuilder().setError(RacingError.newBuilder()
                        .setCode("FORBIDDEN").setMessage("运行身份只能按使用记录编号查询结果反馈")).build());
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> client(service).readExperimentResultFeedback("usage-1"));
        assertEquals("FORBIDDEN", failure.error().getCode());
    }

    @Test
    void readExperimentResultFeedbackTreatsMissingPageAsRetryableFailure() {
        RacingService service = mock(RacingService.class);
        when(service.queryExperimentResult(any())).thenReturn(QueryExperimentResultReply.getDefaultInstance());
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> client(service).readExperimentResultFeedback("usage-1"));
        assertEquals("UNAVAILABLE", failure.error().getCode());
    }

    @Test
    void readExperimentResultFeedbackRequiresConfiguredTargetAndCredentials() {
        Map<String, String> properties = completeSettings();
        properties.remove("RACING_SERVICE_TOKEN");
        RacingExperimentClient client = new RacingExperimentClient(
                new RacingTransport(mock(RacingService.class), new RacingClientSettings(properties::get)),
                new RacingClientSettings(properties::get));
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> client.readExperimentResultFeedback("usage-1"));
        assertEquals("SCOPE_UNAVAILABLE", failure.error().getCode());
    }

    @Test
    void readExperimentResultFeedbackRestoresLaneContextAfterCall() {
        LaneContext.setTrafficScopeId("lane-before");
        RacingService service = mock(RacingService.class);
        java.util.concurrent.atomic.AtomicReference<String> scopeDuringCall =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(service.queryExperimentResult(any())).thenAnswer(invocation -> {
            scopeDuringCall.set(LaneContext.trafficScopeId());
            return QueryExperimentResultReply.newBuilder()
                    .setPage(ExperimentResultPage.getDefaultInstance()).build();
        });
        client(service).readExperimentResultFeedback("usage-1");
        assertEquals("main-beta", scopeDuringCall.get());
        assertEquals("lane-before", LaneContext.trafficScopeId());
    }

    private static EvaluationValue pinnedEvaluation(String candidateId, String assignmentId) {
        ValueSource source = ValueSource.newBuilder()
                .setKind(ValueSourceKind.EXPERIMENT)
                .setConfigurationScopeInstanceId("platform-1")
                .setConfigurationVersion(1)
                .setCandidateId(candidateId)
                .build();
        return EvaluationValue.newBuilder()
                .setValueJson("{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"direct\","
                        + "\"promptBusinessName\":\"alphafrog.agent.skill\"}")
                .setSource(source)
                .setAssignmentId(assignmentId)
                .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                        .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                        .setDeploymentId("racing").setActualTargetGenerationId(GENERATION_A))
                .build();
    }

    private static EvaluationValue evaluation(ValueSourceKind kind, String assignmentId) {
        ValueSource.Builder source = ValueSource.newBuilder().setKind(kind)
                .setConfigurationScopeInstanceId("platform-1");
        if (kind == ValueSourceKind.ORDINARY_DEFAULT) {
            source.setBusinessDefaultSourceJson("{\"revision\":1}");
        } else {
            source.setConfigurationVersion(1);
            if (kind == ValueSourceKind.EXPERIMENT) {
                source.setCandidateId("cand-1");
            }
        }
        EvaluationValue.Builder value = EvaluationValue.newBuilder()
                .setValueJson(ORDINARY_DEFAULT_JSON)
                .setSource(source)
                .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                        .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                        .setDeploymentId("racing").setActualTargetGenerationId(GENERATION_A));
        if (!assignmentId.isEmpty()) {
            value.setAssignmentId(assignmentId);
        }
        return value.build();
    }

    private static RacingExperimentClient client(RacingService service) {
        RacingClientSettings settings = new RacingClientSettings(completeSettings()::get);
        return new RacingExperimentClient(new RacingTransport(service, settings), settings);
    }

    private static RuntimeCallContext context() {
        return RuntimeCallContext.newBuilder()
                .setRoot(RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                        .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1"))
                .setTarget(TargetIdentity.newBuilder().setEnvironment("beta").setTargetScopeInstanceId("platform-1")
                        .setTargetRouteTag("main-beta").setTargetDeploymentId("racing")
                        .setExpectedTargetGenerationId(GENERATION_A))
                .setCurrentRunId("root-1").setOperationId("evaluate:root-1:exp-1")
                .setCallerGenerationId(GENERATION_A).build();
    }

    private static Map<String, String> completeSettings() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("RACING_ENVIRONMENT", "beta");
        properties.put("RACING_TARGET_CREATION_ID", "platform-1");
        properties.put("RACING_TARGET_ROUTE_TAG", "main-beta");
        properties.put("RACING_TARGET_DEPLOYMENT_ID", "racing");
        properties.put("RACING_TARGET_GENERATION_ID", GENERATION_A);
        properties.put("AF_DEPLOYMENT_GENERATION_ID", GENERATION_A);
        properties.put("RACING_SERVICE_KEY_ID", "key-1");
        properties.put("RACING_SERVICE_TOKEN", "token-1");
        return properties;
    }
}

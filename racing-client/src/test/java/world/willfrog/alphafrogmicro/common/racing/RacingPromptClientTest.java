package world.willfrog.alphafrogmicro.common.racing;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.racing.idl.GetPromptSelectionRequest;
import world.willfrog.racing.idl.GetPromptSetDefaultRequest;
import world.willfrog.racing.idl.PromptSetDefaultReply;
import world.willfrog.racing.idl.PromptExperimentSource;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSelectionOrigin;
import world.willfrog.racing.idl.PromptSelectionReply;
import world.willfrog.racing.idl.PromptSetDefault;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptTargetRef;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RacingPromptClientTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String GENERATION_B = "gen-" + "b".repeat(64);

    @AfterEach
    void restoreLane() {
        LaneContext.clear();
    }

    @Test
    void getSetDefaultAcceptsReplyWithoutRoot() {
        RacingService service = mock(RacingService.class);
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        PromptSetVersionRef version = PromptSetVersionRef.newBuilder().setScope(scope)
                .setPromptSetId("set-1").setVersion(4).build();
        when(service.getPromptSetDefault(any())).thenReturn(PromptSetDefaultReply.newBuilder()
                .setDefaultSet(PromptSetDefault.newBuilder().setScope(scope).setBusinessName("alphafrog.agent")
                        .setVersion(version).setRevision(2))
                .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                        .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                        .setDeploymentId("racing").setActualTargetGenerationId(GENERATION_A))
                .build());
        PromptSetDefault actual = client(service).getSetDefault(GetPromptSetDefaultRequest.newBuilder()
                .setContext(RuntimeCallContext.newBuilder()
                        .setTarget(target("beta", "platform-1", "main-beta", "racing", GENERATION_A))
                        .setCurrentRunId("process-default-catalog")
                        .setOperationId("process-default-catalog")
                        .setCallerGenerationId(GENERATION_A).build())
                .setScope(scope)
                .setBusinessName("alphafrog.agent")
                .build());
        assertEquals("set-1", actual.getVersion().getPromptSetId());
        assertEquals(4, actual.getVersion().getVersion());
        assertEquals(2, actual.getRevision());
    }

    @Test
    void getSetDefaultKeepsPlatformForbiddenWithoutRoot() {
        RacingService service = mock(RacingService.class);
        when(service.getPromptSetDefault(any())).thenReturn(PromptSetDefaultReply.newBuilder()
                .setError(RacingError.newBuilder().setCode("FORBIDDEN").setMessage("runtime role denied"))
                .build());
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> client(service).getSetDefault(GetPromptSetDefaultRequest.newBuilder()
                        .setContext(RuntimeCallContext.newBuilder()
                                .setTarget(target("beta", "platform-1", "main-beta", "racing", GENERATION_A))
                                .setCurrentRunId("process-default-catalog")
                                .setOperationId("process-default-catalog")
                                .setCallerGenerationId(GENERATION_A).build())
                        .setScope(PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1"))
                        .setBusinessName("alphafrog.agent")
                        .build()));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("FORBIDDEN", failure.racingFailure().code());
        assertEquals("平台拒绝默认集合读取", failure.reason());
        ArgumentCaptor<GetPromptSetDefaultRequest> request =
                ArgumentCaptor.forClass(GetPromptSetDefaultRequest.class);
        verify(service).getPromptSetDefault(request.capture());
        assertFalse(request.getValue().getContext().hasRoot());
    }

    @Test
    void getSelectionAcceptsReplyWhenDeploymentAndGenerationDiffer() {
        RacingService service = mock(RacingService.class);
        PromptSelection selection = selection("racing-old", GENERATION_B);
        when(service.getPromptSelection(any())).thenReturn(PromptSelectionReply.newBuilder()
                .setSelection(selection)
                .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                        .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                        .setDeploymentId("platform-now").setActualTargetGenerationId(GENERATION_B))
                .build());
        RacingPromptClient client = client(service);
        PromptSelection actual = client.getSelection(GetPromptSelectionRequest.newBuilder()
                .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build());
        assertEquals("sel-1", actual.getSelectionId());
        assertEquals("racing-old", actual.getTarget().getTargetDeploymentId());
        assertEquals(GENERATION_B, actual.getTarget().getExpectedTargetGenerationId());
    }

    @Test
    void getSelectionRejectsEnvironmentMismatchOnSelection() {
        RacingService service = mock(RacingService.class);
        PromptSelection selection = selection("racing", GENERATION_A).toBuilder()
                .setTarget(target("prod", "platform-1", "main-beta", "racing", GENERATION_A)).build();
        when(service.getPromptSelection(any())).thenReturn(PromptSelectionReply.newBuilder()
                .setSelection(selection)
                .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                        .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                        .setDeploymentId("racing").setActualTargetGenerationId(GENERATION_A))
                .build());
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                        .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build()));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("返回的根选择逻辑目标不一致", failure.reason());
    }

    @Test
    void getSelectionKeepsPlatformError() {
        RacingService service = mock(RacingService.class);
        when(service.getPromptSelection(any())).thenReturn(PromptSelectionReply.newBuilder()
                .setError(RacingError.newBuilder().setCode("FORBIDDEN").setMessage("denied")).build());
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                        .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build()));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("FORBIDDEN", failure.racingFailure().code());
    }

    @Test
    void getSelectionAcceptsOrdinaryDefaultExperimentWithoutAssignmentId() {
        RacingService service = mock(RacingService.class);
        PromptSelection selection = experimentSelection(ValueSourceKind.ORDINARY_DEFAULT, null, 1);
        stubSelection(service, selection);
        PromptSelection actual = client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build());
        assertEquals("sel-1", actual.getSelectionId());
        assertFalse(actual.getOrigin().getExperiment().hasAssignmentId());
        assertEquals(ValueSourceKind.ORDINARY_DEFAULT, actual.getOrigin().getExperiment().getValueSource().getKind());
        assertEquals(1, actual.getOrigin().getDefaultRevision());
    }

    @Test
    void getSelectionAcceptsOrdinaryDefaultExperimentWithAssignmentId() {
        RacingService service = mock(RacingService.class);
        PromptSelection selection = experimentSelection(ValueSourceKind.ORDINARY_DEFAULT, "assign-1", 1);
        stubSelection(service, selection);
        PromptSelection actual = client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build());
        assertEquals("sel-1", actual.getSelectionId());
        assertEquals("assign-1", actual.getOrigin().getExperiment().getAssignmentId());
        assertEquals(ValueSourceKind.ORDINARY_DEFAULT, actual.getOrigin().getExperiment().getValueSource().getKind());
        assertEquals(1, actual.getOrigin().getDefaultRevision());
    }

    @Test
    void getSelectionAcceptsExperimentCandidateAndEndedFixedWithZeroDefaultRevision() {
        RacingService service = mock(RacingService.class);
        stubSelection(service, experimentSelection(ValueSourceKind.EXPERIMENT, "assign-1", 0));
        PromptSelection experiment = client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build());
        assertEquals(0, experiment.getOrigin().getDefaultRevision());
        assertEquals(ValueSourceKind.EXPERIMENT, experiment.getOrigin().getExperiment().getValueSource().getKind());

        stubSelection(service, experimentSelection(ValueSourceKind.ENDED_FIXED, null, 0));
        PromptSelection ended = client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build());
        assertEquals(0, ended.getOrigin().getDefaultRevision());
        assertEquals(ValueSourceKind.ENDED_FIXED, ended.getOrigin().getExperiment().getValueSource().getKind());
    }

    @Test
    void getSelectionRejectsExperimentCandidateWithOrdinaryDefaultRevision() {
        RacingService service = mock(RacingService.class);
        stubSelection(service, experimentSelection(ValueSourceKind.EXPERIMENT, "assign-1", 7));
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                        .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build()));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("实验候选不能伪造默认修订", failure.reason());
    }

    @Test
    void getSelectionRejectsExperimentWithoutAssignmentId() {
        RacingService service = mock(RacingService.class);
        stubSelection(service, experimentSelection(ValueSourceKind.EXPERIMENT, null, 0));
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                        .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build()));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("集合实验缺少已保存分配", failure.reason());
    }

    @Test
    void getSelectionRejectsEndedFixedWithAssignmentId() {
        RacingService service = mock(RacingService.class);
        stubSelection(service, experimentSelection(ValueSourceKind.ENDED_FIXED, "assign-1", 0));
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> client(service).getSelection(GetPromptSelectionRequest.newBuilder()
                        .setContext(context("racing", GENERATION_A)).setSelectionId("sel-1").build()));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("结束固定集合不能伪造分配编号", failure.reason());
    }

    private static void stubSelection(RacingService service, PromptSelection selection) {
        when(service.getPromptSelection(any())).thenReturn(PromptSelectionReply.newBuilder()
                .setSelection(selection)
                .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                        .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                        .setDeploymentId("racing").setActualTargetGenerationId(GENERATION_A))
                .build());
    }

    private static PromptSelection experimentSelection(ValueSourceKind kind, String assignmentId,
                                                       long defaultRevision) {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        PromptSetVersionRef version = PromptSetVersionRef.newBuilder().setScope(scope)
                .setPromptSetId("set-1").setVersion(1).build();
        ValueSource.Builder source = ValueSource.newBuilder().setKind(kind)
                .setConfigurationScopeInstanceId("platform-1");
        if (kind == ValueSourceKind.ORDINARY_DEFAULT) {
            source.setBusinessDefaultSourceJson(promptSetDefaultJson(scope, version, defaultRevision));
        } else {
            source.setConfigurationVersion(1);
            if (kind == ValueSourceKind.EXPERIMENT) {
                source.setCandidateId("cand-1");
            }
        }
        PromptExperimentSource.Builder experiment = PromptExperimentSource.newBuilder()
                .setExperimentId("lane-exp-1").setValueSource(source);
        if (assignmentId != null) {
            experiment.setAssignmentId(assignmentId);
        }
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", "racing", GENERATION_A))
                .setSelectionId("sel-1").setSelectionKey("agent.default_prompt_set")
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(version))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName("alphafrog.agent").setDefaultRevision(defaultRevision)
                        .setExperiment(experiment))
                .build();
    }

    private static String promptSetDefaultJson(PromptScope scope, PromptSetVersionRef version, long revision) {
        try {
            return JsonFormat.printer().omittingInsignificantWhitespace().print(PromptSetDefault.newBuilder()
                    .setScope(scope).setBusinessName("alphafrog.agent")
                    .setVersion(version).setRevision(revision).build());
        } catch (InvalidProtocolBufferException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static RacingPromptClient client(RacingService service) {
        return new RacingPromptClient(new RacingTransport(service,
                new RacingClientSettings(completeSettings()::get)));
    }

    private static RuntimeCallContext context(String deploymentId, String generationId) {
        return RuntimeCallContext.newBuilder()
                .setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setCurrentRunId("root-1").setOperationId("prepare:root-1")
                .setCallerGenerationId(generationId).build();
    }

    private static PromptSelection selection(String deploymentId, String generationId) {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setSelectionId("sel-1").setSelectionKey("agent.default_prompt_set")
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(1)))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName("alphafrog.agent").setDefaultRevision(1)
                        .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)))
                .build();
    }

    private static RootIdentity root() {
        return RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1").build();
    }

    private static TargetIdentity target(String environment, String instanceId, String routeTag,
                                         String deploymentId, String generationId) {
        return TargetIdentity.newBuilder().setEnvironment(environment).setTargetScopeInstanceId(instanceId)
                .setTargetRouteTag(routeTag).setTargetDeploymentId(deploymentId)
                .setExpectedTargetGenerationId(generationId).build();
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

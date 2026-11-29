package world.willfrog.alphafrogmicro.common.racing;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.racing.idl.GetPromptSelectionRequest;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSelectionOrigin;
import world.willfrog.racing.idl.PromptSelectionReply;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RacingPromptClientTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String GENERATION_B = "gen-" + "b".repeat(64);

    @AfterEach
    void restoreLane() {
        LaneContext.clear();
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

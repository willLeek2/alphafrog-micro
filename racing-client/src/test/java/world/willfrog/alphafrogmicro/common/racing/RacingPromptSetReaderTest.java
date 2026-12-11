package world.willfrog.alphafrogmicro.common.racing;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionBody;
import world.willfrog.racing.idl.GetPromptSelectionRequest;
import world.willfrog.racing.idl.PromptBodyType;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSelectionOrigin;
import world.willfrog.racing.idl.PromptSetMember;
import world.willfrog.racing.idl.PromptSetVersion;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptSetVersionReply;
import world.willfrog.racing.idl.PromptTargetRef;
import world.willfrog.racing.idl.PromptVersion;
import world.willfrog.racing.idl.PromptVersionList;
import world.willfrog.racing.idl.PromptVersionRef;
import world.willfrog.racing.idl.RacingService;
import world.willfrog.racing.idl.ReadPromptSetVersionRequest;
import world.willfrog.racing.idl.ReadPromptVersionsReply;
import world.willfrog.racing.idl.ReadPromptVersionsRequest;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.TargetIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RacingPromptSetReaderTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String GENERATION_B = "gen-" + "b".repeat(64);

    @AfterEach
    void restoreLane() {
        LaneContext.clear();
    }

    @Test
    void readFragmentsAcceptsSavedSelectionWhenDeploymentAndGenerationDiffer() {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        PromptVersionRef versionRef = PromptVersionRef.newBuilder().setScope(scope)
                .setPromptId("fragment-one").setVersion(1).build();
        PromptSetVersionRef setRef = PromptSetVersionRef.newBuilder().setScope(scope)
                .setPromptSetId("set-1").setVersion(1).build();
        PromptSelection binding = selection("racing-old", GENERATION_B, scope, setRef);
        RuntimeIdentity actual = RuntimeIdentity.newBuilder().setEnvironment("beta")
                .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                .setDeploymentId("platform-now").setActualTargetGenerationId(GENERATION_B).build();
        RacingService service = mock(RacingService.class);
        when(service.readPromptSetVersion(any(ReadPromptSetVersionRequest.class))).thenReturn(
                PromptSetVersionReply.newBuilder().setActualTarget(actual)
                        .setVersion(PromptSetVersion.newBuilder().setReference(setRef)
                                .addMembers(PromptSetMember.newBuilder().setFragmentName("fragment-one")
                                        .setExpectedPurpose("SYSTEM").setVersion(versionRef)))
                        .build());
        when(service.readPromptVersions(any(ReadPromptVersionsRequest.class))).thenReturn(
                ReadPromptVersionsReply.newBuilder().setActualTarget(actual)
                        .setVersions(PromptVersionList.newBuilder().addVersions(PromptVersion.newBuilder()
                                .setReference(versionRef).setPurpose("SYSTEM")
                                .setBodyType(PromptBodyType.PROMPT_BODY_FIXED).setBody("hello")))
                        .build());
        RacingPromptSetReader reader = new RacingPromptSetReader(new RacingPromptClient(
                new RacingTransport(service, new RacingClientSettings(completeSettings()::get))));
        Map<String, PromptVersionBody> first = reader.readFragments(
                context("racing", GENERATION_A), binding, Map.of("fragment-one", "SYSTEM"));
        Map<String, PromptVersionBody> second = reader.readFragments(
                context("racing", GENERATION_A), binding, Map.of("fragment-one", "SYSTEM"));
        assertEquals("hello", first.get("fragment-one").body());
        assertEquals("hello", second.get("fragment-one").body());
        verify(service, never()).getPromptSelection(any(GetPromptSelectionRequest.class));
        verify(service, times(1)).readPromptSetVersion(any(ReadPromptSetVersionRequest.class));
        verify(service, times(1)).readPromptVersions(any(ReadPromptVersionsRequest.class));
    }

    private static RuntimeCallContext context(String deploymentId, String generationId) {
        return RuntimeCallContext.newBuilder().setRoot(root())
                .setTarget(target(deploymentId, generationId))
                .setCurrentRunId("root-1").setOperationId("read:root-1")
                .setCallerGenerationId(generationId).build();
    }

    private static PromptSelection selection(String deploymentId, String generationId,
                                            PromptScope scope, PromptSetVersionRef setRef) {
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target(deploymentId, generationId))
                .setSelectionId("sel-1").setSelectionKey("agent.default_prompt_set")
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(setRef))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName("alphafrog.agent").setDefaultRevision(1)
                        .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)))
                .build();
    }

    private static RootIdentity root() {
        return RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1").build();
    }

    private static TargetIdentity target(String deploymentId, String generationId) {
        return TargetIdentity.newBuilder().setEnvironment("beta").setTargetScopeInstanceId("platform-1")
                .setTargetRouteTag("main-beta").setTargetDeploymentId(deploymentId)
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

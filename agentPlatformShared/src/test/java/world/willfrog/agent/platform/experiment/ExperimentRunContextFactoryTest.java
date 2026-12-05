package world.willfrog.agent.platform.experiment;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.racing.RacingClientSettings;
import world.willfrog.alphafrogmicro.common.racing.RacingTransport;
import world.willfrog.racing.idl.ConfirmRuntimeContextReply;
import world.willfrog.racing.idl.ConfirmedRuntimeContext;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.TargetIdentity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class ExperimentRunContextFactoryTest {
    private static final String GENERATION = "gen-" + "a".repeat(64);

    @Test
    void currentReturnsSavedRootTrafficIdentityWithoutConfirming() {
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        RacingTransport transport = mock(RacingTransport.class, withSettings().mockMaker("mock-maker-inline"));
        RuntimeCallContext saved = savedContext();
        when(bindings.saved("root-1")).thenReturn(saved);
        ExperimentRunContextFactory factory = new ExperimentRunContextFactory(
                new RacingClientSettings(completeSettings()::get), transport, bindings);

        RuntimeCallContext current = factory.current("root-1", "evaluate:root-1:exp-1");

        assertEquals("main-beta", current.getRoot().getOwnerRouteTag());
        assertEquals("lane-1", current.getRoot().getOwnerScopeInstanceId());
        assertEquals("root-1", current.getRoot().getRootId());
        assertEquals("root-1", current.getCurrentRunId());
        assertEquals("evaluate:root-1:exp-1", current.getOperationId());
        verify(transport, never()).call(any(), any(), any());
    }

    @Test
    void freezeConfirmsOnceAndKeepsOwnerRouteTag() {
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        RacingTransport transport = mock(RacingTransport.class, withSettings().mockMaker("mock-maker-inline"));
        when(transport.call(any(), any(), any())).thenAnswer(invocation -> {
            RuntimeCallContext proposed = invocation.getArgument(0);
            return ConfirmRuntimeContextReply.newBuilder()
                    .setConfirmed(ConfirmedRuntimeContext.newBuilder().setContext(proposed)
                            .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                                    .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                                    .setDeploymentId("racing").setActualTargetGenerationId(GENERATION))
                            .setServicePrincipal("racing-server"))
                    .build();
        });
        ExperimentRunContextFactory factory = new ExperimentRunContextFactory(
                new RacingClientSettings(completeSettings()::get), transport, bindings);

        RuntimeCallContext frozen = factory.freeze("root-1");

        assertEquals("main-beta", frozen.getRoot().getOwnerRouteTag());
        assertEquals("lane-1", frozen.getRoot().getOwnerScopeInstanceId());
        verify(transport).call(any(), any(), any());
    }

    private static RuntimeCallContext savedContext() {
        return RuntimeCallContext.newBuilder()
                .setRoot(RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                        .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1"))
                .setTarget(TargetIdentity.newBuilder().setEnvironment("beta").setTargetScopeInstanceId("platform-1")
                        .setTargetRouteTag("main-beta").setTargetDeploymentId("racing")
                        .setExpectedTargetGenerationId(GENERATION))
                .setCurrentRunId("root-1").setOperationId("prepare:root-1")
                .setCallerGenerationId(GENERATION).build();
    }

    private static Map<String, String> completeSettings() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("RACING_ENVIRONMENT", "beta");
        properties.put("RACING_TARGET_CREATION_ID", "platform-1");
        properties.put("RACING_TARGET_ROUTE_TAG", "main-beta");
        properties.put("RACING_TARGET_DEPLOYMENT_ID", "racing");
        properties.put("RACING_TARGET_GENERATION_ID", GENERATION);
        properties.put("AF_DEPLOYMENT_GENERATION_ID", GENERATION);
        properties.put("RACING_SERVICE_KEY_ID", "key-1");
        properties.put("RACING_SERVICE_TOKEN", "token-1");
        properties.put("AF_LANE_CREATION_ID", "lane-1");
        properties.put("AF_LANE_TAG", "main-beta");
        return properties;
    }
}

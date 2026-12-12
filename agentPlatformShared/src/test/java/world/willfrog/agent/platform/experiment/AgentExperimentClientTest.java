package world.willfrog.agent.platform.experiment;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.racing.RacingExperimentClient;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.TargetIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class AgentExperimentClientTest {
    private static final String GENERATION = "gen-" + "a".repeat(64);

    @Test
    void evaluatePassesCurrentContextWithOwnerRouteTag() {
        ExperimentRunContextFactory contexts = mock(ExperimentRunContextFactory.class,
                withSettings().mockMaker("mock-maker-inline"));
        RacingExperimentClient experiments = mock(RacingExperimentClient.class,
                withSettings().mockMaker("mock-maker-inline"));
        RuntimeCallContext context = RuntimeCallContext.newBuilder()
                .setRoot(RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                        .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1"))
                .setTarget(TargetIdentity.newBuilder().setEnvironment("beta").setTargetScopeInstanceId("platform-1")
                        .setTargetRouteTag("main-beta").setTargetDeploymentId("racing")
                        .setExpectedTargetGenerationId(GENERATION))
                .setCurrentRunId("root-1").setOperationId("evaluate:root-1:exp-1")
                .setCallerGenerationId(GENERATION).build();
        EvaluationValue value = EvaluationValue.newBuilder().setValueJson("7")
                .setAssignmentId("assign-1")
                .setSource(ValueSource.newBuilder().setKind(ValueSourceKind.EXPERIMENT)
                        .setConfigurationScopeInstanceId("platform-1").setConfigurationVersion(1)
                        .setCandidateId("cand-1"))
                .setActualTarget(RuntimeIdentity.newBuilder().setEnvironment("beta")
                        .setScopeInstanceId("platform-1").setRouteTag("main-beta")
                        .setDeploymentId("racing").setActualTargetGenerationId(GENERATION))
                .build();
        when(contexts.current("root-1", "evaluate:root-1:exp-1")).thenReturn(context);
        when(experiments.evaluate(eq(context), eq("exp-1"), eq("5"), eq("{}"))).thenReturn(value);

        EvaluationValue actual = new AgentExperimentClient(contexts, experiments)
                .evaluate("root-1", "exp-1", "5", "{}");

        assertEquals(value, actual);
        assertEquals("main-beta", context.getRoot().getOwnerRouteTag());
        assertEquals("lane-1", context.getRoot().getOwnerScopeInstanceId());
        verify(experiments).evaluate(context, "exp-1", "5", "{}");
    }
}

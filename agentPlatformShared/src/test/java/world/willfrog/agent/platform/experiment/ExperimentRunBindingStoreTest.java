package world.willfrog.agent.platform.experiment;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.TargetIdentity;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExperimentRunBindingStoreTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String GENERATION_B = "gen-" + "b".repeat(64);

    @Test
    void requireSameBindingIgnoresDeploymentAndGeneration() {
        RuntimeCallContext saved = context("racing-old", GENERATION_B);
        RuntimeCallContext current = context("racing", GENERATION_A);
        assertDoesNotThrow(() -> ExperimentRunBindingStore.requireSameBinding(saved, current));
    }

    @Test
    void requireSameBindingStillComparesEnvironmentPlatformAndRoute() {
        RuntimeCallContext saved = context("racing", GENERATION_A);
        assertEquals("SCOPE_MISMATCH", mismatch(saved, saved.toBuilder()
                .setTarget(target("prod", "platform-1", "main-beta", "racing", GENERATION_A)).build()));
        assertEquals("SCOPE_MISMATCH", mismatch(saved, saved.toBuilder()
                .setTarget(target("beta", "platform-2", "main-beta", "racing", GENERATION_A)).build()));
        assertEquals("SCOPE_MISMATCH", mismatch(saved, saved.toBuilder()
                .setTarget(target("beta", "platform-1", "lane-a", "racing", GENERATION_A)).build()));
    }

    @Test
    void requireSameBindingStillComparesRoot() {
        RuntimeCallContext saved = context("racing", GENERATION_A);
        RuntimeCallContext current = saved.toBuilder()
                .setRoot(saved.getRoot().toBuilder().setRootId("root-2")).build();
        assertEquals("SCOPE_MISMATCH", mismatch(saved, current));
    }

    private static String mismatch(RuntimeCallContext saved, RuntimeCallContext current) {
        RacingCallException failure = assertThrows(RacingCallException.class,
                () -> ExperimentRunBindingStore.requireSameBinding(saved, current));
        return failure.error().getCode();
    }

    private static RuntimeCallContext context(String deploymentId, String generationId) {
        return RuntimeCallContext.newBuilder()
                .setRoot(RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                        .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1"))
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setCurrentRunId("root-1").setOperationId("prepare:root-1")
                .setCallerGenerationId(generationId).build();
    }

    private static TargetIdentity target(String environment, String instanceId, String routeTag,
                                         String deploymentId, String generationId) {
        return TargetIdentity.newBuilder().setEnvironment(environment).setTargetScopeInstanceId(instanceId)
                .setTargetRouteTag(routeTag).setTargetDeploymentId(deploymentId)
                .setExpectedTargetGenerationId(generationId).build();
    }
}

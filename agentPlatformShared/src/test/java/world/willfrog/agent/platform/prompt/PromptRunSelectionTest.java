package world.willfrog.agent.platform.prompt;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSelectionOrigin;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptTargetRef;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.TargetIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptRunSelectionTest {
    private static final String GENERATION = "gen-" + "a".repeat(64);
    private static final LocalDate DATE = LocalDate.of(2026, 11, 29);

    @Test
    void fromRacingAcceptsSelectionWithoutDeploymentOrGeneration() {
        PromptSelection selection = selection(TargetIdentity.newBuilder()
                .setEnvironment("beta").setTargetScopeInstanceId("platform-1")
                .setTargetRouteTag("main-beta").build());
        PromptRunSelection stored = PromptRunSelection.fromRacing(selection, DATE);
        assertEquals(PromptRunSelection.RACING_SCHEMA_VERSION, stored.schemaVersion());
        assertEquals("", stored.racingSelection().getTarget().getTargetDeploymentId());
        assertEquals("", stored.racingSelection().getTarget().getExpectedTargetGenerationId());
    }

    @Test
    void fromRacingStillCarriesDeploymentAndGenerationWhenPresent() {
        PromptSelection selection = selection(TargetIdentity.newBuilder()
                .setEnvironment("beta").setTargetScopeInstanceId("platform-1")
                .setTargetRouteTag("main-beta").setTargetDeploymentId("racing")
                .setExpectedTargetGenerationId(GENERATION).build());
        PromptRunSelection stored = PromptRunSelection.fromRacing(selection, DATE);
        assertEquals("racing", stored.racingSelection().getTarget().getTargetDeploymentId());
        assertEquals(GENERATION, stored.racingSelection().getTarget().getExpectedTargetGenerationId());
    }

    @Test
    void fromRacingStillRequiresEnvironmentAndPlatformInstance() {
        ModelSendBlockedException missingEnvironment = assertThrows(ModelSendBlockedException.class,
                () -> PromptRunSelection.fromRacing(selection(TargetIdentity.newBuilder()
                        .setTargetScopeInstanceId("platform-1").build()), DATE));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, missingEnvironment.code());
        ModelSendBlockedException missingInstance = assertThrows(ModelSendBlockedException.class,
                () -> PromptRunSelection.fromRacing(selection(TargetIdentity.newBuilder()
                        .setEnvironment("beta").build()), DATE));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, missingInstance.code());
        assertTrue(missingEnvironment.reason().contains("标识不完整")
                || missingInstance.reason().contains("标识不完整"));
    }

    private static PromptSelection selection(TargetIdentity target) {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder()
                .setRoot(RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                        .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1"))
                .setTarget(target)
                .setSelectionId("sel-1").setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(1)))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME).setDefaultRevision(1)
                        .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)))
                .build();
    }
}

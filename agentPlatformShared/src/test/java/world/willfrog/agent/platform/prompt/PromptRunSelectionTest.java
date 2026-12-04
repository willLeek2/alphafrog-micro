package world.willfrog.agent.platform.prompt;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.racing.idl.PromptExperimentSource;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSelectionOrigin;
import world.willfrog.racing.idl.PromptSetDefault;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptTargetRef;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.TargetIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    void fromRacingAcceptsOrdinaryDefaultExperimentWithoutAssignmentId() {
        PromptRunSelection stored = PromptRunSelection.fromRacing(
                experimentSelection(ValueSourceKind.ORDINARY_DEFAULT, null, 1), DATE);
        assertFalse(stored.racingSelection().getOrigin().getExperiment().hasAssignmentId());
        assertEquals(ValueSourceKind.ORDINARY_DEFAULT,
                stored.racingSelection().getOrigin().getExperiment().getValueSource().getKind());
        assertEquals(1, stored.racingSelection().getOrigin().getDefaultRevision());
    }

    @Test
    void fromRacingAcceptsOrdinaryDefaultExperimentWithAssignmentId() {
        PromptRunSelection stored = PromptRunSelection.fromRacing(
                experimentSelection(ValueSourceKind.ORDINARY_DEFAULT, "assign-1", 1), DATE);
        assertEquals("assign-1", stored.racingSelection().getOrigin().getExperiment().getAssignmentId());
        assertEquals(ValueSourceKind.ORDINARY_DEFAULT,
                stored.racingSelection().getOrigin().getExperiment().getValueSource().getKind());
        assertEquals(1, stored.racingSelection().getOrigin().getDefaultRevision());
    }

    @Test
    void fromRacingAcceptsExperimentCandidateAndEndedFixedWithZeroDefaultRevision() {
        PromptRunSelection experiment = PromptRunSelection.fromRacing(
                experimentSelection(ValueSourceKind.EXPERIMENT, "assign-1", 0), DATE);
        assertEquals(0, experiment.racingSelection().getOrigin().getDefaultRevision());
        assertEquals(ValueSourceKind.EXPERIMENT,
                experiment.racingSelection().getOrigin().getExperiment().getValueSource().getKind());
        PromptRunSelection ended = PromptRunSelection.fromRacing(
                experimentSelection(ValueSourceKind.ENDED_FIXED, null, 0), DATE);
        assertEquals(0, ended.racingSelection().getOrigin().getDefaultRevision());
        assertEquals(ValueSourceKind.ENDED_FIXED,
                ended.racingSelection().getOrigin().getExperiment().getValueSource().getKind());
    }

    @Test
    void fromRacingRejectsExperimentCandidateWithOrdinaryDefaultRevision() {
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> PromptRunSelection.fromRacing(
                        experimentSelection(ValueSourceKind.EXPERIMENT, "assign-1", 7), DATE));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("实验候选不能使用普通默认修订", failure.reason());
    }

    @Test
    void fromRacingRejectsExperimentWithoutAssignmentId() {
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> PromptRunSelection.fromRacing(
                        experimentSelection(ValueSourceKind.EXPERIMENT, null, 0), DATE));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("整组提示词实验缺少分配编号", failure.reason());
    }

    @Test
    void fromRacingRejectsEndedFixedWithAssignmentId() {
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> PromptRunSelection.fromRacing(
                        experimentSelection(ValueSourceKind.ENDED_FIXED, "assign-1", 0), DATE));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("结束固定集合不能携带分配编号", failure.reason());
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
        return PromptSelection.newBuilder()
                .setRoot(RootIdentity.newBuilder().setOwnerNamespace("alphafrog").setOwnerKind("agent_run")
                        .setOwnerScopeInstanceId("lane-1").setOwnerRouteTag("main-beta").setRootId("root-1"))
                .setTarget(TargetIdentity.newBuilder().setEnvironment("beta").setTargetScopeInstanceId("platform-1")
                        .setTargetRouteTag("main-beta").setTargetDeploymentId("racing")
                        .setExpectedTargetGenerationId(GENERATION).build())
                .setSelectionId("sel-1").setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(version))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME).setDefaultRevision(defaultRevision)
                        .setExperiment(experiment))
                .build();
    }

    private static String promptSetDefaultJson(PromptScope scope, PromptSetVersionRef version, long revision) {
        try {
            return JsonFormat.printer().omittingInsignificantWhitespace().print(PromptSetDefault.newBuilder()
                    .setScope(scope).setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME)
                    .setVersion(version).setRevision(revision).build());
        } catch (InvalidProtocolBufferException failure) {
            throw new IllegalStateException(failure);
        }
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

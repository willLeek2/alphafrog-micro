package world.willfrog.agent.platform.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.ExperimentRunBindingStore;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.PromptOverlayLoader;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClient;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.racing.idl.PromptExperimentSource;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSelectionOrigin;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptTargetRef;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.TargetIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class PromptSelectionCoordinatorTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String GENERATION_B = "gen-" + "b".repeat(64);
    private static final LocalDate DATE = LocalDate.of(2026, 11, 29);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void ensurePreparedAcceptsSavedSelectionWhenDeploymentAndGenerationDiffer() {
        PromptSelection original = selection("racing-old", GENERATION_B);
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing-old", GENERATION_B));
        when(bindings.savedPromptSelection("root-1")).thenReturn(selectionNode(original));
        when(runs.findById("root-1")).thenReturn(rootRun(""));
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        PromptRunSelection prepared = coordinator.ensurePrepared(context("racing", GENERATION_A));

        assertEquals(original.getSelectionId(), prepared.racingSelection().getSelectionId());
        verify(prompts, never()).getSelection(any());
        verify(prompts, never()).resolveSelection(any());
        verify(bindings, never()).confirmPromptSelection(any(), any());
        verify(bindings, never()).confirmFrozenPromptOverlay(any(), any());
    }

    @Test
    void ensurePreparedRejectsEnvironmentMismatch() {
        PromptSelection original = selection("racing", GENERATION_A);
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A).toBuilder()
                .setTarget(target("prod", "platform-1", "main-beta", "racing", GENERATION_A)).build());
        when(runs.findById("root-1")).thenReturn(rootRun(""));
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> coordinator.ensurePrepared(context("racing", GENERATION_A)));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("提示词准备与持久根绑定不一致", failure.reason());
    }

    @Test
    void ensurePreparedStillRequiresMatchingExperimentId() {
        PromptSelection original = laneExperimentSelection("racing", GENERATION_A);
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A));
        when(bindings.savedPromptSelection("root-1")).thenReturn(selectionNode(original));
        when(runs.findById("root-1")).thenReturn(rootRun(""));
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        PromptRunSelection prepared = coordinator.ensurePrepared(context("racing", GENERATION_A));

        assertEquals("lane-exp-1", prepared.racingSelection().getOrigin().getExperiment().getExperimentId());
        verify(prompts, never()).getSelection(any());
        verify(prompts, never()).resolveSelection(any());
        verify(bindings, never()).confirmFrozenPromptOverlay(any(), any());
    }

    @Test
    void ensurePreparedAcceptsResolvedLaneExperimentWhenRequestExperimentIdEmpty() {
        PromptSelection resolved = laneExperimentSelection("racing", GENERATION_A);
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A));
        when(bindings.savedPromptSelection("root-1")).thenReturn(null);
        when(runs.findById("root-1")).thenReturn(rootRun(""));
        when(prompts.resolveSelection(any())).thenReturn(resolved);
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        PromptRunSelection prepared = coordinator.ensurePrepared(context("racing", GENERATION_A));

        assertEquals("lane-exp-1", prepared.racingSelection().getOrigin().getExperiment().getExperimentId());
        verify(prompts).resolveSelection(any());
        verify(prompts, never()).getSelection(any());
        verify(bindings).confirmFrozenPromptOverlay(any(), any());
        verify(bindings).confirmPromptSelection(any(), any());
    }

    @Test
    void ensurePreparedUsesLockedPromptBusinessNameAndAcceptsMatchingOrigin() {
        PromptSelection resolved = selectionWithBusiness("racing", GENERATION_A, "alphafrog.skill");
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A));
        when(bindings.savedPromptSelection("root-1")).thenReturn(null);
        when(runs.findById("root-1")).thenReturn(rootRun("", Map.of("prompt_business_name", "alphafrog.skill")));
        when(prompts.resolveSelection(any())).thenReturn(resolved);
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        PromptRunSelection prepared = coordinator.ensurePrepared(context("racing", GENERATION_A));

        assertEquals("alphafrog.skill",
                prepared.racingSelection().getOrigin().getBusinessName());
        ArgumentCaptor<world.willfrog.racing.idl.ResolvePromptSelectionRequest> captor =
                ArgumentCaptor.forClass(world.willfrog.racing.idl.ResolvePromptSelectionRequest.class);
        verify(prompts).resolveSelection(captor.capture());
        assertEquals("alphafrog.skill", captor.getValue().getPromptSetDefault().getBusinessName());
    }

    @Test
    void ensurePreparedTakesBusinessNameFromFormExperimentAppliedWhenTopLevelMissing() {
        PromptSelection resolved = selectionWithBusiness("racing", GENERATION_A, "alphafrog.skill");
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A));
        when(bindings.savedPromptSelection("root-1")).thenReturn(null);
        when(runs.findById("root-1")).thenReturn(rootRunWithAppliedBusiness("alphafrog.skill"));
        when(prompts.resolveSelection(any())).thenReturn(resolved);
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        PromptRunSelection prepared = coordinator.ensurePrepared(context("racing", GENERATION_A));

        assertEquals("alphafrog.skill", prepared.racingSelection().getOrigin().getBusinessName());
    }

    @Test
    void ensurePreparedPrefersTopLevelPromptBusinessNameOverAppliedValue() throws Exception {
        PromptSelection resolved = selectionWithBusiness("racing", GENERATION_A, "top.biz");
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A));
        when(bindings.savedPromptSelection("root-1")).thenReturn(null);
        AgentRun root = rootRun("", Map.of("prompt_business_name", "top.biz"));
        ObjectNode ext = (ObjectNode) json.valueToTree(json.readTree(root.getExt()));
        ObjectNode form = ext.putObject("form_experiment");
        form.putObject("applied").put("promptBusinessName", "applied.biz");
        root.setExt(ext.toString());
        when(runs.findById("root-1")).thenReturn(root);
        when(prompts.resolveSelection(any())).thenReturn(resolved);
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        coordinator.ensurePrepared(context("racing", GENERATION_A));

        ArgumentCaptor<world.willfrog.racing.idl.ResolvePromptSelectionRequest> captor =
                ArgumentCaptor.forClass(world.willfrog.racing.idl.ResolvePromptSelectionRequest.class);
        verify(prompts).resolveSelection(captor.capture());
        assertEquals("top.biz", captor.getValue().getPromptSetDefault().getBusinessName());
    }

    @Test
    void ensurePreparedRejectsSavedSelectionWithMismatchedBusinessName() {
        PromptSelection saved = selectionWithBusiness("racing", GENERATION_A, "alphafrog.skill");
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A));
        when(bindings.savedPromptSelection("root-1")).thenReturn(selectionNode(saved));
        when(runs.findById("root-1")).thenReturn(rootRun(""));
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class,
                () -> coordinator.ensurePrepared(context("racing", GENERATION_A)));

        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("平台根选择的业务默认来源不一致", failure.reason());
        verify(prompts, never()).resolveSelection(any());
    }

    @Test
    void ensurePreparedAcceptsSavedSelectionWithMatchingDynamicBusinessName() {
        PromptSelection saved = selectionWithBusiness("racing", GENERATION_A, "alphafrog.skill");
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(context("racing", GENERATION_A));
        when(bindings.savedPromptSelection("root-1")).thenReturn(selectionNode(saved));
        when(runs.findById("root-1")).thenReturn(rootRun("", Map.of("prompt_business_name", "alphafrog.skill")));
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader());

        PromptRunSelection prepared = coordinator.ensurePrepared(context("racing", GENERATION_A));

        assertEquals("alphafrog.skill", prepared.racingSelection().getOrigin().getBusinessName());
        verify(prompts, never()).resolveSelection(any());
    }

    private AgentRun rootRun(String experimentId, Map<String, String> extraTopLevel) {
        AgentRun run = rootRun(experimentId);
        ObjectNode ext;
        try {
            ext = (ObjectNode) json.readTree(run.getExt());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        extraTopLevel.forEach(ext::put);
        run.setExt(ext.toString());
        return run;
    }

    private AgentRun rootRunWithAppliedBusiness(String businessName) {
        AgentRun run = rootRun("");
        ObjectNode ext;
        try {
            ext = (ObjectNode) json.readTree(run.getExt());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        ext.putObject("form_experiment").putObject("applied").put("promptBusinessName", businessName);
        run.setExt(ext.toString());
        return run;
    }

    private static PromptSelection selectionWithBusiness(String deploymentId, String generationId, String businessName) {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setSelectionId("sel-1").setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(1)))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName(businessName).setDefaultRevision(1)
                        .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)))
                .build();
    }

    private static PromptOverlayLoader overlayLoader() {
        PromptOverlayLoader loader = mock(PromptOverlayLoader.class);
        when(loader.snapshotForRun(any(), any())).thenAnswer(call ->
                FrozenPromptOverlay.empty(call.getArgument(0), call.getArgument(1)));
        return loader;
    }

    private JsonNode selectionNode(PromptSelection selection) {
        return json.valueToTree(PromptRunSelection.fromRacing(selection, DATE).toExtMap());
    }

    private AgentRun rootRun(String experimentId) {
        AgentRun run = new AgentRun();
        run.setId("root-1");
        ObjectNode ext = json.createObjectNode();
        ext.put(PromptSelectionCoordinator.REFERENCE_DATE_FIELD, DATE.toString());
        if (!experimentId.isEmpty()) {
            ext.put(PromptSelectionCoordinator.EXPERIMENT_ID_FIELD, experimentId);
        }
        run.setExt(ext.toString());
        return run;
    }

    private static RuntimeCallContext context(String deploymentId, String generationId) {
        return RuntimeCallContext.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setCurrentRunId("root-1").setOperationId("prepare:root-1")
                .setCallerGenerationId(generationId).build();
    }

    private static PromptSelection selection(String deploymentId, String generationId) {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setSelectionId("sel-1").setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(1)))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME).setDefaultRevision(1)
                        .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)))
                .build();
    }

    private static PromptSelection laneExperimentSelection(String deploymentId, String generationId) {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setSelectionId("sel-1").setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(1)))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME).setDefaultRevision(0)
                        .setExperiment(PromptExperimentSource.newBuilder().setExperimentId("lane-exp-1")
                                .setAssignmentId("assign-1")
                                .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.EXPERIMENT)
                                        .setConfigurationScopeInstanceId("platform-1")
                                        .setConfigurationVersion(1).setCandidateId("cand-1"))))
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
}

package world.willfrog.agent.platform.prompt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.backtest.BacktestSceneCapabilityComposer;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.ExperimentRunBindingStore;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.PromptOverlayLoader;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClient;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class PromptSelectionCoordinatorBacktestOverlayTest {

    private static final String GENERATION = "gen-" + "a".repeat(64);
    private static final LocalDate DATE = LocalDate.of(2026, 11, 29);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void ensurePreparedMergesFiveBacktestClasspathFragmentsIntoEmptyOverlay() {
        PromptSelection resolved = selection();
        RacingPromptClient prompts = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        PromptOverlayLoader overlayLoader = mock(PromptOverlayLoader.class);
        when(bindings.saved("root-1")).thenReturn(context());
        when(bindings.savedPromptSelection("root-1")).thenReturn(null);
        when(runs.findById("root-1")).thenReturn(rootRunWithBacktestScenario());
        when(prompts.resolveSelection(any())).thenReturn(resolved);
        when(overlayLoader.snapshotForRun(any(), any())).thenReturn(FrozenPromptOverlay.empty("beta", "platform-1"));
        PromptSelectionCoordinator coordinator = new PromptSelectionCoordinator(
                prompts, bindings, runs, json, overlayLoader);

        coordinator.ensurePrepared(context());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(bindings).confirmFrozenPromptOverlay(any(), captor.capture());
        Map<String, Object> freezeMap = captor.getValue();
        assertEquals(0, freezeMap.get("overlayRevision"));
        assertEquals("beta", freezeMap.get("environment"));
        assertEquals("platform-1", freezeMap.get("scopeInstanceId"));
        @SuppressWarnings("unchecked")
        Map<String, String> promptsMap = (Map<String, String>) freezeMap.get("prompts");
        assertNotNull(promptsMap);
        for (String fragment : BacktestSceneCapabilityComposer.PROMPT_FRAGMENTS) {
            String text = promptsMap.get(fragment);
            assertNotNull(text, fragment);
            assertFalse(text.isBlank(), fragment);
            if ("workflowFinalSystemPrompt".equals(fragment)) {
                assertTrue(text.contains("[Stage: FINAL_ANSWER]"), fragment);
                assertTrue(text.contains("本阶段没有工具"), fragment);
                assertFalse(text.contains("executePython"), fragment);
                assertFalse(text.contains("abort_lot_size_violation"), fragment);
            } else {
                assertTrue(text.contains("规则分仓回测必须遵守的规则"), fragment);
                assertTrue(text.contains("from af_backtest_ledger import BacktestLedger"), fragment);
                assertTrue(text.contains("ledger = BacktestLedger()"), fragment);
                assertTrue(text.contains("ledger.abort_lot_size_violation"), fragment);
            }
        }
        assertTrue(promptsMap.get("planningStrategyStage").contains("{{toolCapabilities}}"));
        assertTrue(promptsMap.get("planningStrategyStage").contains("{{strategyMaxDetailLength}}"));
        assertTrue(promptsMap.get("planningStrategyStage").contains("{{toolWhitelist}}"));
        assertTrue(promptsMap.get("planningStrategyStage").contains("{{maxTodos}}"));
        assertTrue(promptsMap.get("planningTodosStage").contains("{{mode}}"));
        assertTrue(promptsMap.get("planningTodosStage").contains("{{detail}}"));
        assertTrue(promptsMap.get("planningTodosStage").contains("{{modeGuidance}}"));
        assertTrue(promptsMap.get("planningTodosStage").contains("{{toolWhitelist}}"));
        assertTrue(promptsMap.get("planningTodosStage").contains("{{maxTodos}}"));
        assertTrue(promptsMap.get("planningStrategyStage").contains("LINEAR"));
    }

    @Test
    void mergeHelperKeepsOverlayMetadataAndFillsBlankFragments() {
        FrozenPromptOverlay empty = new FrozenPromptOverlay(7, "digest-1", "beta", "platform-1", Map.of());
        FrozenPromptOverlay merged = PromptSelectionCoordinator.mergePortfolioRuleBacktestPrompts(empty);
        assertEquals(7, merged.overlayRevision());
        assertEquals("digest-1", merged.valueSourceJson());
        assertEquals("beta", merged.environment());
        assertEquals("platform-1", merged.scopeInstanceId());
        for (String fragment : BacktestSceneCapabilityComposer.PROMPT_FRAGMENTS) {
            assertFalse(merged.text(fragment) == null || merged.text(fragment).isBlank(), fragment);
        }
    }

    private AgentRun rootRunWithBacktestScenario() {
        AgentRun run = new AgentRun();
        run.setId("root-1");
        ObjectNode ext = json.createObjectNode();
        ext.put(PromptSelectionCoordinator.REFERENCE_DATE_FIELD, DATE.toString());
        ext.put("context_json", "{\"scenario\":\"portfolio_rule_backtest\",\"readOnlyBacktest\":true}");
        run.setExt(ext.toString());
        return run;
    }

    private static RuntimeCallContext context() {
        return RuntimeCallContext.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", "racing", GENERATION))
                .setCurrentRunId("root-1").setOperationId("prepare:root-1")
                .setCallerGenerationId(GENERATION).build();
    }

    private static PromptSelection selection() {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", "racing", GENERATION))
                .setSelectionId("sel-1").setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(1)))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME).setDefaultRevision(1)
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
}

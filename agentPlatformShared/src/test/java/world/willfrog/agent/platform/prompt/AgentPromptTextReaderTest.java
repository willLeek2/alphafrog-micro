package world.willfrog.agent.platform.prompt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.ExperimentRunContextFactory;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptSetReader;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptBodyType;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionBody;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class AgentPromptTextReaderTest {
    private static final String GENERATION_A = "gen-" + "a".repeat(64);
    private static final String GENERATION_B = "gen-" + "b".repeat(64);
    private static final LocalDate DATE = LocalDate.of(2026, 11, 29);
    private final ObjectMapper json = new ObjectMapper();

    @AfterEach
    void clearContext() {
        AgentContext.clear();
    }

    @Test
    void currentAcceptsSavedSelectionWhenDeploymentAndGenerationDiffer() {
        AgentContext.setRunId("root-1");
        PromptSelection saved = selection("racing-old", GENERATION_B);
        ExperimentRunContextFactory contexts = mock(ExperimentRunContextFactory.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(contexts.current(eq("root-1"), any())).thenReturn(context("racing", GENERATION_A));
        when(runs.findById("root-1")).thenReturn(rootRun(saved));
        AgentPromptTextReader reader = new AgentPromptTextReader(contexts, runs, json,
                mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline")));
        AgentPromptTextReader.RootPrompts root = reader.current();
        assertEquals(DATE, root.referenceDate());
        assertEquals("sel-1", root.selection().racingSelection().getSelectionId());
        assertEquals("racing-old", root.selection().racingSelection().getTarget().getTargetDeploymentId());
        assertNull(root.frozenOverlay());
    }

    @Test
    void readMergesFrozenOverlayOverRacingCollection() {
        AgentContext.setRunId("root-1");
        PromptSelection saved = selection("racing", GENERATION_A);
        ExperimentRunContextFactory contexts = mock(ExperimentRunContextFactory.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(contexts.current(eq("root-1"), any())).thenReturn(context("racing", GENERATION_A));
        when(runs.findById("root-1")).thenReturn(rootRun(saved, "覆盖后的全局指令"));
        RacingPromptSetReader remote = mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline"));
        PromptVersionBody racing = new PromptVersionBody(
                new PromptVersionSource("beta", "platform-1", "agentRunSystemPrompt", 1,
                        "agentRunSystemPrompt", "sel-1", null, null,
                        PromptSelectionCoordinator.SELECTION_KEY, null, "agentRunSystemPrompt", null),
                PromptBodyType.FIXED, "集合里的全局指令", List.of());
        when(remote.readFragments(any(), any(), any())).thenReturn(Map.of("agentRunSystemPrompt", racing));
        AgentPromptTextReader reader = new AgentPromptTextReader(contexts, runs, json, remote);

        AgentPromptTextReader.RootPrompts root = reader.current();
        Map<String, PromptVersionBody> bodies = reader.read(root, Map.of("agentRunSystemPrompt", "agentRunSystemPrompt"));

        assertEquals("覆盖后的全局指令", bodies.get("agentRunSystemPrompt").body());
        assertEquals("agentRunSystemPrompt",
                bodies.get("agentRunSystemPrompt").source().promptId());
        assertEquals("sel-1", bodies.get("agentRunSystemPrompt").source().selectionId());
        assertEquals(PromptSelectionCoordinator.SELECTION_KEY,
                bodies.get("agentRunSystemPrompt").source().selectionKey());
    }

    @Test
    void currentRejectsEnvironmentMismatch() {
        AgentContext.setRunId("root-1");
        PromptSelection saved = selection("racing", GENERATION_A);
        ExperimentRunContextFactory contexts = mock(ExperimentRunContextFactory.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(contexts.current(eq("root-1"), any())).thenReturn(context("racing", GENERATION_A).toBuilder()
                .setTarget(target("prod", "platform-1", "main-beta", "racing", GENERATION_A)).build());
        when(runs.findById("root-1")).thenReturn(rootRun(saved));
        AgentPromptTextReader reader = new AgentPromptTextReader(contexts, runs, json,
                mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline")));
        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class, reader::current);
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("正文选择与原根绑定不一致", failure.reason());
    }

    @Test
    void currentAcceptsSavedSelectionWithDynamicBusinessNameFromRootExt() {
        AgentContext.setRunId("root-1");
        PromptSelection saved = selectionWithBusiness("alphafrog.skill");
        ExperimentRunContextFactory contexts = mock(ExperimentRunContextFactory.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(contexts.current(eq("root-1"), any())).thenReturn(context("racing", GENERATION_A));
        when(runs.findById("root-1")).thenReturn(rootRun(saved, null, "alphafrog.skill"));
        AgentPromptTextReader reader = new AgentPromptTextReader(contexts, runs, json,
                mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline")));

        AgentPromptTextReader.RootPrompts root = reader.current();

        assertEquals("alphafrog.skill", root.selection().racingSelection().getOrigin().getBusinessName());
    }

    @Test
    void currentRejectsSavedSelectionWhenRootBusinessNameDiffers() {
        AgentContext.setRunId("root-1");
        PromptSelection saved = selectionWithBusiness("alphafrog.skill");
        ExperimentRunContextFactory contexts = mock(ExperimentRunContextFactory.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(contexts.current(eq("root-1"), any())).thenReturn(context("racing", GENERATION_A));
        when(runs.findById("root-1")).thenReturn(rootRun(saved, null, "other.biz"));
        AgentPromptTextReader reader = new AgentPromptTextReader(contexts, runs, json,
                mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline")));

        ModelSendBlockedException failure = assertThrows(ModelSendBlockedException.class, reader::current);

        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, failure.code());
        assertEquals("正文选择与原根绑定不一致", failure.reason());
    }

    private static PromptSelection selectionWithBusiness(String businessName) {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", "racing", GENERATION_A))
                .setSelectionId("sel-1").setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(1)))
                .setOrigin(PromptSelectionOrigin.newBuilder().setSourceScope(scope)
                        .setBusinessName(businessName).setDefaultRevision(1)
                        .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)))
                .build();
    }

    private AgentRun rootRun(PromptSelection selection, String overlayText, String promptBusinessName) {
        AgentRun run = rootRun(selection, overlayText);
        ObjectNode ext;
        try {
            ext = (ObjectNode) json.readTree(run.getExt());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        if (promptBusinessName != null) {
            ext.put("prompt_business_name", promptBusinessName);
        }
        run.setExt(ext.toString());
        return run;
    }

    private AgentRun rootRun(PromptSelection selection) {
        return rootRun(selection, null);
    }

    private AgentRun rootRun(PromptSelection selection, String overlayText) {
        AgentRun run = new AgentRun();
        run.setId("root-1");
        ObjectNode ext = json.createObjectNode();
        ext.set("prompt_selection", json.valueToTree(PromptRunSelection.fromRacing(selection, DATE).toExtMap()));
        ext.put(PromptSelectionCoordinator.REFERENCE_DATE_FIELD, DATE.toString());
        if (overlayText != null) {
            FrozenPromptOverlay freeze = FrozenPromptOverlay.capture(
                    1, "{\"formatVersion\":1,\"prompts\":{\"agentRunSystemPrompt\":\"" + overlayText + "\"}}",
                    "beta", "platform-1", Map.of("agentRunSystemPrompt", overlayText));
            ext.set(FrozenPromptOverlay.EXT_KEY, json.valueToTree(freeze.toExtMap()));
        }
        run.setExt(ext.toString());
        return run;
    }

    private static RuntimeCallContext context(String deploymentId, String generationId) {
        return RuntimeCallContext.newBuilder().setRoot(root())
                .setTarget(target("beta", "platform-1", "main-beta", deploymentId, generationId))
                .setCurrentRunId("root-1").setOperationId("prompt-read:test")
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

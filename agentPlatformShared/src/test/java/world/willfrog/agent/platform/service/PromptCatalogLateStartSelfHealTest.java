package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.ExperimentRunBindingStore;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.prompt.PromptRunSelection;
import world.willfrog.agent.platform.prompt.PromptSelectionCoordinator;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.alphafrogmicro.common.racing.RacingClientSettings;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptClient;
import world.willfrog.alphafrogmicro.common.racing.RacingPromptSetReader;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.racing.idl.GetPromptSetDefaultRequest;
import world.willfrog.racing.idl.PromptScope;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSelectionOrigin;
import world.willfrog.racing.idl.PromptSetDefault;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptTargetRef;
import world.willfrog.racing.idl.ResolvePromptSelectionRequest;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.TargetIdentity;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * 实验平台晚于智能体启动时的同进程自愈：覆盖文档已在内存里、平台不可达时初始化不抛错，
 * 对外工具目录映射为 {@code PROMPT_SOURCE_MISSING}，新根运行准备映射为 {@code PROMPT_UNREADABLE}；
 * 平台恢复后不重建组件，一次 {@code refresh()} 后目录、覆盖与新根准备恢复。
 *
 * <p>{@code GET /api/agent/tools} 经 {@code LangchainToolCatalogService.listToolMessages}
 * 调用 {@link ToolDescriptionTexts#require(String)}，本用例直接走同一入口。</p>
 */
class PromptCatalogLateStartSelfHealTest {

    private static final String GENERATION = "gen-" + "a".repeat(64);
    private static final LocalDate DATE = LocalDate.of(2026, 12, 11);
    private static final String PROMPT_OVERLAY_MARK = "LATE_START_PROMPT_OVERLAY";
    private static final String TOOL_OVERLAY_MARK = "LATE_START_TOOL_OVERLAY";

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicBoolean platformReachable = new AtomicBoolean(false);
    private NacosMemoryConfigs memory;

    @BeforeEach
    void simulateDeletedClasspathPrompts() {
        PromptAuthority.installSharedTestingLoader(path -> {
            throw new PromptConfigurationException(
                    "authority_missing_or_blank", "运行时程序包没有提示词文件: " + path);
        });
    }

    @AfterEach
    void restoreSharedAuthority() {
        ProcessDefaultPromptCatalog.detachForTesting();
        PromptAuthority.installSharedTestingLoader(PromptBatchBodies::loadResource);
        PromptAuthority.shared().clearOverlay();
        if (memory != null) {
            memory.remove(PromptOverlayLoader.DATA_ID);
        }
    }

    @Test
    void lateStart_preloadedOverlaySurvivesUnreachablePlatformAndHealsOnRefreshWithoutRebuild() throws Exception {
        memory = new NacosMemoryConfigs();
        memory.put(PromptOverlayLoader.DATA_ID, overlayJson().getBytes(StandardCharsets.UTF_8));

        RacingPromptClient client = mock(RacingPromptClient.class, withSettings().mockMaker("mock-maker-inline"));
        RacingPromptSetReader reader = mock(RacingPromptSetReader.class, withSettings().mockMaker("mock-maker-inline"));
        stubPlatform(client, reader);

        PromptOverlayLoader overlayLoader = newOverlayLoader();
        ProcessDefaultPromptCatalog catalog = new ProcessDefaultPromptCatalog(
                client, reader, new RacingClientSettings(completeSettings()::get), overlayLoader);
        PromptSelectionCoordinator coordinator = newCoordinator(client, overlayLoader);
        RuntimeCallContext newRoot = newRootContext();

        assertDoesNotThrow(catalog::load, "平台不可达时进程默认集合初始化不得抛错");
        assertDoesNotThrow(overlayLoader::load, "覆盖文档已预置且平台不可达时覆盖加载不得让进程退出");
        assertFalse(catalog.loaded());
        assertFalse(overlayLoader.current().applied(), "从未成功读到默认集合时覆盖应暂缓生效");
        assertTrue(overlayLoader.overlayReloadFailureCount() >= 1);

        ModelSendBlockedException toolsDown = assertThrows(
                ModelSendBlockedException.class, () -> ToolDescriptionTexts.require("executePython"));
        assertEquals(ModelSendBlocked.PROMPT_SOURCE_MISSING, toolsDown.code());

        ModelSendBlockedException rootDown = assertThrows(
                ModelSendBlockedException.class, () -> coordinator.ensurePrepared(newRoot));
        assertEquals(ModelSendBlocked.PROMPT_UNREADABLE, rootDown.code());
        assertEquals("根运行提示词选择或本地保存尚未确认", rootDown.reason());

        @SuppressWarnings("unchecked")
        AtomicReference<ProcessDefaultPromptCatalog> attachedCatalog =
                (AtomicReference<ProcessDefaultPromptCatalog>) ReflectionTestUtils.getField(
                        ProcessDefaultPromptCatalog.class, "INSTANCE");
        assertNotNull(attachedCatalog);
        assertSame(catalog, attachedCatalog.get(), "平台不可达阶段登记的进程目录必须是当前实例");
        PromptAuthority authorityBeforeRefresh = PromptAuthority.shared();
        Object catalogOverlayBeforeRefresh = ReflectionTestUtils.getField(catalog, "overlayLoader");
        Object coordinatorOverlayBeforeRefresh = ReflectionTestUtils.getField(coordinator, "overlayLoader");
        assertSame(overlayLoader, catalogOverlayBeforeRefresh);
        assertSame(overlayLoader, coordinatorOverlayBeforeRefresh);

        platformReachable.set(true);
        catalog.refresh();
        overlayLoader.refresh();

        assertSame(catalog, attachedCatalog.get(), "refresh 之后不得换成新的进程目录实例");
        assertSame(authorityBeforeRefresh, PromptAuthority.shared(), "refresh 之后不得重建 PromptAuthority");
        assertSame(overlayLoader, ReflectionTestUtils.getField(catalog, "overlayLoader"),
                "refresh 之后进程目录持有的覆盖加载器必须仍是同一实例");
        assertSame(overlayLoader, ReflectionTestUtils.getField(coordinator, "overlayLoader"),
                "refresh 之后选择协调器持有的覆盖加载器必须仍是同一实例");

        assertTrue(catalog.loaded());
        assertTrue(overlayLoader.current().applied());
        assertTrue(PromptAuthority.shared().prompts().getAgentRunSystemPrompt().endsWith(PROMPT_OVERLAY_MARK));
        assertTrue(ToolDescriptionTexts.require("executePython").endsWith(TOOL_OVERLAY_MARK));

        PromptRunSelection prepared = coordinator.ensurePrepared(newRoot);
        assertEquals("sel-late-start", prepared.racingSelection().getSelectionId());
        assertEquals(3, prepared.racingSelection().getSelectedTarget().getPromptSetVersion().getVersion());
    }

    private void stubPlatform(RacingPromptClient client, RacingPromptSetReader reader) {
        PromptSetVersionRef version = PromptSetVersionRef.newBuilder()
                .setScope(PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1"))
                .setPromptSetId("set-1").setVersion(3).build();
        when(client.getSetDefault(any(GetPromptSetDefaultRequest.class))).thenAnswer(invocation -> {
            requirePlatform();
            return PromptSetDefault.newBuilder()
                    .setScope(version.getScope())
                    .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME)
                    .setVersion(version)
                    .setRevision(2)
                    .build();
        });
        when(reader.readMemberBodies(any(), any())).thenAnswer(invocation -> {
            requirePlatform();
            return PromptBatchBodies.members();
        });
        when(client.resolveSelection(any(ResolvePromptSelectionRequest.class))).thenAnswer(invocation -> {
            requirePlatform();
            return resolvedSelection();
        });
    }

    private void requirePlatform() {
        if (!platformReachable.get()) {
            throw RacingCallException.failure("UNAVAILABLE", "platform down");
        }
    }

    private PromptOverlayLoader newOverlayLoader() {
        PromptOverlayLoader loader = new PromptOverlayLoader(json);
        ReflectionTestUtils.setField(loader, "nacosMemoryConfigs", memory);
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        ReflectionTestUtils.setField(loader, "overlayFile", "");
        return loader;
    }

    private PromptSelectionCoordinator newCoordinator(RacingPromptClient client, PromptOverlayLoader overlayLoader) {
        ExperimentRunBindingStore bindings = mock(ExperimentRunBindingStore.class,
                withSettings().mockMaker("mock-maker-inline"));
        AgentRunMapper runs = mock(AgentRunMapper.class);
        when(bindings.saved("root-1")).thenReturn(newRootContext());
        when(bindings.savedPromptSelection("root-1")).thenReturn(null);
        when(runs.findById("root-1")).thenReturn(rootRun());
        return new PromptSelectionCoordinator(client, bindings, runs, json, overlayLoader);
    }

    private String overlayJson() throws Exception {
        ObjectNode root = json.createObjectNode();
        root.put("formatVersion", 1);
        root.putObject("prompts")
                .put("agentRunSystemPrompt", PromptBatchBodies.body("agentRunSystemPrompt") + "\n" + PROMPT_OVERLAY_MARK);
        root.putObject("toolDescriptions")
                .put("executePython", PromptBatchBodies.body("tool.description.executePython") + "\n" + TOOL_OVERLAY_MARK);
        return json.writeValueAsString(root);
    }

    private AgentRun rootRun() {
        AgentRun run = new AgentRun();
        run.setId("root-1");
        ObjectNode ext = json.createObjectNode();
        ext.put(PromptSelectionCoordinator.REFERENCE_DATE_FIELD, DATE.toString());
        run.setExt(ext.toString());
        return run;
    }

    private static RuntimeCallContext newRootContext() {
        return RuntimeCallContext.newBuilder()
                .setRoot(root())
                .setTarget(target())
                .setCurrentRunId("root-1")
                .setOperationId("prepare:root-1")
                .setCallerGenerationId(GENERATION)
                .build();
    }

    private static PromptSelection resolvedSelection() {
        PromptScope scope = PromptScope.newBuilder().setEnvironment("beta").setScopeInstanceId("platform-1").build();
        return PromptSelection.newBuilder()
                .setRoot(root())
                .setTarget(target())
                .setSelectionId("sel-late-start")
                .setSelectionKey(PromptSelectionCoordinator.SELECTION_KEY)
                .setSelectedTarget(PromptTargetRef.newBuilder().setPromptSetVersion(
                        PromptSetVersionRef.newBuilder().setScope(scope).setPromptSetId("set-1").setVersion(3)))
                .setOrigin(PromptSelectionOrigin.newBuilder()
                        .setSourceScope(scope)
                        .setBusinessName(PromptSelectionCoordinator.BUSINESS_NAME)
                        .setDefaultRevision(1)
                        .setValueSource(ValueSource.newBuilder().setKind(ValueSourceKind.ORDINARY_DEFAULT)))
                .build();
    }

    private static RootIdentity root() {
        return RootIdentity.newBuilder()
                .setOwnerNamespace("alphafrog")
                .setOwnerKind("agent_run")
                .setOwnerScopeInstanceId("lane-1")
                .setOwnerRouteTag("main-beta")
                .setRootId("root-1")
                .build();
    }

    private static TargetIdentity target() {
        return TargetIdentity.newBuilder()
                .setEnvironment("beta")
                .setTargetScopeInstanceId("platform-1")
                .setTargetRouteTag("main-beta")
                .setTargetDeploymentId("racing")
                .setExpectedTargetGenerationId(GENERATION)
                .build();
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

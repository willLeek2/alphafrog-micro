package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.prompt.FrozenPromptOverlay;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalConfigWrittenEvent;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 覆盖文档文件加载器：应用、热更新、缺失回落、坏文档拒绝且保持当前生效版本。 */
class PromptOverlayLoaderTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final PromptAuthority authority = PromptAuthority.shared();
    private NacosMemoryConfigs memory;

    @BeforeEach
    void installTestingAuthority() {
        PromptAuthorityTestingExtension.install();
    }

    @AfterEach
    void cleanUp() {
        PromptAuthorityTestingExtension.install();
        authority.clearOverlay();
        if (memory != null) {
            memory.remove(PromptOverlayLoader.DATA_ID);
        }
    }

    private PromptOverlayLoader newLoader(String overlayFile) {
        PromptOverlayLoader loader = new PromptOverlayLoader(mapper);
        memory = new NacosMemoryConfigs();
        ReflectionTestUtils.setField(loader, "overlayFile", overlayFile);
        ReflectionTestUtils.setField(loader, "nacosMemoryConfigs", memory);
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        return loader;
    }

    private String overlayJson(String promptSuffix, String toolSuffix) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode root = mapper.createObjectNode();
        root.put("formatVersion", 1);
        root.put("baseBundleDigest", authority.baseBundleDigest());
        if (promptSuffix != null) {
            root.putObject("prompts")
                    .put("agentRunSystemPrompt", authority.prompts().getAgentRunSystemPrompt() + promptSuffix);
        }
        if (toolSuffix != null) {
            root.putObject("toolDescriptions")
                    .put("searchWeb", authority.requireToolDescription("searchWeb") + toolSuffix);
        }
        return mapper.writeValueAsString(root);
    }

    @Test
    void load_shouldFailWhenNacosEnabledButMemoryConfigsMissing() {
        PromptOverlayLoader loader = new PromptOverlayLoader(mapper);
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);

        IllegalStateException ex = assertThrows(IllegalStateException.class, loader::load);
        assertTrue(ex.getMessage().contains("NacosMemoryConfigs"));
    }

    @Test
    void loadAppliesOverlayFromFile() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, overlayJson("\n第一版覆盖", null), StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());

        loader.load();

        assertTrue(loader.current().applied());
        assertTrue(authority.prompts().getAgentRunSystemPrompt().endsWith("第一版覆盖"));
        assertEquals(1, loader.overlayRevision());
        assertEquals(1, loader.current().promptEntries());
        assertEquals(0, loader.current().toolDescriptionEntries());
        assertEquals(authority.bundleDigest(), loader.current().effectiveBundleDigest());
        assertEquals(authority.baseBundleDigest(), loader.current().baseBundleDigest());
    }

    @Test
    void loadAppliesToolDescriptionOverlay() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, overlayJson(null, " 工具说明覆盖"), StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());

        loader.load();

        assertTrue(loader.current().applied());
        assertTrue(authority.requireToolDescription("searchWeb").endsWith("工具说明覆盖"));
        assertEquals(1, loader.current().toolDescriptionEntries());
    }

    @Test
    void missingFileKeepsDefaultVersion() {
        PromptOverlayLoader loader = newLoader(tempDir.resolve("absent.json").toString());

        loader.load();

        assertFalse(loader.current().applied());
        assertEquals(authority.baseBundleDigest(), authority.bundleDigest());
    }

    @Test
    void missingFileDoesNotReadClasspathWhenProcessBaseAbsent() {
        PromptAuthority.installSharedTestingLoader(resource -> null);
        PromptOverlayLoader loader = newLoader(tempDir.resolve("absent.json").toString());

        loader.load();

        assertFalse(loader.current().applied());
        assertFalse(authority.hasLoadedBase());
    }

    @Test
    void deletedFileFallsBackToDefaultVersion() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, overlayJson("\n会被撤下的覆盖", null), StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());
        loader.load();
        assertTrue(loader.current().applied());

        Files.delete(file);
        loader.load();

        assertFalse(loader.current().applied());
        assertEquals(authority.baseBundleDigest(), authority.bundleDigest());
        assertFalse(authority.prompts().getAgentRunSystemPrompt().endsWith("会被撤下的覆盖"));
    }

    @Test
    void reloadPicksUpUpdatedDocument() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, overlayJson("\n第一版覆盖", null), StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());
        loader.load();

        Files.writeString(file, overlayJson("\n第二版覆盖", null), StandardCharsets.UTF_8);
        loader.load();

        assertTrue(authority.prompts().getAgentRunSystemPrompt().endsWith("第二版覆盖"));
        assertTrue(loader.current().applied());
    }

    @Test
    void invalidDocumentIsRejectedAndCurrentEffectiveRetained() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, overlayJson("\n有效第一版", null), StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());
        loader.load();
        assertTrue(loader.current().applied());

        Files.writeString(file, "{\"formatVersion\": 1, \"prompts\": {\"noSuchField\": \"x\"}}", StandardCharsets.UTF_8);
        touch(file, 1_000);
        loader.load();

        assertTrue(authority.prompts().getAgentRunSystemPrompt().endsWith("有效第一版"));
        assertEquals(1L, loader.overlayReloadFailureCount());

        // 没有内存正文时 refresh 回落默认版本且不再读盘；换一份坏文档写入内存后失败计数增加。
        loader.refresh();
        loader.refresh();
        assertEquals(1L, loader.overlayReloadFailureCount());
        memory.put(PromptOverlayLoader.DATA_ID,
                "{\"formatVersion\": 1, \"prompts\": {\"anotherBadField\": \"y\"}}".getBytes(StandardCharsets.UTF_8));
        loader.refresh();
        assertEquals(2L, loader.overlayReloadFailureCount());
    }

    @Test
    void refreshAppliesInMemoryNacosBytes() throws Exception {
        PromptOverlayLoader loader = newLoader(tempDir.resolve("unused.json").toString());
        memory.put(PromptOverlayLoader.DATA_ID,
                overlayJson("\n内存覆盖", null).getBytes(StandardCharsets.UTF_8));

        loader.refresh();

        assertTrue(loader.current().applied());
        assertTrue(authority.prompts().getAgentRunSystemPrompt().endsWith("内存覆盖"));
        assertEquals(1, loader.overlayRevision());
    }

    @Test
    void refreshUnchangedMemoryBytesStillReportsWithoutBumpingRevision() throws Exception {
        PromptOverlayLoader loader = newLoader(tempDir.resolve("unused.json").toString());
        ValueOperations<String, String> ops = attachReporter(loader);
        byte[] payload = overlayJson("\n稳态覆盖", null).getBytes(StandardCharsets.UTF_8);
        memory.put(PromptOverlayLoader.DATA_ID, payload);

        loader.refresh();
        loader.refresh();

        assertTrue(loader.current().applied());
        assertEquals(1, loader.overlayRevision());
        verify(ops, times(2)).set(
                eq("config:state:agent-platform:pod-1:agent-prompt-overlay.json"),
                anyString(),
                eq(Duration.ofSeconds(30)));
    }

    @Test
    void memoryBranchShouldReportMemorySourcePathInStateKey() throws Exception {
        PromptOverlayLoader loader = newLoader(tempDir.resolve("unused.json").toString());
        ValueOperations<String, String> ops = attachReporter(loader);
        memory.put(PromptOverlayLoader.DATA_ID,
                overlayJson("\n内存覆盖", null).getBytes(StandardCharsets.UTF_8));

        loader.refresh();

        assertTrue(loader.current().applied());
        verify(ops).set(
                eq("config:state:agent-platform:pod-1:agent-prompt-overlay.json"),
                argThat(value -> value.contains(
                        "\"configPath\":\"nacos-memory:agent-prompt-overlay.json\"")),
                eq(Duration.ofSeconds(30)));
    }

    @Test
    void unchangedMemoryBytesShouldReplacePreviousFileSourcePathInStateKey() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        byte[] payload = overlayJson("\n同一份覆盖", null).getBytes(StandardCharsets.UTF_8);
        Files.write(file, payload);
        PromptOverlayLoader loader = newLoader(file.toString());
        ValueOperations<String, String> ops = attachReporter(loader);

        // 先由文件分支应用，状态键里的来源是文件路径。
        loader.load();
        assertTrue(loader.current().applied());

        // 内存出现同一份字节时走「内容未变」分支，状态键仍必须改报内存来源标识。
        memory.put(PromptOverlayLoader.DATA_ID, payload);
        loader.refresh();

        verify(ops).set(
                eq("config:state:agent-platform:pod-1:agent-prompt-overlay.json"),
                argThat(value -> value.contains(
                        "\"configPath\":\"nacos-memory:agent-prompt-overlay.json\"")),
                eq(Duration.ofSeconds(30)));
    }

    @Test
    void refreshFallsBackToDefaultWhenMemoryCleared() throws Exception {
        PromptOverlayLoader loader = newLoader(tempDir.resolve("unused.json").toString());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        memory.put(PromptOverlayLoader.DATA_ID,
                overlayJson("\n会被清空的覆盖", null).getBytes(StandardCharsets.UTF_8));
        loader.refresh();
        assertTrue(loader.current().applied());
        assertEquals(1, loader.overlayRevision());

        memory.remove(PromptOverlayLoader.DATA_ID);
        loader.refresh();

        assertFalse(loader.current().applied());
        assertEquals(0, loader.overlayRevision());
        assertEquals(authority.baseBundleDigest(), authority.bundleDigest());
        assertFalse(authority.prompts().getAgentRunSystemPrompt().endsWith("会被清空的覆盖"));
    }

    @Test
    void snapshotTakenBeforeMemoryClearSurvivesFallback() throws Exception {
        PromptOverlayLoader loader = newLoader(tempDir.resolve("unused.json").toString());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        memory.put(PromptOverlayLoader.DATA_ID,
                overlayJson("\n冻结后仍应保留", null).getBytes(StandardCharsets.UTF_8));
        loader.refresh();
        FrozenPromptOverlay frozen = loader.snapshotForRun("test", "run-1");
        String frozenText = frozen.text("agentRunSystemPrompt");
        assertTrue(frozenText.endsWith("冻结后仍应保留"));
        assertEquals(1, frozen.overlayRevision());

        memory.remove(PromptOverlayLoader.DATA_ID);
        loader.refresh();

        assertFalse(loader.current().applied());
        assertEquals(0, loader.overlayRevision());
        assertFalse(authority.prompts().getAgentRunSystemPrompt().endsWith("冻结后仍应保留"));
        assertEquals(frozenText, frozen.text("agentRunSystemPrompt"));
        assertEquals(1, frozen.overlayRevision());
        assertFalse(frozen.isEmpty());
    }

    @Test
    void overlayClearedEventFallsBackWithoutRereadingDisk() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, overlayJson("\n磁盘残留不得生效", null), StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());
        memory.put(PromptOverlayLoader.DATA_ID,
                overlayJson("\n内存覆盖", null).getBytes(StandardCharsets.UTF_8));
        loader.refresh();
        assertTrue(authority.prompts().getAgentRunSystemPrompt().endsWith("内存覆盖"));

        memory.remove(PromptOverlayLoader.DATA_ID);
        loader.onApplicationEvent(new NacosLocalConfigWrittenEvent(
                this, file.toString(), PromptOverlayLoader.DATA_ID, null, "listener"));

        assertFalse(loader.current().applied());
        assertFalse(authority.prompts().getAgentRunSystemPrompt().endsWith("内存覆盖"));
        assertFalse(authority.prompts().getAgentRunSystemPrompt().endsWith("磁盘残留不得生效"));
    }

    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> attachReporter(PromptOverlayLoader loader) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        ReflectionTestUtils.setField(loader, "redisTemplate", redis);
        ReflectionTestUtils.setField(loader, "serviceName", "agent-platform");
        ReflectionTestUtils.setField(loader, "instanceId", "pod-1");
        return ops;
    }

    private static void touch(Path file, long millis) throws Exception {
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                java.time.Instant.now().toEpochMilli() + millis));
    }

    @Test
    void wrongFormatVersionIsRejected() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, "{\"formatVersion\": 2, \"prompts\": {}}", StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());

        loader.load();

        assertFalse(loader.current().applied());
        assertEquals(1L, loader.overlayReloadFailureCount());
    }

    @Test
    void emptyOverlayDocumentKeepsDefaultVersion() throws Exception {
        Path file = tempDir.resolve("agent-prompt-overlay.json");
        Files.writeString(file, "{\"formatVersion\": 1}", StandardCharsets.UTF_8);
        PromptOverlayLoader loader = newLoader(file.toString());

        loader.load();

        assertFalse(loader.current().applied());
        assertEquals(authority.baseBundleDigest(), authority.bundleDigest());
        assertEquals(0L, loader.overlayReloadFailureCount());
    }

    @Test
    void blankPropertyIsNoOp() {
        PromptOverlayLoader loader = newLoader("");

        loader.load();

        assertFalse(loader.current().applied());
        assertEquals(authority.baseBundleDigest(), authority.bundleDigest());
    }

    @Test
    void laneProcess_shouldReadIsolatedCacheAndIgnoreSharedPath() throws Exception {
        Path shared = tempDir.resolve("agent-prompt-overlay.local.json");
        Path isolated = shared.getParent().resolve("stage3-dag-0922.agent-prompt-overlay.local.json");
        Files.writeString(shared, overlayJson("\n主环境覆盖", null), StandardCharsets.UTF_8);
        Files.writeString(isolated, overlayJson("\n泳道覆盖", null), StandardCharsets.UTF_8);

        PromptOverlayLoader loader = newLoader(shared.toString());
        ReflectionTestUtils.setField(loader, "laneTrafficScopeId", "stage3-dag-0922");

        loader.applyNacosWrittenFile(shared.toString());
        assertFalse(loader.current().applied(), "共用路径上的主环境覆盖不得被泳道加载器当成覆盖");
        assertFalse(authority.prompts().getAgentRunSystemPrompt().endsWith("主环境覆盖"));

        loader.applyNacosWrittenFile(isolated.toString());
        assertTrue(loader.current().applied());
        assertTrue(authority.prompts().getAgentRunSystemPrompt().endsWith("泳道覆盖"));
        memory.put(PromptOverlayLoader.DATA_ID, Files.readAllBytes(isolated));
        loader.refresh();
        assertTrue(authority.prompts().getAgentRunSystemPrompt().endsWith("泳道覆盖"));

        Files.delete(isolated);
        memory.remove(PromptOverlayLoader.DATA_ID);
        loader.load();
        assertFalse(loader.current().applied());
        assertFalse(authority.prompts().getAgentRunSystemPrompt().endsWith("泳道覆盖"));
    }
}

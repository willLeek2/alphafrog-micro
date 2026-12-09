package world.willfrog.agent.tools.compaction;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.artifact.RawPayloadLocator;
import world.willfrog.agent.platform.artifact.RunRawRefStore;
import world.willfrog.agent.platform.artifact.ToolOutputReadResult;
import world.willfrog.agent.platform.artifact.ToolOutputRefService;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RereadToolHandlerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void rereadWithoutKeywordShouldAllowLimitBelowFormerMinWindow() throws Exception {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(30000);
        cfg.getTools().getReread().setMaxLimit(30000);
        when(loader.current()).thenReturn(Optional.of(cfg));

        RereadToolHandler handler = configure(new RereadToolHandler(new StubToolOutputRefService(), objectMapper, Optional.of(loader)));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw-ref:1", "", 0, 1000),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals("content", data.get("content"));
    }

    @Test
    void rereadWithKeywordShouldAllowSmallLimit() throws Exception {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(2000);
        cfg.getTools().getReread().setMaxLimit(4000);
        when(loader.current()).thenReturn(Optional.of(cfg));

        RereadToolHandler handler = configure(new RereadToolHandler(new StubToolOutputRefService(), objectMapper, Optional.of(loader)));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw-ref:1", "中证消费", 0, 80),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals("content", data.get("content"));
        assertEquals("中证消费", data.get("keyword"));
    }

    @Test
    void rereadWithoutKeywordShouldUseConfiguredDefaultWhenLimitOmitted() throws Exception {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(2000);
        cfg.getTools().getReread().setMaxLimit(1200);
        when(loader.current()).thenReturn(Optional.of(cfg));

        RereadToolHandler handler = configure(new RereadToolHandler(new StubToolOutputRefService(), objectMapper, Optional.of(loader)));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw-ref:1", null, 0, 0),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
    }

    @Test
    void rereadShouldResolveRunScopedShortRawRef() throws Exception {
        AgentContext.setRunId("run-1");
        AgentContext.setUserId("user-1");
        RereadToolHandler handler = configure(new RereadToolHandler(
                new StubToolOutputRefService(),
                objectMapper,
                Optional.empty(),
                Optional.of(new StubRunRawRefStore())
        ));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw_ref_001", "现金流", 0, 80),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals("short-content", data.get("content"));
    }

    @Test
    void rereadShouldNotRouteMalformedShortRawRefToRunStore() throws Exception {
        AgentContext.setRunId("run-1");
        RunRawRefStore rawRefStore = mock(RunRawRefStore.class);
        RereadToolHandler handler = configure(new RereadToolHandler(
                new StubToolOutputRefService(),
                objectMapper,
                Optional.empty(),
                Optional.of(rawRefStore)
        ));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw_ref_xyz", "现金流", 0, 80),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        verifyNoInteractions(rawRefStore);
    }

    @Test
    void rereadKeywordLimitExceedsKeywordCharLimitShouldReject() throws Exception {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(2000);
        cfg.getTools().getReread().setMaxLimit(4000);
        cfg.getTools().getReread().setKeywordCharLimit(1500);
        when(loader.current()).thenReturn(Optional.of(cfg));

        RereadToolHandler handler = configure(new RereadToolHandler(new StubToolOutputRefService(), objectMapper, Optional.of(loader)));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw-ref:1", "现金流", 0, 3000),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("LIMIT_TOO_LARGE_WITH_KEYWORD", error.get("code"));
    }

    @Test
    void rereadKeywordNoLimitShouldDefaultToKeywordCharLimit() throws Exception {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(2000);
        cfg.getTools().getReread().setKeywordCharLimit(1200);
        when(loader.current()).thenReturn(Optional.of(cfg));

        RereadToolHandler handler = configure(new RereadToolHandler(new StubToolOutputRefService(), objectMapper, Optional.of(loader)));

        // limit=0 → normalized to keywordCharLimit=1200, should pass
        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw-ref:1", "现金流", 0, 0),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
    }

    @Test
    void rereadWithoutKeywordCanReadTruncatedOriginalInOneShot() throws Exception {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(30000);
        cfg.getTools().getReread().setMaxLimit(30000);
        when(loader.current()).thenReturn(Optional.of(cfg));

        String original = "z".repeat(30000);
        ToolOutputRefService refService = mock(ToolOutputRefService.class);
        when(refService.read(any(), any(), eq("raw-ref:truncated"), eq(0), eq(30000), isNull()))
                .thenReturn(ToolOutputReadResult.builder()
                        .content(original)
                        .contentPrompt(world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData(original))
                        .hasMore(false)
                        .nextOffset(30000)
                        .totalLength(30000)
                        .build());

        RereadToolHandler handler = configure(new RereadToolHandler(refService, objectMapper, Optional.of(loader)));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw-ref:truncated", null, 0, 30000),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals(30000, ((String) data.get("content")).length());
        assertEquals(Boolean.FALSE, data.get("hasMore"));
    }

    @Test
    void rereadRangeMax6000WithShortRawRefShouldSucceed() throws Exception {
        AgentContext.setRunId("run-range");
        AgentContext.setUserId("user-range");
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(2000);
        cfg.getTools().getReread().setMaxLimit(6000);
        cfg.getTools().getReread().setRangeMaxLimit(6000);
        when(loader.current()).thenReturn(Optional.of(cfg));

        RunRawRefStore largeStore = mock(RunRawRefStore.class);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6000; i++) sb.append("x");
        when(largeStore.read(eq("run-range"), eq("user-range"), eq("raw_ref_001"), eq(0), eq(6000), isNull()))
                .thenReturn(ToolOutputReadResult.builder()
                        .content(sb.toString())
                        .contentPrompt(world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData(sb.toString()))
                        .hasMore(false).nextOffset(6000).totalLength(6000).build());

        RereadToolHandler handler = configure(new RereadToolHandler(
                new StubToolOutputRefService(), objectMapper, Optional.of(loader), Optional.of(largeStore)));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw_ref_001", null, 0, 6000),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals(6000, ((String) data.get("content")).length());
    }

    @Test
    void rereadNullKeywordCharLimitShouldFallbackToMaxLimit() throws Exception {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(2000);
        cfg.getTools().getReread().setMaxLimit(3000);
        // keywordCharLimit is null → should fallback to maxLimit=3000
        when(loader.current()).thenReturn(Optional.of(cfg));

        RereadToolHandler handler = configure(new RereadToolHandler(new StubToolOutputRefService(), objectMapper, Optional.of(loader)));

        // limit=3500 > maxLimit=3000 → rejected
        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw-ref:1", "现金流", 0, 3500),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
    }

    @Test
    void rereadShouldPropagateRejectionForContextlessRawRef() {
        // 复审修复第②项反测：模型可调用的 reread 工具没有任何绕过归属检查的 fallback——
        // 服务层对无归属上下文的 rawRef 抛 IllegalArgumentException 时，工具层原样抛出，
        // 不吞掉异常、不降级返回内容。
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        AgentLlmProperties cfg = new AgentLlmProperties();
        cfg.getTools().getResult().setMaxStringLength(2000);
        cfg.getTools().getReread().setMaxLimit(4000);
        when(loader.current()).thenReturn(Optional.of(cfg));

        RereadToolHandler handler = configure(new RereadToolHandler(new StubToolOutputRefService(), objectMapper, Optional.of(loader)));

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> handler.reread("raw-ref-contextless", null, 0, 2000));
        assertEquals("rawRef does not belong to current run/user", thrown.getMessage());
    }

    @Test
    void rereadShortRawRefWithWrongUserShouldBeRejected() {
        // 第三轮 MUST-FIX ② 反测：线程态 userId 是别的用户时，短格式 raw_ref 读取必须
        // 在严格归属校验处 fail-closed——工具层原样抛出，不吞异常、不降级返回内容。
        AgentContext.setRunId("run-1");
        AgentContext.setUserId("user-evil");
        RereadToolHandler handler = configure(new RereadToolHandler(
                new StubToolOutputRefService(),
                objectMapper,
                Optional.empty(),
                Optional.of(new StubRunRawRefStore())
        ));

        assertThrows(IllegalArgumentException.class,
                () -> handler.reread("raw_ref_001", "现金流", 0, 80));
    }

    @Test
    void rereadShortRawRefWithBlankUserShouldBeRejected() {
        // 第三轮 MUST-FIX ② 反测：线程态只有 runId、没有 userId（空白）时，短格式读取
        // 同样被拒——不存在只凭 runId 放行的读取路径。
        AgentContext.setRunId("run-1");
        RereadToolHandler handler = configure(new RereadToolHandler(
                new StubToolOutputRefService(),
                objectMapper,
                Optional.empty(),
                Optional.of(new StubRunRawRefStore())
        ));

        assertThrows(IllegalArgumentException.class,
                () -> handler.reread("raw_ref_001", "现金流", 0, 80));
    }

    @Test
    void rereadKeywordWithNullServiceHitCountShouldOmitHitCountKey() throws Exception {
        // 014-opt-10：hitCount 键只在服务层真的给出命中数时输出——
        // StubRunRawRefStore 的 keyword 模式读取不设置 hitCount（null），
        // data 回显 keyword 但不落 hitCount 键
        AgentContext.setRunId("run-1");
        AgentContext.setUserId("user-1");
        RereadToolHandler handler = configure(new RereadToolHandler(
                new StubToolOutputRefService(),
                objectMapper,
                Optional.empty(),
                Optional.of(new StubRunRawRefStore())
        ));

        Map<String, Object> response = objectMapper.readValue(
                handler.reread("raw_ref_001", "现金流", 0, 80),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals("short-content", data.get("content"));
        assertEquals("现金流", data.get("keyword"));
        assertFalse(data.containsKey("hitCount"), "服务层 hitCount=null 时 data 不应输出 hitCount 键");
    }

    private static class StubToolOutputRefService implements ToolOutputRefService {
        @Override
        public world.willfrog.agent.platform.artifact.PersistentArtifactRegistration registerRawOutput(
                String logicalId, String displayName, String content) {
            throw new UnsupportedOperationException();
        }

        @Override
        public world.willfrog.agent.platform.artifact.PersistentArtifactRegistration rebindFromLocator(
                String logicalId, String displayName, RawPayloadLocator locator) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RawPayloadLocator locatorFor(String rawRef) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolOutputReadResult read(String rawRef, int offset, int limit, String keyword) {
            // 模拟主代码全部入口改严格之后：无归属上下文的 rawRef 一律被服务层拒绝。
            if ("raw-ref-contextless".equals(rawRef)) {
                throw new IllegalArgumentException("rawRef does not belong to current run/user");
            }
            return ToolOutputReadResult.builder()
                    .content("content")
                    .contentPrompt(world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData("content"))
                    .hasMore(false)
                    .nextOffset(7)
                    .totalLength(7)
                    .build();
        }

        // D22-5.1.3 显式上下文 overload：本 stub 只服务 legacy reread 路径，新入口同语义兜底。
        @Override
        public world.willfrog.agent.platform.artifact.PersistentArtifactRegistration registerRawOutput(
                String runId, String userId, String logicalId, String displayName, String content) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RawPayloadLocator locatorFor(String runId, String userId, String rawRef) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolOutputReadResult read(String runId, String userId, String rawRef,
                                         int offset, int limit, String keyword) {
            return read(rawRef, offset, limit, keyword);
        }
    }

    private static class StubRunRawRefStore implements RunRawRefStore {
        private static final String OWNER_RUN = "run-1";
        private static final String OWNER_USER = "user-1";

        @Override
        public String register(String runId, String userId, String displayName, String content, long ttlSeconds) {
            return "raw_ref_001";
        }

        @Override
        public String read(String runId, String userId, String shortId) {
            requireOwner(runId, userId);
            return "short-content";
        }

        @Override
        public ToolOutputReadResult read(String runId, String userId, String shortId,
                                         int offset, int limit, String keyword) {
            requireOwner(runId, userId);
            return ToolOutputReadResult.builder()
                    .content("short-content")
                    .contentPrompt(world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData("short-content"))
                    .hasMore(false)
                    .nextOffset(13)
                    .totalLength(13)
                    .build();
        }

        @Override
        public boolean belongsToRun(String runId, String shortId) {
            return true;
        }

        // 第三轮 MUST-FIX ②：stub 模拟生产 readContentStrict 的合同——runId 与 userId
        // 任一空白或与属主不一致即 fail-closed 抛异常，不存在只凭 runId 放行的读取。
        private static void requireOwner(String runId, String userId) {
            if (runId == null || runId.isBlank() || userId == null || userId.isBlank()
                    || !OWNER_RUN.equals(runId) || !OWNER_USER.equals(userId)) {
                throw new IllegalArgumentException("Artifact does not belong to current run/user");
            }
        }
    }
}

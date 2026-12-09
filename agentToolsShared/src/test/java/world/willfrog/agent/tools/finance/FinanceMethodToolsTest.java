package world.willfrog.agent.tools.finance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.finance.FinanceMethodResolutionSink;
import world.willfrog.agent.platform.finance.FinanceMethodResolverClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 覆盖 {@link FinanceMethodTools} 的内存别名/常用说法匹配。
 */
class FinanceMethodToolsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final FinanceMethodSpecCatalog specCatalog = new FinanceMethodSpecCatalog(objectMapper);
    private final FinanceMethodKnowledgeCatalog knowledgeCatalog = new FinanceMethodKnowledgeCatalog(objectMapper);
    private final FinanceMethodSuggestionRenderer renderer = new FinanceMethodSuggestionRenderer(
            specCatalog, knowledgeCatalog, objectMapper);

    @BeforeEach
    void setUp() {
        AgentContext.setRunId("run-1");
        AgentContext.setTodoContext("todo-1", 1);
        AgentContext.setToolCallId("resolver-call-1");
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    private FinanceMethodTools toolsWithUnusedRemoteMocks(FinanceMethodResolverClient client,
                                                          FinanceMethodResolutionSink sink) {
        FinanceMethodTools tools = new FinanceMethodTools(specCatalog, renderer, objectMapper);
        tools.setResolverClient(client);
        tools.setResolutionSink(sink);
        return tools;
    }

    @Test
    void maxDrawdownAliasReturnsUsageAndDoesNotCallRemote() throws Exception {
        FinanceMethodResolverClient client = mock(FinanceMethodResolverClient.class);
        FinanceMethodResolutionSink sink = mock(FinanceMethodResolutionSink.class);
        FinanceMethodTools tools = toolsWithUnusedRemoteMocks(client, sink);

        String result = tools.resolveFinanceMethods("最大回撤", null);
        JsonNode node = objectMapper.readTree(result);
        assertTrue(node.get("ok").asBoolean());
        assertEquals("MATCHED", node.get("data").get("status").asText());
        JsonNode suggestions = node.get("data").get("suggestions");
        assertEquals(1, suggestions.size());
        assertEquals("最大回撤与Sortino与Calmar", suggestions.get(0).get("displayName").asText());
        assertTrue(suggestions.get(0).get("definition").asText().contains("最大回撤"));
        verify(client, never()).resolve(any(), any(), any());
        verify(sink, never()).saveAll(any());
    }

    @Test
    void exactAliasCagrMatches() throws Exception {
        FinanceMethodResolverClient client = mock(FinanceMethodResolverClient.class);
        FinanceMethodResolutionSink sink = mock(FinanceMethodResolutionSink.class);
        FinanceMethodTools tools = toolsWithUnusedRemoteMocks(client, sink);

        String result = tools.resolveFinanceMethods("CAGR", null);
        JsonNode node = objectMapper.readTree(result);
        assertTrue(node.get("ok").asBoolean());
        assertEquals("MATCHED", node.get("data").get("status").asText());
        assertEquals("复合年均增长率", node.get("data").get("suggestions").get(0).get("displayName").asText());
        verify(client, never()).resolve(any(), any(), any());
        verify(sink, never()).saveAll(any());
    }

    @Test
    void commonPhraseContainsMatch() throws Exception {
        FinanceMethodTools tools = new FinanceMethodTools(specCatalog, renderer, objectMapper);
        String result = tools.resolveFinanceMethods("最惨的时候跌多少", null);
        JsonNode node = objectMapper.readTree(result);
        assertTrue(node.get("ok").asBoolean());
        assertEquals("MATCHED", node.get("data").get("status").asText());
        assertEquals("最大回撤与Sortino与Calmar",
                node.get("data").get("suggestions").get(0).get("displayName").asText());
    }

    @Test
    void zeroMatchesReturnClarificationWithoutPicking() throws Exception {
        FinanceMethodResolverClient client = mock(FinanceMethodResolverClient.class);
        FinanceMethodResolutionSink sink = mock(FinanceMethodResolutionSink.class);
        FinanceMethodTools tools = toolsWithUnusedRemoteMocks(client, sink);

        String result = tools.resolveFinanceMethods("完全无关的问题", null);
        JsonNode node = objectMapper.readTree(result);
        assertTrue(node.get("ok").asBoolean());
        assertEquals("NO_MATCH", node.get("data").get("status").asText());
        assertEquals(0, node.get("data").get("suggestions").size());
        assertTrue(node.get("data").get("clarificationQuestions").size() > 0);
        verify(client, never()).resolve(any(), any(), any());
        verify(sink, never()).saveAll(any());
    }

    @Test
    void longSentenceContainingAliasSubstringDoesNotExactMatch() throws Exception {
        FinanceMethodTools tools = new FinanceMethodTools(specCatalog, renderer, objectMapper);
        String result = tools.resolveFinanceMethods("请帮我计算一下CAGR大概是多少", null);
        JsonNode node = objectMapper.readTree(result);
        assertTrue(node.get("ok").asBoolean());
        assertEquals("NO_MATCH", node.get("data").get("status").asText());
        assertEquals(0, node.get("data").get("suggestions").size());
    }

    @Test
    void overlappingAliasReturnsClarificationWithoutPicking() throws Exception {
        FinanceMethodSpecCatalog mockCatalog = mock(FinanceMethodSpecCatalog.class);
        FinanceMethodKnowledgeCatalog knowledge = new FinanceMethodKnowledgeCatalog(objectMapper);
        FinanceMethodSuggestionRenderer mockRenderer = new FinanceMethodSuggestionRenderer(
                mockCatalog, knowledge, objectMapper);

        FinanceMethodSpec specA = FinanceMethodSpec.builder()
                .methodId("finance.x.a")
                .version("1.0.0")
                .specDigest("sha256:a")
                .displayName("A")
                .resolverHints(FinanceMethodSpec.FinanceResolverHints.builder()
                        .aliases(List.of("overlap"))
                        .build())
                .outputs(List.of(FinanceMethodSpec.FinanceOutput.builder()
                        .name("out").unit("u").description("d").build()))
                .build();
        FinanceMethodSpec specB = FinanceMethodSpec.builder()
                .methodId("finance.x.b")
                .version("1.0.0")
                .specDigest("sha256:b")
                .displayName("B")
                .resolverHints(FinanceMethodSpec.FinanceResolverHints.builder()
                        .aliases(List.of("overlap"))
                        .build())
                .outputs(List.of(FinanceMethodSpec.FinanceOutput.builder()
                        .name("out").unit("u").description("d").build()))
                .build();

        org.mockito.Mockito.when(mockCatalog.listAll()).thenReturn(List.of(specA, specB));
        org.mockito.Mockito.when(mockCatalog.find("finance.x.a", "1.0.0", "sha256:a"))
                .thenReturn(java.util.Optional.of(specA));
        org.mockito.Mockito.when(mockCatalog.find("finance.x.b", "1.0.0", "sha256:b"))
                .thenReturn(java.util.Optional.of(specB));

        FinanceMethodResolverClient client = mock(FinanceMethodResolverClient.class);
        FinanceMethodResolutionSink sink = mock(FinanceMethodResolutionSink.class);
        FinanceMethodTools tools = new FinanceMethodTools(mockCatalog, mockRenderer, objectMapper);
        tools.setResolverClient(client);
        tools.setResolutionSink(sink);

        String result = tools.resolveFinanceMethods("overlap", null);
        JsonNode node = objectMapper.readTree(result);
        assertTrue(node.get("ok").asBoolean());
        assertEquals("AMBIGUOUS", node.get("data").get("status").asText());
        assertEquals(0, node.get("data").get("suggestions").size());
        assertTrue(node.get("data").get("clarificationQuestions").get(0).asText().contains("A"));
        verify(client, never()).resolve(any(), any(), any());
        verify(sink, never()).saveAll(any());
    }

    @Test
    void blankQueryReturnsInvalidInput() throws Exception {
        FinanceMethodTools tools = new FinanceMethodTools(specCatalog, renderer, objectMapper);
        String result = tools.resolveFinanceMethods("  ", null);
        JsonNode node = objectMapper.readTree(result);
        assertFalse(node.get("ok").asBoolean());
        assertEquals("INVALID_INPUT", node.get("error").get("code").asText());
    }
}

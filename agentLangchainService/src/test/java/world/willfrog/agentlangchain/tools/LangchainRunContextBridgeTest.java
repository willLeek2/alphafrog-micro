package world.willfrog.agentlangchain.tools;

import dev.langchain4j.invocation.InvocationParameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LangchainRunContextBridgeTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void invocationKeysUseExpectedNames() {
        assertEquals("agent.smartRetrievalEnabled", LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED);
        assertEquals("agent.webSearchSources", LangchainToolInvocationKeys.WEB_SEARCH_SOURCES);
        assertEquals("agent.retrievalSources", LangchainToolInvocationKeys.RETRIEVAL_SOURCES);
    }

    @Test
    void applyCopiesSmartRetrievalAndSourcesIntoContext() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(LangchainToolInvocationKeys.RUN_ID, "run-1");
        params.put(LangchainToolInvocationKeys.USER_ID, "user-1");
        params.put(LangchainToolInvocationKeys.WEB_SEARCH_ENABLED, true);
        params.put(LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, true);
        params.put(LangchainToolInvocationKeys.WEB_SEARCH_SOURCES, List.of(" external_info "));
        params.put(LangchainToolInvocationKeys.RETRIEVAL_SOURCES, List.of("announcement", "research_report"));

        LangchainRunContextBridge.apply(InvocationParameters.from(params));

        assertEquals("run-1", AgentContext.getRunId());
        assertEquals("user-1", AgentContext.getUserId());
        assertTrue(AgentContext.isWebSearchEnabled());
        assertTrue(AgentContext.isSmartRetrievalEnabled());
        assertEquals(List.of("external_info"), AgentContext.getWebSearchSources());
        assertEquals(List.of("announcement", "research_report"), AgentContext.getRetrievalSources());
    }

    @Test
    void applyDoesNotOverwriteContextWhenParametersMissing() {
        AgentContext.setRunId("run-keep");
        AgentContext.setWebSearchEnabled(true);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setWebSearchSources(List.of("external_info"));
        AgentContext.setRetrievalSources(List.of("announcement"));

        LangchainRunContextBridge.apply(InvocationParameters.from(Map.of(
                LangchainToolInvocationKeys.USER_ID, "user-2")));

        assertEquals("run-keep", AgentContext.getRunId());
        assertEquals("user-2", AgentContext.getUserId());
        assertTrue(AgentContext.isWebSearchEnabled());
        assertTrue(AgentContext.isSmartRetrievalEnabled());
        assertEquals(List.of("external_info"), AgentContext.getWebSearchSources());
        assertEquals(List.of("announcement"), AgentContext.getRetrievalSources());
    }

    @Test
    void applyExplicitEmptySourcesClearsContext() {
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setWebSearchSources(List.of("external_info"));
        AgentContext.setRetrievalSources(List.of("announcement"));

        LangchainRunContextBridge.apply(InvocationParameters.from(Map.of(
                LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED, false,
                LangchainToolInvocationKeys.WEB_SEARCH_SOURCES, List.of(),
                LangchainToolInvocationKeys.RETRIEVAL_SOURCES, List.of())));

        assertFalse(AgentContext.isSmartRetrievalEnabled());
        assertTrue(AgentContext.getWebSearchSources().isEmpty());
        assertTrue(AgentContext.getRetrievalSources().isEmpty());
    }

    @Test
    void applyIgnoresNullParameters() {
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        LangchainRunContextBridge.apply((InvocationParameters) null);

        assertTrue(AgentContext.isSmartRetrievalEnabled());
        assertEquals(List.of("announcement"), AgentContext.getRetrievalSources());
    }
}

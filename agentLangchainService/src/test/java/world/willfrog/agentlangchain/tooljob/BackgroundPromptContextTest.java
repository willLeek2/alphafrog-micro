package world.willfrog.agentlangchain.tooljob;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundPromptContextTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void closeRestoresFullSnapshotIncludingSourceRestrictionsAndCallIdentity() {
        AgentContext.setRunId("outer-run");
        AgentContext.setUserId("outer-user");
        AgentContext.setWebSearchEnabled(true);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setWebSearchSources(List.of("external_info"));
        AgentContext.setRetrievalSources(List.of("announcement"));
        AgentContext.setTodoContext("outer-todo", 7);
        AgentContext.setToolCallId("outer-call");

        AgentRun backgroundRun = new AgentRun();
        backgroundRun.setId("background-run");
        backgroundRun.setUserId("background-user");

        try (BackgroundPromptContext ignored = BackgroundPromptContext.open(
                backgroundRun, "background-todo", 2, "background-call")) {
            assertEquals("background-run", AgentContext.getRunId());
            assertEquals("background-user", AgentContext.getUserId());
            assertEquals("background-todo", AgentContext.getTodoId());
            assertEquals(2, AgentContext.getTodoSequence());
            assertEquals("background-call", AgentContext.getToolCallId());
            // 新线程上下文沿用外层来源限制，后台读取不会丢掉本轮限制。
            assertTrue(AgentContext.isWebSearchEnabled());
            assertTrue(AgentContext.isSmartRetrievalEnabled());
            assertEquals(List.of("external_info"), AgentContext.getWebSearchSources());
            assertEquals(List.of("announcement"), AgentContext.getRetrievalSources());
        }

        assertEquals("outer-run", AgentContext.getRunId());
        assertEquals("outer-user", AgentContext.getUserId());
        assertEquals("outer-todo", AgentContext.getTodoId());
        assertEquals(7, AgentContext.getTodoSequence());
        assertEquals("outer-call", AgentContext.getToolCallId());
        assertTrue(AgentContext.isWebSearchEnabled());
        assertTrue(AgentContext.isSmartRetrievalEnabled());
        assertEquals(List.of("external_info"), AgentContext.getWebSearchSources());
        assertEquals(List.of("announcement"), AgentContext.getRetrievalSources());
    }

    @Test
    void closeClearsFieldsThatWereAbsentBeforeOpen() {
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("research_report"));
        AgentContext.setToolCallId("outer-call");

        AgentRun backgroundRun = new AgentRun();
        backgroundRun.setId("background-run");
        backgroundRun.setUserId("background-user");

        try (BackgroundPromptContext ignored = BackgroundPromptContext.open(
                backgroundRun, "background-todo", 1, "background-call")) {
            assertTrue(AgentContext.isSmartRetrievalEnabled());
            assertEquals(List.of("research_report"), AgentContext.getRetrievalSources());
        }

        org.junit.jupiter.api.Assertions.assertNull(AgentContext.getRunId());
        assertTrue(AgentContext.isSmartRetrievalEnabled());
        assertEquals(List.of("research_report"), AgentContext.getRetrievalSources());
        assertEquals("outer-call", AgentContext.getToolCallId());
    }
}

package world.willfrog.agentlangchain.execution;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentContextSourceSnapshotTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void snapshotCarriesSourceRestrictionsAcrossThreadsAndRestoresCleanly() throws Exception {
        AgentContext.ContextSnapshot emptySnapshot = AgentContext.captureRunContext();
        AgentContext.setRunId("run-parent");
        AgentContext.setUserId("user-parent");
        AgentContext.setWebSearchEnabled(true);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setWebSearchSources(List.of("external_info"));
        AgentContext.setRetrievalSources(List.of("announcement", "research_report"));

        AgentContext.ContextSnapshot snapshot = AgentContext.captureRunContext();
        AgentContext.clear();

        AtomicReference<String> observedRunId = new AtomicReference<>();
        AtomicReference<List<String>> observedWebSources = new AtomicReference<>();
        AtomicReference<List<String>> observedRetrievalSources = new AtomicReference<>();
        AtomicReference<Boolean> observedSmart = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread worker = new Thread(() -> {
            try {
                AgentContext.restoreRunContext(snapshot);
                observedRunId.set(AgentContext.getRunId());
                observedSmart.set(AgentContext.isSmartRetrievalEnabled());
                observedWebSources.set(AgentContext.getWebSearchSources());
                observedRetrievalSources.set(AgentContext.getRetrievalSources());
            } catch (Throwable e) {
                failure.set(e);
            } finally {
                AgentContext.clear();
            }
        });
        worker.start();
        worker.join(5000);

        assertNull(failure.get());
        assertEquals("run-parent", observedRunId.get());
        assertTrue(observedSmart.get());
        assertEquals(List.of("external_info"), observedWebSources.get());
        assertEquals(List.of("announcement", "research_report"), observedRetrievalSources.get());

        // 还原后关闭值为空的快照时，旧值保持清零，避免线程复用串扰。
        AgentContext.restoreRunContext(snapshot);
        AgentContext.restoreRunContext(emptySnapshot);
        assertNull(AgentContext.getRunId());
        assertFalse(AgentContext.isSmartRetrievalEnabled());
        assertTrue(AgentContext.getWebSearchSources().isEmpty());
        assertTrue(AgentContext.getRetrievalSources().isEmpty());
    }
}

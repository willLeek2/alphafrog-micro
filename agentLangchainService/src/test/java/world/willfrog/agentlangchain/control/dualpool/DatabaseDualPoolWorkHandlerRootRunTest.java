package world.willfrog.agentlangchain.control.dualpool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseDualPoolWorkHandlerRootRunTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private AgentRun runWithExt(String ext) {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt(ext);
        return run;
    }

    @Test
    void rootRun_withoutChildMarkers_opensAnswerStream() {
        assertTrue(DatabaseDualPoolWorkHandler.isRootRun(runWithExt("{\"user_goal\":\"查询股价\"}"), objectMapper));
        assertTrue(DatabaseDualPoolWorkHandler.isRootRun(runWithExt(null), objectMapper));
    }

    @Test
    void childRun_anyOfThreeMarkers_doesNotOpenAnswerStream() {
        assertFalse(DatabaseDualPoolWorkHandler.isRootRun(
                runWithExt("{\"child_run\":true}"), objectMapper));
        assertFalse(DatabaseDualPoolWorkHandler.isRootRun(
                runWithExt("{\"child_run\":false,\"parent_run_id\":\"parent-1\"}"), objectMapper));
        assertFalse(DatabaseDualPoolWorkHandler.isRootRun(
                runWithExt("{\"sub_agent_depth\":1}"), objectMapper));
        assertFalse(DatabaseDualPoolWorkHandler.isRootRun(null, objectMapper));
    }

    @Test
    void malformedOrNonObjectExt_isTreatedConservativelyAsNonRoot() {
        assertFalse(DatabaseDualPoolWorkHandler.isRootRun(runWithExt("{not-json"), objectMapper));
        assertFalse(DatabaseDualPoolWorkHandler.isRootRun(runWithExt("[1,2]"), objectMapper));
    }
}

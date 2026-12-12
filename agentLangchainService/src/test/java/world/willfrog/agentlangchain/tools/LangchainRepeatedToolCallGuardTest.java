package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.context.AgentContext;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LangchainRepeatedToolCallGuardTest {

    private static final String GUARDED_TOOL = "getStockDaily";
    private static final String UNGUARDED_TOOL = "searchWeb";
    private static final Map<String, Object> ARGS = Map.of("tsCode", "000001.SZ", "startDate", "20240101");

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        AgentContext.clear();
        LangchainRepeatedToolCallContext.clear();
        AgentContext.setRunId("run-repeat-guard");
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
        LangchainRepeatedToolCallContext.clear();
    }

    @Test
    void throttleRejectedInvokesDoNotConsumeQuota() {
        for (int i = 0; i < 3; i++) {
            LangchainRepeatedToolCallGuard.Decision decision =
                    LangchainRepeatedToolCallGuard.beforeInvokeFacts(GUARDED_TOOL, ARGS, objectMapper);
            assertFalse(decision.blocked(), "第 " + (i + 1) + " 次未执行成功，不应被拦截");
            assertFalse(decision.repeated());
            assertEquals(1, decision.count());
        }

        LangchainRepeatedToolCallGuard.Decision fourth =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts(GUARDED_TOOL, ARGS, objectMapper);
        assertFalse(fourth.blocked());
        assertFalse(fourth.repeated());
        assertEquals(1, fourth.count());
    }

    @Test
    void twoSuccessfulInvokesBlockTheThirdPreview() {
        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke(GUARDED_TOOL, ARGS, objectMapper);
        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke(GUARDED_TOOL, ARGS, objectMapper);

        LangchainRepeatedToolCallGuard.Decision third =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts(GUARDED_TOOL, ARGS, objectMapper);
        assertTrue(third.blocked());
        assertTrue(third.repeated());
        assertEquals(3, third.count());

        LangchainRepeatedToolCallGuard.Decision rendered =
                LangchainRepeatedToolCallGuard.beforeInvoke(GUARDED_TOOL, ARGS, objectMapper);
        assertTrue(rendered.blocked());
        assertTrue(rendered.outputOrHint().contains("REPEATED_TOOL_CALL"));
        assertTrue(rendered.outputOrHint().contains("\"repeat_count\":3"));
    }

    @Test
    void successPathAllowsFirstRepeatsSecondAndBlocksThird() {
        LangchainRepeatedToolCallGuard.Decision first =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts(GUARDED_TOOL, ARGS, objectMapper);
        assertFalse(first.blocked());
        assertFalse(first.repeated());
        assertEquals(1, first.count());
        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke(GUARDED_TOOL, ARGS, objectMapper);

        LangchainRepeatedToolCallGuard.Decision second =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts(GUARDED_TOOL, ARGS, objectMapper);
        assertFalse(second.blocked());
        assertTrue(second.repeated());
        assertEquals(2, second.count());
        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke(GUARDED_TOOL, ARGS, objectMapper);

        LangchainRepeatedToolCallGuard.Decision third =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts(GUARDED_TOOL, ARGS, objectMapper);
        assertTrue(third.blocked());
        assertEquals(3, third.count());
    }

    @Test
    void queryDatasetAndQueryMarketDbAreGuarded() {
        Map<String, Object> args = Map.of("sql", "SELECT 1");
        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke("queryDataset", args, objectMapper);
        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke("queryDataset", args, objectMapper);
        LangchainRepeatedToolCallGuard.Decision third =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts("queryDataset", args, objectMapper);
        assertTrue(third.blocked());

        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke("queryMarketDb", args, objectMapper);
        LangchainRepeatedToolCallGuard.afterSuccessfulInvoke("queryMarketDb", args, objectMapper);
        LangchainRepeatedToolCallGuard.Decision marketThird =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts("queryMarketDb", args, objectMapper);
        assertTrue(marketThird.blocked());
    }

    @Test
    void unguardedToolsAreNotCounted() {
        for (int i = 0; i < 5; i++) {
            LangchainRepeatedToolCallGuard.Decision preview =
                    LangchainRepeatedToolCallGuard.beforeInvokeFacts(UNGUARDED_TOOL, ARGS, objectMapper);
            assertFalse(preview.blocked());
            assertFalse(preview.repeated());
            LangchainRepeatedToolCallGuard.afterSuccessfulInvoke(UNGUARDED_TOOL, ARGS, objectMapper);
        }

        LangchainRepeatedToolCallGuard.Decision guardedFirst =
                LangchainRepeatedToolCallGuard.beforeInvokeFacts(GUARDED_TOOL, ARGS, objectMapper);
        assertFalse(guardedFirst.blocked());
        assertFalse(guardedFirst.repeated());
        assertEquals(1, guardedFirst.count());
    }
}

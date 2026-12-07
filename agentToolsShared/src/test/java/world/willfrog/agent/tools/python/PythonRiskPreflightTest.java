package world.willfrog.agent.tools.python;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.dataanalysis.PythonRiskReplayEvidenceMissingException;
import world.willfrog.agent.platform.service.PythonRiskReviewService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PythonRiskPreflightTest {
    @AfterEach
    void clearContext() {
        AgentContext.clearToolCallId();
    }

    @Test
    void firstPassDoesNotRequireReplayRequestThatCannotExistYet() {
        PythonRiskReviewService review = mock(PythonRiskReviewService.class);
        when(review.evaluate("run:durable-tool:1", "run", "print(1)"))
                .thenReturn(new PythonRiskReviewService.Evaluation(true, null, false));
        PythonSandboxTools tools = toolsWith(review);
        AgentContext.setToolCallId("durable-tool");

        assertNull(ReflectionTestUtils.invokeMethod(tools,
                "reviewPythonBeforeWorkspace", "run", "print(1)"));
        verify(review).evaluate("run:durable-tool:1", "run", "print(1)");
    }

    @Test
    void oldPassWithoutFullRequestStopsRunBeforeDispatch() {
        PythonRiskReviewService review = mock(PythonRiskReviewService.class);
        when(review.evaluate("run:durable-tool:1", "run", "print(1)"))
                .thenReturn(new PythonRiskReviewService.Evaluation(true, 0, true));
        PythonSandboxTools tools = toolsWith(review);
        AgentContext.setToolCallId("durable-tool");

        assertThrows(PythonRiskReplayEvidenceMissingException.class,
                () -> ReflectionTestUtils.invokeMethod(tools,
                        "reviewPythonBeforeWorkspace", "run", "print(1)"));
    }

    @Test
    void rejectedDecisionNeverNeedsDispatchProof() {
        PythonRiskReviewService review = mock(PythonRiskReviewService.class);
        when(review.evaluate("run:durable-tool:1", "run", "print(1)"))
                .thenReturn(new PythonRiskReviewService.Evaluation(false, 80, true));
        PythonSandboxTools tools = toolsWith(review);
        AgentContext.setToolCallId("durable-tool");

        world.willfrog.alphafrogmicro.common.racing.prompt.PromptText result = ReflectionTestUtils.invokeMethod(tools,
                "reviewPythonBeforeWorkspace", "run", "print(1)");
        assertNotNull(result);
        assertTrue(result.text().contains("PYTHON_RISK_REJECTED"));
    }

    @Test
    void absentReviewServiceCannotSilentlyDispatch() {
        PythonSandboxTools tools = configure(new PythonSandboxTools(new ObjectMapper()));
        AgentContext.setToolCallId("durable-tool");

        world.willfrog.alphafrogmicro.common.racing.prompt.PromptText result = ReflectionTestUtils.invokeMethod(tools,
                "reviewPythonBeforeWorkspace", "run", "print(1)");
        assertNotNull(result);
        assertTrue(result.text().contains("PYTHON_RISK_REVIEW_UNAVAILABLE"));
    }

    private PythonSandboxTools toolsWith(PythonRiskReviewService review) {
        PythonSandboxTools tools = configure(new PythonSandboxTools(new ObjectMapper()));
        ReflectionTestUtils.setField(tools, "pythonRiskReviewService", review);
        return tools;
    }
}

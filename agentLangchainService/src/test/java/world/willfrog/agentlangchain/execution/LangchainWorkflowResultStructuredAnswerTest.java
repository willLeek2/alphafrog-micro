package world.willfrog.agentlangchain.execution;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.model.AgentRunStatus;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LangchainWorkflowResultStructuredAnswerTest {

    @Test
    void snapshotMapWritesStructuredAnswerWhenPresent() {
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("rejectedLotSize", false);
        structured.put("endingTotalValue", 100000.0);
        structured.put("totalCommission", 12.5);
        LangchainWorkflowResult result = LangchainWorkflowResult.builder()
                .success(true)
                .finalAnswer("回测完成")
                .structuredAnswer(structured)
                .toolCallsUsed(3)
                .build();

        Map<String, Object> snapshot = LangchainLinearRunPipelineImpl.snapshotMap(
                "规则分仓回测", result, AgentRunStatus.COMPLETED);

        assertThat(snapshot.get("structured_answer")).isEqualTo(structured);
        assertThat(snapshot.get("answer")).isEqualTo("回测完成");
        assertThat(snapshot.get("status")).isEqualTo(AgentRunStatus.COMPLETED.name());
    }

    @Test
    void snapshotMapOmitsStructuredAnswerWhenNull() {
        LangchainWorkflowResult result = LangchainWorkflowResult.builder()
                .success(true)
                .finalAnswer("普通回答")
                .build();

        Map<String, Object> snapshot = LangchainLinearRunPipelineImpl.snapshotMap(
                "普通提问", result, AgentRunStatus.COMPLETED);

        assertThat(snapshot).doesNotContainKey("structured_answer");
    }
}

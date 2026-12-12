package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.agentlangchain.execution.ToolBudgetPromptRenderer;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

/** 执行器按实际分支读取纠正建议的版本；工具结果只取正文，不携带提示词来源。 */
@Component
public final class ToolExecutorPromptPreparation {
    private final AgentPromptTextReader reader;
    private final ObjectMapper json;

    public ToolExecutorPromptPreparation(AgentPromptTextReader reader, ObjectMapper json) {
        this.reader = reader;
        this.json = json;
    }

    /** 重复调用被拦截时的完整失败信封；建议正文来自所选指令版本。 */
    String repeatedError(LangchainRepeatedToolCallGuard.Decision decision) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("code", "REPEATED_TOOL_CALL");
        payload.put("message", "repeated_tool_call: same tool and arguments were called repeatedly");
        payload.put("tool_name", decision.toolName() == null ? "" : decision.toolName());
        payload.put("repeat_count", decision.count());
        payload.put("_retry_hint_", repeatedAdvice(decision));
        try {
            return json.writeValueAsString(payload);
        } catch (Exception failure) {
            throw missing("重复调用建议无法随工具结果编码");
        }
    }

    /** 未 blocked 但已重复调用时，在正文末尾追加提示，供模型下一轮改参。 */
    String appendRepeatedAdvice(String output, LangchainRepeatedToolCallGuard.Decision decision) {
        if (decision == null || !decision.repeated() || decision.blocked()) return output;
        return output + "\n\n_retry_hint_: " + repeatedAdvice(decision);
    }

    /** 数据引用类失败时追加的纠正建议；文本来自所选指令版本。 */
    String appendDatasetAdvice(String output, String toolName, boolean registryUnavailable,
                               Map<String, String> datasetRefs) {
        String name = toolName == null ? "" : toolName;
        boolean query = "queryDataset".equals(name);
        String base = read("toolDatasetRetryAdvice", Map.of("toolName", name,
                "expectedIds", query ? "dataset_ids" : "dataset_ids / manifest_ids",
                "rawIdKinds", query ? "dataset_id" : "dataset_id / manifest_id"));
        String registry = registryUnavailable ? read("toolDatasetRegistryUnavailableAdvice", Map.of()) : "";
        String tail = datasetRefs != null && !datasetRefs.isEmpty()
                ? read("toolDatasetObservedIdsAdvice", Map.of("rawIds", String.join(",", datasetRefs.keySet())))
                : read("toolDatasetNoDataAdvice", Map.of());
        return output + "\n\n_retry_hint_: " + base + registry + tail;
    }

    /** 预算拒绝信封正文；拒绝措辞来自所选指令版本。 */
    String budgetRejection(RunBudgetException budget) {
        return ToolBudgetPromptRenderer.rejection(reader, budget.getDimension(), budget.getActual(), budget.getLimit(), json);
    }

    private String repeatedAdvice(LangchainRepeatedToolCallGuard.Decision decision) {
        String name = decision.toolName() == null || decision.toolName().isBlank() ? "the same tool" : decision.toolName();
        return read("toolRepeatedCallAdvice", Map.of("toolName", name, "count", String.valueOf(decision.count())));
    }

    private String read(String fragment, Map<String, String> facts) {
        var body = reader.read(reader.current(), Map.of(fragment, fragment)).get(fragment);
        return reader.render(body, facts, Map.of()).text();
    }

    static ModelSendBlockedException missing(String reason) {
        return new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, reason);
    }
}

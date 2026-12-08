package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

/** 路由器产生的建议来自原根版本，限流数字继续使用本次事实。V1.5 需求 02 第六步删除了源码正则预检，
 *  这里只剩权重限流的拒绝结果。 */
@Component
public final class ToolRouterPromptPreparation {
    private final AgentPromptTextReader reader;
    private final ObjectMapper json;

    public ToolRouterPromptPreparation(AgentPromptTextReader reader, ObjectMapper json) {
        this.reader = reader;
        this.json = json;
    }

    public PromptText weightLimit(String toolName, int effectiveWeight) {
        return encode(Map.of("ok", false, "tool", toolName == null ? "" : toolName, "data", Map.of(),
                "error", Map.of("code", "TOOL_WEIGHT_LIMIT_EXCEEDED", "message", policy("toolWeightLimitAdvice"),
                        "details", Map.of("effectiveWeight", Math.max(0, effectiveWeight), "tool", toolName == null ? "" : toolName),
                        "category", ToolFailureCategory.RATE_LIMITED_OR_CAPACITY.name())));
    }

    private PromptText policy(String fragment) {
        var root = reader.current();
        return reader.render(reader.read(root, Map.of(fragment, fragment)).get(fragment), Map.of(), Map.of());
    }

    private PromptText encode(Object value) {
        try {
            return ProducerPromptTexts.json(json, value);
        } catch (Exception failure) {
            ModelSendBlocks.rethrowIfBlocked(failure);
            throw missing("路由结果及建议无法编码");
        }
    }

    private static ModelSendBlockedException missing(String reason) {
        return new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, reason);
    }
}

package world.willfrog.agentlangchain.tools;

import dev.langchain4j.agent.tool.ToolSpecification;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.MarketQueryTexts;

import java.util.ArrayList;
import java.util.List;

/**
 * 当前运行不允许查询行情库时，从模型工具清单里去掉 queryMarketDb。
 * 许可来自运行快照的 {@code allowed_tools}；历史运行没有该键时回落到管理员标记。
 * searchStock 保留；发给模型的隐藏说明由 {@code ToolPromptCatalog.prepare} 按当前根运行替换。
 */
final class MarketQueryVisibility {

    private MarketQueryVisibility() {
    }

    static List<ToolSpecification> apply(List<ToolSpecification> specifications) {
        if (!AgentContext.isMarketQueryHidden() || specifications == null || specifications.isEmpty()) {
            return specifications;
        }
        List<ToolSpecification> result = new ArrayList<>(specifications.size());
        for (ToolSpecification specification : specifications) {
            if (specification == null) {
                continue;
            }
            if (MarketQueryTexts.omitted(specification.name())) {
                continue;
            }
            result.add(specification);
        }
        return List.copyOf(result);
    }
}

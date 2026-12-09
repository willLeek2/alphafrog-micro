package world.willfrog.agentlangchain.execution;

import org.springframework.stereotype.Component;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.registry.AgentToolRegistry.ToolDeclaration;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 当前工具的显式重试安全清单。
 *
 * <p>分级从工具登记表的 {@code retrySafety} 读取，再转成 langchain 侧的
 * {@link ToolRetrySafety}。未登记的工具落到 {@link ToolRetrySafety#UNSAFE}，
 * 禁止自动重试和崩溃重放。</p>
 */
@Component
public class ToolRetrySafetyCatalog {

    public ToolRetrySafety safetyOf(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return ToolRetrySafety.UNSAFE;
        }
        return AgentToolRegistry.find(toolName)
                .map(ToolRetrySafetyCatalog::safetyOf)
                .orElse(ToolRetrySafety.UNSAFE);
    }

    /**
     * 直接读一条声明上的重试分级，并转成 langchain 侧枚举。
     * 声明为空或分级为空时按 {@link ToolRetrySafety#UNSAFE}。
     */
    public static ToolRetrySafety safetyOf(ToolDeclaration declaration) {
        if (declaration == null || declaration.retrySafety() == null) {
            return ToolRetrySafety.UNSAFE;
        }
        return ToolRetrySafety.valueOf(declaration.retrySafety().name());
    }

    public boolean canReplay(String toolName) {
        return safetyOf(toolName) != ToolRetrySafety.UNSAFE;
    }

    /**
     * 登记表里每一条工具对应的重试分级。契约测试用这份名字集合对照登记表。
     */
    public Map<String, ToolRetrySafety> declaredSafety() {
        Map<String, ToolRetrySafety> safety = new LinkedHashMap<>();
        for (ToolDeclaration declaration : AgentToolRegistry.all()) {
            safety.put(declaration.name(), safetyOf(declaration));
        }
        return Map.copyOf(safety);
    }
}

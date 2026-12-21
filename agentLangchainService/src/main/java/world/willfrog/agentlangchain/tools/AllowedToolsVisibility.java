package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 按运行扩展字段里的 {@code allowed_tools} 过滤模型可见工具。
 * 没有该键的历史运行不在这里裁剪，继续走行情库管理员标记等旧规则。
 */
public final class AllowedToolsVisibility {

    private AllowedToolsVisibility() {
    }

    public static List<ToolSpecification> apply(List<ToolSpecification> specifications,
                                         String extJson,
                                         ObjectMapper objectMapper) {
        if (specifications == null || specifications.isEmpty()) {
            return specifications == null ? List.of() : specifications;
        }
        Map<String, Object> ext = RunCapabilitySnapshot.parseExt(extJson, objectMapper);
        if (!RunCapabilitySnapshot.hasAllowedTools(ext)) {
            return specifications;
        }
        List<String> allowed = RunCapabilitySnapshot.allowedTools(ext);
        List<ToolSpecification> result = new ArrayList<>(specifications.size());
        for (ToolSpecification specification : specifications) {
            if (specification == null) {
                continue;
            }
            if (allowed.contains(specification.name())) {
                result.add(specification);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 没有 {@code allowed_tools} 的历史运行一律可见；新运行只保留清单里的名字。
     */
    public static boolean allows(String extJson, ObjectMapper objectMapper, String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        Map<String, Object> ext = RunCapabilitySnapshot.parseExt(extJson, objectMapper);
        if (!RunCapabilitySnapshot.hasAllowedTools(ext)) {
            return true;
        }
        return RunCapabilitySnapshot.allowedTools(ext).contains(toolName);
    }

    public static boolean allowsAny(String extJson, ObjectMapper objectMapper, String... toolNames) {
        if (toolNames == null || toolNames.length == 0) {
            return false;
        }
        for (String toolName : toolNames) {
            if (allows(extJson, objectMapper, toolName)) {
                return true;
            }
        }
        return false;
    }
}

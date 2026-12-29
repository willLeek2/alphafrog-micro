package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.form.RootFormLock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 按运行扩展字段里的 {@code allowed_tools} 过滤模型可见工具。
 *
 * <p>严格解析并失败关闭：扩展信息解析失败、{@code allowed_tools} 类型不对、{@code form_experiment}
 * 结构不可识别，或锁定为技能形态却缺少 {@code allowed_tools} 时，四个方法都按失败关闭处理
 * （{@code apply} 与 {@code filterToolNames} 返回空列表，{@code allows} 与 {@code allowsAny} 返回 false），
 * 绝不放行全部工具。锁定为旧形态但缺少 {@code allowed_tools} 的根运行与没有 {@code form_experiment}
 * 的历史运行保持原行为（不裁剪）。</p>
 */
public final class AllowedToolsVisibility {

    private static final Logger log = LoggerFactory.getLogger(AllowedToolsVisibility.class);

    private AllowedToolsVisibility() {
    }

    public static List<ToolSpecification> apply(List<ToolSpecification> specifications,
                                         String extJson,
                                         ObjectMapper objectMapper) {
        if (specifications == null || specifications.isEmpty()) {
            return specifications == null ? List.of() : specifications;
        }
        Map<String, Object> ext;
        try {
            ext = RunCapabilitySnapshot.parseExtStrict(extJson, objectMapper);
        } catch (RuntimeException invalid) {
            log.warn("运行扩展信息严格解析失败，模型可见工具按失败关闭返回空: {}", invalid.getMessage());
            return List.of();
        }
        if (!RunCapabilitySnapshot.hasAllowedTools(ext)) {
            if (ext.containsKey(RootFormLock.FORM_EXPERIMENT) && RootFormLock.isSkillModeStrict(ext)) {
                log.warn("运行锁定为技能形态但缺少 allowed_tools，模型可见工具按失败关闭返回空");
                return List.of();
            }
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
     * 没有 {@code allowed_tools} 的旧形态或历史运行一律可见；新运行只保留清单里的名字；
     * 解析失败或技能形态缺清单返回 false。
     */
    public static boolean allows(String extJson, ObjectMapper objectMapper, String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        Map<String, Object> ext;
        try {
            ext = RunCapabilitySnapshot.parseExtStrict(extJson, objectMapper);
        } catch (RuntimeException invalid) {
            log.warn("运行扩展信息严格解析失败，工具可见性按失败关闭返回拒绝: {}", invalid.getMessage());
            return false;
        }
        if (!RunCapabilitySnapshot.hasAllowedTools(ext)) {
            if (ext.containsKey(RootFormLock.FORM_EXPERIMENT) && RootFormLock.isSkillModeStrict(ext)) {
                log.warn("运行锁定为技能形态但缺少 allowed_tools，工具可见性按失败关闭返回拒绝");
                return false;
            }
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

    /**
     * 严格解析版本的工具清单过滤：解析失败或技能形态缺 {@code allowed_tools} 时返回空列表。
     */
    public static List<String> filterToolNames(List<String> toolNames, String extJson, ObjectMapper objectMapper) {
        return RunCapabilitySnapshot.filterToolNames(toolNames, extJson, objectMapper);
    }
}

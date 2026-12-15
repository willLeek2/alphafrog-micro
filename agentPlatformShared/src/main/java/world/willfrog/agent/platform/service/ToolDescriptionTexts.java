package world.willfrog.agent.platform.service;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptTemplateRenderer;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionBody;

/**
 * 工具说明对外入口。没有根运行时读进程默认集合（若已叠加覆盖则用覆盖后的生效正文）；
 * 存在当前运行编号时按该根运行锁定的集合读取工具说明。
 */
public final class ToolDescriptionTexts {

    private static final String TOOL_DESCRIPTION_PURPOSE = "TOOL_DESCRIPTION";
    private static final AtomicReference<AgentPromptTextReader> HOSTED_READER = new AtomicReference<>();

    private ToolDescriptionTexts() {
    }

    public static void attachHostedReader(AgentPromptTextReader reader) {
        HOSTED_READER.set(Objects.requireNonNull(reader, "hosted prompt reader"));
    }

    public static void detachHostedReader(AgentPromptTextReader reader) {
        HOSTED_READER.compareAndSet(reader, null);
    }

    public static String require(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            throw new PromptConfigurationException("tool_description_missing", "工具名为空，无法读取权威说明");
        }
        AgentPromptTextReader hosted = HOSTED_READER.get();
        String runId = AgentContext.getRunId();
        if (hosted != null && runId != null && !runId.isBlank()) {
            return requireFromHostedRoot(hosted, toolName);
        }
        return requireFromProcessDefault(toolName);
    }

    private static String requireFromHostedRoot(AgentPromptTextReader hosted, String toolName) {
        String fragment = "tool.description." + toolName;
        AgentPromptTextReader.RootPrompts root = hosted.current();
        Map<String, PromptVersionBody> bodies = hosted.read(root, Map.of(fragment, TOOL_DESCRIPTION_PURPOSE));
        PromptVersionBody body = bodies == null ? null : bodies.get(fragment);
        if (body == null) {
            throw missing(toolName);
        }
        PromptText rendered = PromptTemplateRenderer.render(body, TOOL_DESCRIPTION_PURPOSE, Map.of());
        String text = rendered.text();
        if (text == null || text.isBlank()) {
            throw missing(toolName);
        }
        return stripTrailingNewlines(text);
    }

    private static String requireFromProcessDefault(String toolName) {
        ProcessDefaultPromptCatalog.ensureBaseLoaded();
        try {
            return PromptAuthority.shared().requireToolDescription(toolName);
        } catch (PromptConfigurationException failure) {
            if (!PromptAuthority.shared().hasLoadedBase()) {
                throw new ModelSendBlockedException(
                        ModelSendBlocked.PROMPT_SOURCE_MISSING, "环境默认集合尚未读取，工具说明不可用");
            }
            throw failure;
        }
    }

    private static PromptConfigurationException missing(String toolName) {
        return new PromptConfigurationException("tool_description_missing", "工具 " + toolName + " 缺少权威说明");
    }

    private static String stripTrailingNewlines(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\n') {
            end--;
        }
        return text.substring(0, end);
    }
}

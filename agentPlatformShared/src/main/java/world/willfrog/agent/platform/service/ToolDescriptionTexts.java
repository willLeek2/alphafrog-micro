package world.willfrog.agent.platform.service;

import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

/**
 * 工具说明对外入口。没有根运行时读进程默认集合（若已叠加覆盖则用覆盖后的生效正文）。
 */
public final class ToolDescriptionTexts {

    private ToolDescriptionTexts() {
    }

    public static String require(String toolName) {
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
}

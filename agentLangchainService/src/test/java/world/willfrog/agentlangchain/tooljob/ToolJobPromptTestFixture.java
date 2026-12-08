package world.willfrog.agentlangchain.tooljob;

import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.prompt.TerminalResultPromptTexts;
import world.willfrog.agentlangchain.support.LangchainTestFixtures;

/** 测试在结果产生处绑定实际导入的正文版本。 */
final class ToolJobPromptTestFixture {
    private ToolJobPromptTestFixture() { }

    static TerminalResultPromptTexts policies() {
        return new TerminalResultPromptTexts(new LangchainTestFixtures.VersionedNodeInputs().reader());
    }

    static <T> T configureTool(T tool) {
        ReflectionTestUtils.setField(tool, "terminalPromptTexts", policies());
        return tool;
    }
}

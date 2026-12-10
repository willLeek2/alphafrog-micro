package world.willfrog.agent.platform.prompt;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;

class FrozenPromptOverlayTest {

    @Test
    void sourceDoesNotPassDigestAsRacingValueSourceJson() {
        FrozenPromptOverlay freeze = FrozenPromptOverlay.capture(
                1,
                "{\"formatVersion\":1,\"prompts\":{\"agentRunSystemPrompt\":\"覆盖正文\"}}",
                "beta",
                "platform-1",
                Map.of("agentRunSystemPrompt", "覆盖正文"));
        assertTrue(freeze.valueSourceJson().startsWith("sha256:"));
        PromptVersionSource source = freeze.source("agentRunSystemPrompt", "agentRunSystemPrompt");
        assertNull(source.valueSourceJson());
        assertTrue(freeze.toExtMap().get("valueSourceJson").toString().startsWith("sha256:"));
    }
}

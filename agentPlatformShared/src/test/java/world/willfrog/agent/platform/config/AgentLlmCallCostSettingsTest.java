package world.willfrog.agent.platform.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 模型调用成本热读配置：保留天数与清理开关从 agent-llm.json 热快照读取，缺省回退 365 / true。
 */
class AgentLlmCallCostSettingsTest {

    @TempDir
    Path tempDir;

    @Test
    void defaultsWhenHotSnapshotMissingOrUnreadable() {
        AgentLlmLocalConfigLoader emptyLoader = mock(AgentLlmLocalConfigLoader.class);
        when(emptyLoader.current()).thenReturn(Optional.empty());
        assertDefaults(new AgentLlmCallCostSettings(emptyLoader).snapshot());

        AgentLlmLocalConfigLoader brokenLoader = mock(AgentLlmLocalConfigLoader.class);
        when(brokenLoader.current()).thenThrow(new IllegalStateException("snapshot unavailable"));
        assertDefaults(new AgentLlmCallCostSettings(brokenLoader).snapshot());

        assertDefaults(new AgentLlmCallCostSettings(null).snapshot());
    }

    @Test
    void readsCamelCaseHotConfigThroughRealLoaderSnapshot() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "agent": {
                    "llmCallCost": {
                      "retentionDays": 7,
                      "cleanup": { "enabled": false }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        AgentLlmCallCostSettings settings = new AgentLlmCallCostSettings(loader);
        AgentLlmCallCostSettings.Snapshot snapshot = settings.snapshot();
        assertEquals(7, snapshot.retentionDays());
        assertFalse(snapshot.cleanupEnabled());
        assertEquals(7, settings.retentionDays());
        assertFalse(settings.cleanupEnabled());
    }

    @Test
    void supportsKebabCaseAndSnakeCaseJsonAliases() throws Exception {
        AgentLlmProperties kebabProps = parse("""
                {
                  "agent": {
                    "llm-call-cost": {
                      "retention-days": 30,
                      "cleanup": { "enabled": false }
                    }
                  }
                }
                """);
        AgentLlmCallCostSettings.Snapshot kebab =
                new AgentLlmCallCostSettings(loaderReturning(kebabProps)).snapshot();
        assertEquals(30, kebab.retentionDays());
        assertFalse(kebab.cleanupEnabled());

        AgentLlmProperties snakeProps = parse("""
                {
                  "agent": {
                    "llm_call_cost": {
                      "retention_days": 15,
                      "cleanup": { "enabled": true }
                    }
                  }
                }
                """);
        AgentLlmCallCostSettings.Snapshot snake =
                new AgentLlmCallCostSettings(loaderReturning(snakeProps)).snapshot();
        assertEquals(15, snake.retentionDays());
        assertTrue(snake.cleanupEnabled());
    }

    @Test
    void prefersCamelCaseSectionThroughRealLoaderWhenMultipleSpellingsPresent() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "agent": {
                    "llmCallCost": { "retentionDays": 11, "cleanup": { "enabled": false } },
                    "llm-call-cost": { "retentionDays": 22, "cleanup": { "enabled": true } },
                    "llm_call_cost": { "retentionDays": 33, "cleanup": { "enabled": true } }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        AgentLlmCallCostSettings.Snapshot snapshot = new AgentLlmCallCostSettings(loader).snapshot();
        assertEquals(11, snapshot.retentionDays());
        assertFalse(snapshot.cleanupEnabled());
    }

    @Test
    void prefersCamelCaseSectionWhenMultipleSpellingsPresent() throws Exception {
        JsonNode agent = new ObjectMapper().readTree("""
                {
                  "llmCallCost": { "retentionDays": 11, "cleanup": { "enabled": false } },
                  "llm-call-cost": { "retentionDays": 22, "cleanup": { "enabled": true } },
                  "llm_call_cost": { "retentionDays": 33, "cleanup": { "enabled": true } }
                }
                """);
        AgentLlmCallCostSettings.Snapshot snapshot =
                new AgentLlmCallCostSettings(null).snapshotFromAgentNode(agent);
        assertEquals(11, snapshot.retentionDays());
        assertFalse(snapshot.cleanupEnabled());
        JsonNode selected = AgentLlmCallCostSettings.selectLlmCallCostSection(agent);
        assertEquals(11, selected.path("retentionDays").intValue());
    }

    @Test
    void invalidValuesFallBackAndRetentionZeroIsPreserved() throws Exception {
        AgentLlmProperties negative = parse("""
                {
                  "agent": { "llmCallCost": { "retentionDays": -1 } }
                }
                """);
        assertEquals(AgentLlmCallCostSettings.DEFAULT_RETENTION_DAYS,
                new AgentLlmCallCostSettings(loaderReturning(negative)).snapshot().retentionDays());
        assertTrue(new AgentLlmCallCostSettings(loaderReturning(negative)).snapshot().cleanupEnabled());

        AgentLlmProperties zeroDays = parse("""
                {
                  "agent": {
                    "llmCallCost": {
                      "retentionDays": 0,
                      "cleanup": { "enabled": false }
                    }
                  }
                }
                """);
        AgentLlmCallCostSettings.Snapshot zero =
                new AgentLlmCallCostSettings(loaderReturning(zeroDays)).snapshot();
        assertEquals(0, zero.retentionDays(), "保留天数 0 用于测试环境验证到期清理，必须原样保留");
        assertFalse(zero.cleanupEnabled());
    }

    @Test
    void rereadsLatestHotSnapshotOnEveryCall() throws Exception {
        AgentLlmProperties first = parse("""
                { "agent": { "llmCallCost": { "retentionDays": 365, "cleanup": { "enabled": true } } } }
                """);
        AgentLlmProperties second = parse("""
                { "agent": { "llmCallCost": { "retentionDays": 3, "cleanup": { "enabled": false } } } }
                """);
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.of(first), Optional.of(second));
        AgentLlmCallCostSettings settings = new AgentLlmCallCostSettings(loader);

        AgentLlmCallCostSettings.Snapshot firstSnapshot = settings.snapshot();
        assertEquals(365, firstSnapshot.retentionDays());
        assertTrue(firstSnapshot.cleanupEnabled());

        AgentLlmCallCostSettings.Snapshot secondSnapshot = settings.snapshot();
        assertEquals(3, secondSnapshot.retentionDays());
        assertFalse(secondSnapshot.cleanupEnabled());
        verify(loader, times(2)).current();
    }

    private static void assertDefaults(AgentLlmCallCostSettings.Snapshot snapshot) {
        assertEquals(365, snapshot.retentionDays());
        assertTrue(snapshot.cleanupEnabled());
    }

    private static AgentLlmProperties parse(String json) throws Exception {
        return new ObjectMapper().readValue(json, AgentLlmProperties.class);
    }

    private static AgentLlmLocalConfigLoader loaderReturning(AgentLlmProperties properties) {
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.of(properties));
        return loader;
    }
}

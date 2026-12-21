package world.willfrog.agent.platform.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运行轨迹热读配置：四个热读项加清理停用开关从 agent-llm.json 热快照读取，缺省回退默认值，
 * 每次调用读到最新快照；平台模型服务方密钥值同时覆盖热快照端点与启动时读取的遗留键。
 */
class AgentRunTraceSettingsTest {

    @TempDir
    Path tempDir;

    @Test
    void defaultsWhenHotSnapshotMissingOrUnreadable() {
        AgentLlmLocalConfigLoader emptyLoader = mock(AgentLlmLocalConfigLoader.class);
        when(emptyLoader.current()).thenReturn(Optional.empty());
        AgentRunTraceSettings emptySettings = new AgentRunTraceSettings(emptyLoader);
        assertDefaults(emptySettings.snapshot());

        AgentLlmLocalConfigLoader brokenLoader = mock(AgentLlmLocalConfigLoader.class);
        when(brokenLoader.current()).thenThrow(new IllegalStateException("snapshot unavailable"));
        AgentRunTraceSettings brokenSettings = new AgentRunTraceSettings(brokenLoader);
        assertDefaults(brokenSettings.snapshot());
        assertTrue(brokenSettings.platformModelApiKeys().isEmpty());

        AgentRunTraceSettings noLoader = new AgentRunTraceSettings(null);
        assertDefaults(noLoader.snapshot());
    }

    @Test
    void readsCamelCaseHotConfigThroughRealLoaderSnapshot() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "agent": {
                    "runTrace": {
                      "retentionDays": 7,
                      "modelOutput": {
                        "truncateEnabled": true,
                        "maxChars": 5000
                      },
                      "rawHttpMaxChars": 2048,
                      "toolOutputMaxChars": 4096,
                      "cleanup": {
                        "enabled": false
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        AgentRunTraceSettings settings = new AgentRunTraceSettings(loader);
        AgentRunTraceSettings.Snapshot snapshot = settings.snapshot();
        assertEquals(7, snapshot.retentionDays());
        assertTrue(snapshot.modelOutputTruncateEnabled());
        assertEquals(5000, snapshot.modelOutputMaxChars());
        assertEquals(2048, snapshot.rawHttpMaxChars());
        assertEquals(4096, snapshot.toolOutputMaxChars());
        assertFalse(snapshot.cleanupEnabled());
        assertEquals(7, settings.retentionDays());
        assertEquals(5000, settings.modelOutputMaxChars());
        assertEquals(2048, settings.rawHttpMaxChars());
        assertEquals(4096, settings.toolOutputMaxChars());
        assertFalse(settings.cleanupEnabled());
    }

    @Test
    void supportsKebabCaseAndSnakeCaseJsonAliases() throws Exception {
        String kebabJson = """
                {
                  "agent": {
                    "run-trace": {
                      "retention-days": 30,
                      "model-output": {
                        "truncate-enabled": true,
                        "max-chars": 1234
                      },
                      "raw-http-max-chars": 4321,
                      "tool-output-max-chars": 999,
                      "cleanup": {
                        "enabled": false
                      }
                    }
                  }
                }
                """;
        AgentLlmProperties kebabProps = new ObjectMapper().readValue(kebabJson, AgentLlmProperties.class);
        AgentRunTraceSettings kebabSettings = new AgentRunTraceSettings(loaderReturning(kebabProps));
        AgentRunTraceSettings.Snapshot kebab = kebabSettings.snapshot();
        assertEquals(30, kebab.retentionDays());
        assertTrue(kebab.modelOutputTruncateEnabled());
        assertEquals(1234, kebab.modelOutputMaxChars());
        assertEquals(4321, kebab.rawHttpMaxChars());
        assertEquals(999, kebab.toolOutputMaxChars());
        assertFalse(kebab.cleanupEnabled());

        String snakeJson = """
                {
                  "agent": {
                    "run_trace": {
                      "retention_days": 15,
                      "model_output": {
                        "truncate_enabled": false,
                        "max_chars": 77
                      },
                      "raw_http_max_chars": 888,
                      "tool_output_max_chars": 777,
                      "cleanup": {
                        "enabled": true
                      }
                    }
                  }
                }
                """;
        AgentLlmProperties snakeProps = new ObjectMapper().readValue(snakeJson, AgentLlmProperties.class);
        AgentRunTraceSettings.Snapshot snake = new AgentRunTraceSettings(loaderReturning(snakeProps)).snapshot();
        assertEquals(15, snake.retentionDays());
        assertFalse(snake.modelOutputTruncateEnabled());
        assertEquals(77, snake.modelOutputMaxChars());
        assertEquals(888, snake.rawHttpMaxChars());
        assertEquals(777, snake.toolOutputMaxChars());
        assertTrue(snake.cleanupEnabled());
    }

    @Test
    void invalidValuesFallBackAndRetentionZeroIsPreservedForExpiryTests() throws Exception {
        AgentLlmProperties negative = parse("""
                {
                  "agent": {
                    "runTrace": {
                      "retentionDays": -1,
                      "modelOutput": { "maxChars": -5 },
                      "rawHttpMaxChars": 0,
                      "toolOutputMaxChars": -10
                    }
                  }
                }
                """);
        AgentRunTraceSettings.Snapshot fallback = new AgentRunTraceSettings(loaderReturning(negative)).snapshot();
        assertEquals(AgentRunTraceSettings.DEFAULT_RETENTION_DAYS, fallback.retentionDays());
        assertFalse(fallback.modelOutputTruncateEnabled());
        assertEquals(0, fallback.modelOutputMaxChars());
        assertEquals(AgentRunTraceSettings.DEFAULT_RAW_HTTP_MAX_CHARS, fallback.rawHttpMaxChars());
        assertEquals(AgentRunTraceSettings.DEFAULT_TOOL_OUTPUT_MAX_CHARS, fallback.toolOutputMaxChars());
        assertTrue(fallback.cleanupEnabled());

        AgentLlmProperties zeroDays = parse("""
                {
                  "agent": {
                    "runTrace": {
                      "retentionDays": 0,
                      "cleanup": { "enabled": false }
                    }
                  }
                }
                """);
        AgentRunTraceSettings.Snapshot zero = new AgentRunTraceSettings(loaderReturning(zeroDays)).snapshot();
        assertEquals(0, zero.retentionDays(), "保留天数 0 用于测试环境验证到期清理，必须原样保留");
        assertFalse(zero.cleanupEnabled());

        AgentLlmProperties switchOff = parse("""
                {
                  "agent": {
                    "runTrace": {
                      "modelOutput": { "truncateEnabled": false, "maxChars": 5000 }
                    }
                  }
                }
                """);
        AgentRunTraceSettings switchOffSettings = new AgentRunTraceSettings(loaderReturning(switchOff));
        assertEquals(5000, switchOffSettings.modelOutputMaxChars());
        assertEquals(0, switchOffSettings.effectiveModelOutputMaxChars(),
                "开关关闭时配置的截断字数不生效");

        AgentLlmProperties switchOnZeroLimit = parse("""
                {
                  "agent": {
                    "runTrace": {
                      "modelOutput": { "truncateEnabled": true, "maxChars": 0 }
                    }
                  }
                }
                """);
        assertEquals(0, new AgentRunTraceSettings(loaderReturning(switchOnZeroLimit))
                        .effectiveModelOutputMaxChars(),
                "开关打开但字数为 0 时不截断");

        AgentLlmProperties switchOn = parse("""
                {
                  "agent": {
                    "runTrace": {
                      "modelOutput": { "truncateEnabled": true, "maxChars": 5000 }
                    }
                  }
                }
                """);
        assertEquals(5000, new AgentRunTraceSettings(loaderReturning(switchOn))
                .effectiveModelOutputMaxChars());
    }

    @Test
    void rereadsLatestHotSnapshotOnEveryCall() throws Exception {
        AgentLlmProperties first = parse("""
                {
                  "agent": {
                    "runTrace": {
                      "retentionDays": 180,
                      "rawHttpMaxChars": 100,
                      "cleanup": { "enabled": true }
                    }
                  }
                }
                """);
        AgentLlmProperties second = parse("""
                {
                  "agent": {
                    "runTrace": {
                      "retentionDays": 3,
                      "rawHttpMaxChars": 200,
                      "cleanup": { "enabled": false }
                    }
                  }
                }
                """);
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.of(first), Optional.of(second));
        AgentRunTraceSettings settings = new AgentRunTraceSettings(loader);

        AgentRunTraceSettings.Snapshot firstSnapshot = settings.snapshot();
        assertEquals(180, firstSnapshot.retentionDays());
        assertEquals(100, firstSnapshot.rawHttpMaxChars());
        assertTrue(firstSnapshot.cleanupEnabled());

        AgentRunTraceSettings.Snapshot secondSnapshot = settings.snapshot();
        assertEquals(3, secondSnapshot.retentionDays());
        assertEquals(200, secondSnapshot.rawHttpMaxChars());
        assertFalse(secondSnapshot.cleanupEnabled());
        verify(loader, times(2)).current();
    }

    @Test
    void platformModelApiKeysCombineHotEndpointsAndStartupLegacyKey() throws Exception {
        AgentLlmProperties rotatedBefore = parse("""
                {
                  "endpoints": {
                    "openrouter": { "apiKey": "sk-hot-12345678" },
                    "dashscope": { "apiKey": "sk-hot-12345678" },
                    "blank": { "apiKey": "   " },
                    "missing": { }
                  }
                }
                """);
        AgentLlmProperties rotatedAfter = parse("""
                {
                  "endpoints": {
                    "openrouter": { "apiKey": "sk-rotated-87654321" }
                  }
                }
                """);
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.of(rotatedBefore), Optional.of(rotatedAfter));
        AgentRunTraceSettings settings = new AgentRunTraceSettings(loader);
        ReflectionTestUtils.setField(settings, "legacyOpenAiApiKey", "legacy-key-value");

        assertEquals(List.of("sk-hot-12345678", "legacy-key-value"), settings.platformModelApiKeys());
        assertEquals(List.of("sk-rotated-87654321", "legacy-key-value"), settings.platformModelApiKeys(),
                "热快照刷新轮换后，下一次负载使用新密钥值；遗留启动配置保持不变");
    }

    private static void assertDefaults(AgentRunTraceSettings.Snapshot snapshot) {
        assertEquals(180, snapshot.retentionDays());
        assertFalse(snapshot.modelOutputTruncateEnabled());
        assertEquals(0, snapshot.modelOutputMaxChars());
        assertEquals(1_572_864, snapshot.rawHttpMaxChars());
        assertEquals(100_000, snapshot.toolOutputMaxChars());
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

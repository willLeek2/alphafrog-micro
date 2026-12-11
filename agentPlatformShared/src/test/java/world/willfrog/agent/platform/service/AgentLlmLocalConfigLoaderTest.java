package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import world.willfrog.agent.platform.context.AgentContext;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentLlmLocalConfigLoaderTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void clearModelContext() { AgentContext.clear(); }

    @Test
    void realLocalExample_shouldKeepRestOfConfigWhenPromptFilesAreIgnored() throws Exception {
        Path root = repositoryRoot();
        Path example = root.resolve("agentLangchainService/config/agent-llm.local.example.json");
        ObjectMapper mapper = new ObjectMapper();
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(mapper);
        ReflectionTestUtils.setField(loader, "configFile", example.toString());

        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals("openrouter", local.getDefaultEndpoint());
        assertEquals("moonshotai/kimi-k2.5", local.getDefaultModel());
        assertEquals("https://openrouter.ai/api/v1",
                local.getEndpoints().get("openrouter").getBaseUrl());
        AgentLlmProperties.Prompts prompts = local.getPrompts();
        assertNull(prompts.getAgentRunSystemPrompt());
        assertEquals("prompts/python/python_refine_requirements.txt",
                prompts.getPythonRefineRequirementsFile());
        assertEquals("prompts/python/dataset_field_specs.json",
                prompts.getDatasetFieldSpecsFile());
        assertTrue(prompts.getPythonRefineRequirements() == null
                || prompts.getPythonRefineRequirements().isEmpty());
        assertTrue(prompts.getDatasetFieldSpecs() == null
                || prompts.getDatasetFieldSpecs().isEmpty());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void refresh_shouldKeepConfigWhenPromptFileContentChanges() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("agent");
        Files.createDirectories(promptsDir);
        Path summaryPromptFile = promptsDir.resolve("follow_up_summary_system.txt");
        Files.writeString(summaryPromptFile, "original follow-up", StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } },
                  "prompts": {
                    "followUpSummarySystemPrompt": "file:prompts/agent/follow_up_summary_system.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertNull(loader.current().orElseThrow().getPrompts().getFollowUpSummarySystemPrompt());

        Thread.sleep(5L);
        Files.writeString(summaryPromptFile, "divergent follow-up summary prompt", StandardCharsets.UTF_8);
        loader.refresh();

        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertNull(loader.current().orElseThrow().getPrompts().getFollowUpSummarySystemPrompt());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldPublishSnapshotAppliedEventAfterReplacingOwnSnapshot() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """, StandardCharsets.UTF_8);

        java.util.concurrent.atomic.AtomicReference<AgentLlmSnapshotAppliedEvent> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        ApplicationEventPublisher publisher = event -> {
            if (event instanceof AgentLlmSnapshotAppliedEvent applied) {
                captured.set(applied);
            }
        };
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        ReflectionTestUtils.setField(loader, "eventPublisher", publisher);
        loader.load();

        AgentLlmSnapshotAppliedEvent event = captured.get();
        assertTrue(event != null);
        assertEquals("DUAL_POOL_V2",
                event.getSnapshot().getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
    }

    @Test
    void refresh_shouldConsumeNacosMemoryConfigsInsteadOfFileMtime() throws Exception {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        memory.put("agent-llm.json", """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """.getBytes(StandardCharsets.UTF_8));

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        ReflectionTestUtils.setField(loader, "nacosMemoryConfigs", memory);

        loader.load();
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertTrue(loader.hotConfigIsAuthoritative());

        memory.put("agent-llm.json", """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "LEGACY" } }
                }
                """.getBytes(StandardCharsets.UTF_8));
        loader.refresh();
        assertEquals("LEGACY",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
    }

    @Test
    void load_shouldPublishSnapshotAppliedEventBeforeReportingStateKey() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """, StandardCharsets.UTF_8);

        java.util.List<String> callOrder = new CopyOnWriteArrayList<>();
        ApplicationEventPublisher publisher = event -> {
            if (event instanceof AgentLlmSnapshotAppliedEvent) {
                callOrder.add("snapshot-applied");
            }
        };
        StringRedisTemplate redis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = org.mockito.Mockito.mock(ValueOperations.class);
        org.mockito.Mockito.when(redis.opsForValue()).thenReturn(ops);
        org.mockito.Mockito.doAnswer(invocation -> {
            callOrder.add("state-reported");
            return null;
        }).when(ops).set(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(Duration.class));

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        ReflectionTestUtils.setField(loader, "eventPublisher", publisher);
        ReflectionTestUtils.setField(loader, "redisTemplate", redis);
        ReflectionTestUtils.setField(loader, "serviceName", "agent-platform");
        ReflectionTestUtils.setField(loader, "instanceId", "pod-1");

        loader.load();

        assertEquals(java.util.List.of("snapshot-applied", "state-reported"), callOrder,
                "快照应用事件必须先于 Redis 状态键写入，否则状态键往返期间业务准入仍是旧上限");
    }

    @Test
    void refresh_shouldKeepRestOfConfigWhenPromptBaseDirMissingAndFileRefsAreIgnored() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        memory.put("agent-llm.json", """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """.getBytes(StandardCharsets.UTF_8));

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "nacosMemoryConfigs", memory);
        ReflectionTestUtils.setField(loader, "meterRegistry", meterRegistry);

        loader.load();
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());

        // 内存来源没有配置文件父目录，也没有配置 agent.llm.prompt-base-dir。
        // prompts 整节的 file: 引用被忽略并清空，其余热配置照常保存。
        memory.put("agent-llm.json", """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "LEGACY" } },
                  "prompts": { "agentRunSystemPrompt": "file:prompts/agent/agent_run_system.txt" }
                }
                """.getBytes(StandardCharsets.UTF_8));
        loader.refresh();

        var applied = loader.current().orElseThrow();
        assertEquals("LEGACY",
                applied.getRuntime().getScheduler().getNewRunSchedulerVersion(),
                "忽略 prompts 本地文件引用后，其余热配置仍应生效");
        assertNull(applied.getPrompts().getAgentRunSystemPrompt(),
                "未解析的 file: 引用不得原样进入生效配置");
        assertEquals(0L, loader.promptReloadFailureCount());
        assertEquals(0.0D, meterRegistry.counter(
                "agent.prompt.config.reload.failures", "reason", "prompt_file_base_dir_missing").count());
    }

    @Test
    void load_shouldParseNewExecutionAndSemanticPromptFields() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("judge");
        Files.createDirectories(promptsDir);
        Path semanticPromptFile = promptsDir.resolve("semantic_judge_system.txt");
        String authorityText = authorityText("prompts/judge/semantic_judge_system.txt");
        Files.writeString(semanticPromptFile, authorityText, StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": {
                    "execution": {
                      "maxStaticRecoveryRetries": 2,
                      "maxRuntimeRecoveryRetries": 3,
                      "maxSemanticRecoveryRetries": 1,
                      "maxTotalRecoveryRetries": 4,
                      "staticFixEndpoint": "openrouter",
                      "staticFixModel": "openai/gpt-5.2",
                      "staticFixTemperature": 0.0
                    }
                  },
                  "prompts": {
                    "semanticJudgeSystemPromptTemplate": "file:prompts/judge/semantic_judge_system.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        var execution = local.getRuntime().getExecution();

        assertEquals(2, execution.getMaxStaticRecoveryRetries());
        assertEquals(3, execution.getMaxRuntimeRecoveryRetries());
        assertEquals(1, execution.getMaxSemanticRecoveryRetries());
        assertEquals(4, execution.getMaxTotalRecoveryRetries());
        assertEquals("openrouter", execution.getStaticFixEndpoint());
        assertEquals("openai/gpt-5.2", execution.getStaticFixModel());
        assertEquals(0.0D, execution.getStaticFixTemperature());

        assertNull(local.getPrompts().getSemanticJudgeSystemPromptTemplate());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldTolerateStaleKeysLeftByDeletedFeatures() throws Exception {
        // 线上热配置（Nacos 里的 agent-llm.json）不会跟着代码一起改：源码正则预检与远程模型
        // 风险打分已经删除，但 Beta 热配置里仍带着 staticPrecheckEnabled 以及
        // 风险打分的 python-risk-review。这样的残留键不能让整份配置加载失败，
        // 否则泳道里的 agent 服务会退回代码默认值、模型路由全错。
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": {
                    "execution": {
                      "staticPrecheckEnabled": true,
                      "staticFixEndpoint": "openrouter"
                    }
                  },
                  "agent": {
                    "python-risk-review": {
                      "enabled": true,
                      "endpointName": "openrouter",
                      "modelName": "x",
                      "threshold": 50
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var execution = loader.current().orElseThrow().getRuntime().getExecution();
        assertEquals("openrouter", execution.getStaticFixEndpoint());
        assertTrue(loader.hotConfigIsAuthoritative());
    }

    @Test
    void refresh_shouldAcceptSemanticPromptWhenProjectionDiffers() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("judge");
        Files.createDirectories(promptsDir);
        Path semanticPromptFile = promptsDir.resolve("semantic_judge_system.txt");
        String authorityText = authorityText("prompts/judge/semantic_judge_system.txt");
        Files.writeString(semanticPromptFile, authorityText, StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": {
                    "execution": { "staticFixEndpoint": "openrouter" },
                    "judge": { "semanticEnabled": true }
                  },
                  "prompts": {
                    "semanticJudgeSystemPromptTemplate": "file:prompts/judge/semantic_judge_system.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();
        assertEquals("openrouter",
                loader.current().orElseThrow().getRuntime().getExecution().getStaticFixEndpoint());
        assertNull(loader.current().orElseThrow().getPrompts().getSemanticJudgeSystemPromptTemplate());

        Thread.sleep(5L);
        Files.writeString(semanticPromptFile, "divergent semantic prompt", StandardCharsets.UTF_8);
        loader.refresh();

        assertEquals("openrouter",
                loader.current().orElseThrow().getRuntime().getExecution().getStaticFixEndpoint());
        assertNull(loader.current().orElseThrow().getPrompts().getSemanticJudgeSystemPromptTemplate());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldParseFinanceMethodResolverBoundsFromTopLevel() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "financeMethodResolver": {
                    "defaultRoute": {
                      "enabled": true,
                      "endpointName": "openrouter",
                      "modelName": "openai/gpt-5.2",
                      "maxAttempts": 3
                    },
                    "catalogPromptMaxBytes": 4096,
                    "catalogPromptMaxTokens": 1024,
                    "requestMaxBytes": 6000,
                    "responseMaxBytes": 12000,
                    "maxCandidates": 5
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var resolver = loader.current().orElseThrow().getFinanceMethodResolver();
        assertEquals(4096, resolver.getCatalogPromptMaxBytes());
        assertEquals(1024, resolver.getCatalogPromptMaxTokens());
        assertEquals(6000, resolver.getRequestMaxBytes());
        assertEquals(12000, resolver.getResponseMaxBytes());
        assertEquals(5, resolver.getMaxCandidates());
        assertTrue(Boolean.TRUE.equals(resolver.getDefaultRoute().getEnabled()));
        assertEquals(3, resolver.getDefaultRoute().getMaxAttempts());
    }

    @Test
    void load_shouldApplyFinanceMethodResolverBoundsDefaultsWhenOmitted() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "financeMethodResolver": {
                    "defaultRoute": { "enabled": false }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var resolver = loader.current().orElseThrow().getFinanceMethodResolver();
        assertEquals(8192, resolver.getCatalogPromptMaxBytes());
        assertEquals(2048, resolver.getCatalogPromptMaxTokens());
        assertEquals(8192, resolver.getRequestMaxBytes());
        assertEquals(16384, resolver.getResponseMaxBytes());
        assertEquals(8, resolver.getMaxCandidates());
    }

    @Test
    void load_shouldResolveFinanceMethodResolverSystemPromptFile() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("finance");
        Files.createDirectories(promptsDir);
        Path resolverPromptFile = promptsDir.resolve("finance_method_resolver_system.txt");
        String authorityText = authorityText("prompts/finance/finance_method_resolver_system.txt");
        Files.writeString(resolverPromptFile, authorityText, StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "prompts": {
                    "financeMethodResolverSystemPromptFile": "file:prompts/finance/finance_method_resolver_system.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var prompts = loader.current().orElseThrow().getPrompts();
        assertEquals("file:prompts/finance/finance_method_resolver_system.txt",
                prompts.getFinanceMethodResolverSystemPromptFile());
        assertNull(prompts.getFinanceMethodResolverSystemPrompt());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void refresh_shouldAcceptFinancePromptWhenProjectionDiffers() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("finance");
        Files.createDirectories(promptsDir);
        Path resolverPromptFile = promptsDir.resolve("finance_method_resolver_system.txt");
        String authorityText = authorityText("prompts/finance/finance_method_resolver_system.txt");
        Files.writeString(resolverPromptFile, authorityText, StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "prompts": {
                    "financeMethodResolverSystemPromptFile": "file:prompts/finance/finance_method_resolver_system.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();
        assertNull(loader.current().orElseThrow().getPrompts().getFinanceMethodResolverSystemPrompt());
        assertEquals("file:prompts/finance/finance_method_resolver_system.txt",
                loader.current().orElseThrow().getPrompts().getFinanceMethodResolverSystemPromptFile());

        Thread.sleep(5L);
        Files.writeString(resolverPromptFile, "divergent resolver prompt", StandardCharsets.UTF_8);
        loader.refresh();

        assertNull(loader.current().orElseThrow().getPrompts().getFinanceMethodResolverSystemPrompt());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldKeepInlinePlanningBodyWhenFileFieldIsBlank() throws Exception {
        String authorityText = authorityText("prompts/todo/planning_strategy_stage.txt");
        ObjectMapper mapper = new ObjectMapper();
        var root = mapper.createObjectNode();
        var promptsNode = root.putObject("prompts");
        promptsNode.put("planningStrategyStage", authorityText);
        promptsNode.put("planningStrategyStageFile", "   ");
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, mapper.writeValueAsString(root), StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(mapper);
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var prompts = loader.current().orElseThrow().getPrompts();
        assertEquals(authorityText, prompts.getPlanningStrategyStage());
        assertTrue(prompts.getPlanningStrategyStageFile().isBlank());
    }

    @Test
    void load_shouldUsePlanningFileWhenInlineBodyIsBlank() throws Exception {
        String authorityText = authorityText("prompts/todo/planning_strategy_stage.txt");
        Path promptFile = tempDir.resolve("planning_strategy_stage.txt");
        Files.writeString(promptFile, authorityText, StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper();
        var root = mapper.createObjectNode();
        var promptsNode = root.putObject("prompts");
        promptsNode.put("planningStrategyStage", "   ");
        promptsNode.put("planningStrategyStageFile", promptFile.toString());
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, mapper.writeValueAsString(root), StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(mapper);
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var prompts = loader.current().orElseThrow().getPrompts();
        assertTrue(prompts.getPlanningStrategyStage() == null
                || prompts.getPlanningStrategyStage().isBlank());
        assertEquals(promptFile.toString(), prompts.getPlanningStrategyStageFile());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldKeepConfigWhenBlankFileFieldIsTheOnlyConfiguredSource() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } },
                  "prompts": { "planningStrategyStageFile": "   " }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldKeepInlineBodyWhenBodyAndFileAreBothPresent() throws Exception {
        String authorityText = authorityText("prompts/todo/planning_strategy_stage.txt");
        Path promptFile = tempDir.resolve("planning_strategy_stage.txt");
        Files.writeString(promptFile, authorityText, StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper();
        var root = mapper.createObjectNode();
        var runtime = root.putObject("runtime").putObject("scheduler");
        runtime.put("newRunSchedulerVersion", "DUAL_POOL_V2");
        var promptsNode = root.putObject("prompts");
        promptsNode.put("planningStrategyStage", authorityText);
        promptsNode.put("planningStrategyStageFile", promptFile.toString());
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, mapper.writeValueAsString(root), StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(mapper);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        ReflectionTestUtils.setField(loader, "meterRegistry", meterRegistry);
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals("DUAL_POOL_V2", local.getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertEquals(authorityText, local.getPrompts().getPlanningStrategyStage());
        assertEquals(promptFile.toString(), local.getPrompts().getPlanningStrategyStageFile());
        assertEquals(0L, loader.promptReloadFailureCount());
        assertEquals(0.0D, meterRegistry.counter(
                "agent.prompt.config.reload.failures", "reason", "ambiguous_body_and_file").count());
    }

    @Test
    void load_shouldResolveFileReferencePlacedInFinanceBodyField() throws Exception {
        String authorityText = authorityText("prompts/finance/finance_method_resolver_system.txt");
        Path promptFile = tempDir.resolve("finance_method_resolver_system.txt");
        Files.writeString(promptFile, authorityText, StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper();
        var root = mapper.createObjectNode();
        root.putObject("prompts")
                .put("financeMethodResolverSystemPrompt", "file:" + promptFile);
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, mapper.writeValueAsString(root), StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(mapper);
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var prompts = loader.current().orElseThrow().getPrompts();
        assertNull(prompts.getFinanceMethodResolverSystemPrompt());
        assertNull(prompts.getFinanceMethodResolverSystemPromptFile());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldKeepRestOfConfigWhenPromptLocalFilesAreMissing() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "defaultEndpoint": "openrouter",
                  "defaultModel": "openai/gpt-5.2",
                  "endpoints": {
                    "openrouter": {
                      "baseUrl": "https://openrouter.example/v1",
                      "apiKey": "test-key",
                      "models": { "openai/gpt-5.2": { "displayName": "GPT" } }
                    }
                  },
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } },
                  "prompts": {
                    "agentRunSystemPrompt": "file:prompts/missing/agent_run_system.txt",
                    "dagReactSystemPrompt": "file:missing/dag.txt",
                    "pythonRefineRequirementsFile": "prompts/python/python_refine_requirements.txt",
                    "datasetFieldSpecsFile": "prompts/python/dataset_field_specs.json",
                    "financeMethodResolverSystemPromptFile": "file:prompts/finance/missing.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals("openrouter", local.getDefaultEndpoint());
        assertEquals("openai/gpt-5.2", local.getDefaultModel());
        assertEquals("https://openrouter.example/v1",
                local.getEndpoints().get("openrouter").getBaseUrl());
        assertEquals("DUAL_POOL_V2",
                local.getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertNull(local.getPrompts().getAgentRunSystemPrompt());
        assertNull(local.getPrompts().getDagReactSystemPrompt());
        assertEquals("prompts/python/python_refine_requirements.txt",
                local.getPrompts().getPythonRefineRequirementsFile());
        assertEquals("prompts/python/dataset_field_specs.json",
                local.getPrompts().getDatasetFieldSpecsFile());
        assertEquals("file:prompts/finance/missing.txt",
                local.getPrompts().getFinanceMethodResolverSystemPromptFile());
        assertTrue(local.getPrompts().getPythonRefineRequirements() == null
                || local.getPrompts().getPythonRefineRequirements().isEmpty());
        assertTrue(local.getPrompts().getDatasetFieldSpecs() == null
                || local.getPrompts().getDatasetFieldSpecs().isEmpty());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void refresh_shouldRetainLastSnapshotWhenConfigFileTemporarilyDisappears() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {"runtime":{"request":{"maxRetries":7}}}
                """, StandardCharsets.UTF_8);
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();
        assertEquals(7, loader.current().orElseThrow().getRuntime().getRequest().getMaxRetries());

        Files.delete(configFile);
        loader.refresh();

        assertEquals(7, loader.current().orElseThrow().getRuntime().getRequest().getMaxRetries());
        assertEquals(1L, loader.promptReloadFailureCount());
    }

    @Test
    void load_emptyPrompts_shouldNotTurnDefaultPathIntoPlanningBody() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, "{\"prompts\":{}}", StandardCharsets.UTF_8);
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var prompts = loader.current().orElseThrow().getPrompts();
        assertNull(prompts.getPlanningStrategyStage());
        assertNull(prompts.getPlanningStrategyStageFile());
        assertNull(prompts.getPlanningTodosStage());
        assertNull(prompts.getPlanningTodosStageFile());
    }

    @Test
    void localProjection_shouldDriveActualSystemPromptWithoutCreatingSecondTruth() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("finance");
        Files.createDirectories(promptsDir);
        Path resolverPromptFile = promptsDir.resolve("finance_method_resolver_system.txt");
        String localTemplate = authorityText("prompts/finance/finance_method_resolver_system.txt");
        Files.writeString(resolverPromptFile, localTemplate, StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "prompts": {
                    "financeMethodResolverSystemPromptFile": "file:prompts/finance/finance_method_resolver_system.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        assertNull(loader.current().orElseThrow().getPrompts().getFinanceMethodResolverSystemPrompt());
        assertEquals("file:prompts/finance/finance_method_resolver_system.txt",
                loader.current().orElseThrow().getPrompts().getFinanceMethodResolverSystemPromptFile());

        VersionedModelTestFixture versioned = new VersionedModelTestFixture();
        versioned.put("financeMethodResolverSystemPrompt", localTemplate, "RESOLVER_CATALOG");
        AgentPromptService promptService = versioned.promptService(new AgentLlmProperties(), loader);
        String template = promptService.financeMethodResolverSystemPromptVersion().body();
        assertEquals(localTemplate, template);

        String rendered = promptService.financeMethodResolverSystemPromptText("COMPACT-CATALOG").text();
        assertTrue(rendered.contains("金融方法建议器"));
        assertTrue(rendered.contains("COMPACT-CATALOG"));
        assertFalse(rendered.contains("{{RESOLVER_CATALOG}}"));
    }

    @Test
    void localProjection_shouldKeepResolverPromptVersionEqualToSelectedVersion() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("finance");
        Files.createDirectories(promptsDir);
        Path resolverPromptFile = promptsDir.resolve("finance_method_resolver_system.txt");
        String localTemplate = authorityText("prompts/finance/finance_method_resolver_system.txt");
        Files.writeString(resolverPromptFile, localTemplate, StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "prompts": {
                    "financeMethodResolverSystemPromptFile": "file:prompts/finance/finance_method_resolver_system.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        VersionedModelTestFixture versioned = new VersionedModelTestFixture();
        versioned.put("financeMethodResolverSystemPrompt", localTemplate, "RESOLVER_CATALOG");
        AgentPromptService promptService = versioned.promptService(new AgentLlmProperties(), loader);

        AgentAiServiceFactory aiServiceFactory = org.mockito.Mockito.mock(AgentAiServiceFactory.class);
        FinanceMethodResolverModelResolver modelResolver = org.mockito.Mockito.mock(FinanceMethodResolverModelResolver.class);
        AgentRunObservabilityService observability = org.mockito.Mockito.mock(AgentRunObservabilityService.class);
        dev.langchain4j.model.chat.ChatModel chatModel = org.mockito.Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);

        world.willfrog.agent.platform.config.StageLlmConfig stage = new world.willfrog.agent.platform.config.StageLlmConfig();
        stage.setEndpointName("e2e-endpoint");
        stage.setModelName("e2e-model");
        org.mockito.Mockito.when(modelResolver.resolveCandidates(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.List.of(
                new FinanceMethodResolverModelResolver.ResolvedStageModel(
                        stage, FinanceMethodResolverModelResolver.ModelSource.STAGE_CONFIG)));
        AgentLlmResolver.ResolvedLlm resolved = new AgentLlmResolver.ResolvedLlm(
                "e2e-endpoint", "https://e2e.example.com/v1", "e2e-model", "key", "", java.util.List.of(), null);
        org.mockito.Mockito.when(aiServiceFactory.resolveLlm("e2e-endpoint", "e2e-model")).thenReturn(resolved);
        org.mockito.Mockito.when(aiServiceFactory.buildChatModelWithProviderOrderAndTemperature(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(versioned.archived(chatModel, "e2e-endpoint"));
        org.mockito.Mockito.when(chatModel.chat(org.mockito.ArgumentMatchers.anyList())).thenReturn(
                dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(new dev.langchain4j.data.message.AiMessage("{\"status\":\"NO_ADVICE\",\"candidates\":[]}"))
                        .build());

        FinanceMethodResolverModelService service = new FinanceMethodResolverModelService(
                new ObjectMapper(), aiServiceFactory, modelResolver, promptService, observability);
        versioned.inject(service);

        var result = service.resolve("query", null, "E2E-CATALOG");

        var ok = org.junit.jupiter.api.Assertions.assertInstanceOf(
                world.willfrog.agent.platform.finance.FinanceMethodResolverClient.Ok.class, result);
        String expectedDigest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(localTemplate.getBytes(StandardCharsets.UTF_8)));
        assertEquals(expectedDigest, ok.resolverPromptVersion());
        assertEquals(localTemplate, promptService.financeMethodResolverSystemPromptVersion().body());

        byte[] classpathBytes = PromptBatchBodies.loadResource(
                "prompts/finance/finance_method_resolver_system.txt").getBytes(StandardCharsets.UTF_8);
        String classpathDigest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(classpathBytes));
        assertEquals(classpathDigest, ok.resolverPromptVersion(),
                "本测试明确选用导入投影的同一正文版本，运行时摘要必须对应该版本");

        org.mockito.ArgumentCaptor<java.util.List<dev.langchain4j.data.message.ChatMessage>> captor =
                org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        org.mockito.Mockito.verify(chatModel).chat(captor.capture());
        var systemMessage = (dev.langchain4j.data.message.SystemMessage) captor.getValue().get(0);
        assertEquals(localTemplate.replace("{{RESOLVER_CATALOG}}", "E2E-CATALOG"), systemMessage.text());
    }

    @Test
    void load_shouldDefaultRequiresAdjFactorEnabledToFalseWhenOmitted() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": {
                    "parallel": {
                      "toolWeightedLimit": {
                        "enabled": true,
                        "tools": {
                          "getStockDaily": { "weight": 2 },
                          "getEtfAdj": { "weight": 2, "requiresAdjFactorEnabled": true }
                        }
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var tools = loader.current().orElseThrow()
                .getRuntime().getParallel().getToolWeightedLimit().getTools();
        assertFalse(tools.get("getStockDaily").isRequiresAdjFactorEnabled());
        assertFalse(tools.get("getStockDaily").getRequiresAdjFactorEnabled());
        assertTrue(tools.get("getEtfAdj").isRequiresAdjFactorEnabled());
    }

    @Test
    void load_shouldParseRunBudgetFields() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": {
                    "runBudget": {
                      "maxWallClockMs": 120000,
                      "maxLlmCalls": 10,
                      "maxToolCalls": 60,
                      "maxTokens": 50000,
                      "maxHttpAttemptsPerLogicalCall": 3
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        AgentLlmProperties.RunBudget runBudget = loader.current().orElseThrow()
                .getRuntime().getRunBudget();
        assertEquals(120000L, runBudget.getMaxWallClockMs());
        assertEquals(10L, runBudget.getMaxLlmCalls());
        assertEquals(60L, runBudget.getMaxToolCalls());
        assertEquals(50000L, runBudget.getMaxTokens());
        assertEquals(3, runBudget.getMaxHttpAttemptsPerLogicalCall());
    }

    @Test
    void load_shouldParseDataFreshnessFields() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "dataFreshness": {
                    "startDate": "2020-01-01",
                    "endDate": "2026-05-25",
                    "asOfDate": "2026-05-25",
                    "description": "覆盖股票、指数、ETF、基金等本地已爬取数据"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        AgentLlmProperties.DataFreshness freshness = loader.current().orElseThrow().getDataFreshness();
        assertEquals("2020-01-01", freshness.getStartDate());
        assertEquals("2026-05-25", freshness.getEndDate());
        assertEquals("2026-05-25", freshness.getAsOfDate());
        assertEquals("覆盖股票、指数、ETF、基金等本地已爬取数据", freshness.getDescription());
    }

    @Test
    void load_shouldParseMarketDataToolFlags() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "agent": {
                    "call-raw-content": {
                      "ttl-seconds": 7200
                    }
                  },
                  "tools": {
                    "market-data": {
                      "dataset": {
                        "enabled": true
                      },
                      "batch": {
                        "emit-manifest": true
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        AgentLlmProperties.MarketData marketData = loader.current().orElseThrow()
                .getTools().getMarketData();
        assertTrue(Boolean.TRUE.equals(marketData.getDataset().getEnabled()));
        assertTrue(Boolean.TRUE.equals(marketData.getBatch().getEmitManifest()));
        assertEquals(7200L, loader.current().orElseThrow()
                .getAgent().getCallRawContent().getTtlSeconds());
    }

    @Test
    void load_shouldParseAdvancedMarketDataHotConfigAndTolerateInvalidParallelValue() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": {
                    "parallel": {
                      "maxParallelQueriesInAdvancedMode": "abc"
                    }
                  },
                  "tools": {
                    "market-data": {
                      "advanced": {
                        "preview-rows": 13
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals(1, local.getRuntime().getParallel().getMaxParallelQueriesInAdvancedMode());
        assertEquals(13, local.getTools().getMarketData().getAdvanced().getPreviewRows());
    }

    @Test
    void load_shouldResolveDagModeGuidancePromptFile() throws Exception {
        Path promptsDir = tempDir.resolve("prompts").resolve("todo");
        Files.createDirectories(promptsDir);
        Path guidanceFile = promptsDir.resolve("dag_mode_guidance.txt");
        String authorityText = authorityText("prompts/todo/dag_mode_guidance.txt");
        Files.writeString(guidanceFile, authorityText, StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "prompts": {
                    "dagModeGuidancePromptFile": "file:prompts/todo/dag_mode_guidance.txt"
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals("file:prompts/todo/dag_mode_guidance.txt",
                local.getPrompts().getDagModeGuidancePromptFile());
        assertNull(local.getPrompts().getDagModeGuidancePrompt());
        assertEquals(0L, loader.promptReloadFailureCount());
    }

    @Test
    void load_shouldApplyT6Defaults() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, "{}", StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals(12, local.getAgent().getWorkspace().getDump().getTtlHours());
        assertEquals(12, local.getAgent().getDataset().getTtlHours());
        assertEquals(2000, local.getTools().getResult().getMaxStringLength());
        assertEquals(3, local.getTools().getSummary().getMaxRetries());
        assertEquals(2000, local.getTools().getReread().getMaxLimit());
        assertEquals(12, local.getTools().getRawRef().getTtlHours());
        assertEquals(3, local.getRuntime().getRequest().getMaxRetries());
        assertEquals("exponential", local.getRuntime().getRequest().getRetry().getBackoffType());
        assertEquals(1000L, local.getRuntime().getRequest().getRetry().getBaseDelayMs());
        assertEquals(4000L, local.getRuntime().getRequest().getRetry().getMaxDelayMs());
        assertEquals(100L, local.getRuntime().getRequest().getRetry().getJitterMs());
    }

    @Test
    void load_shouldParseT6ConfigFields() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "agent": {
                    "workspace": { "dump": { "ttl-hours": 24 } },
                    "dataset": { "ttl-hours": 48 }
                  },
                  "tools": {
                    "result": {
                      "max-string-length": 3000,
                      "summary-model": "openai/gpt-5.2",
                      "summary-endpoint": "openrouter"
                    },
                    "summary": { "max-retries": 5 },
                    "reread": { "max-limit": 4000 },
                    "raw-ref": { "ttl-hours": 36 }
                  },
                  "runtime": {
                    "request": {
                      "max-retries": 7,
                      "retry": {
                        "backoff-type": "fixed",
                        "base-delay-ms": 500,
                        "max-delay-ms": 2000,
                        "jitter-ms": 50
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals(24, local.getAgent().getWorkspace().getDump().getTtlHours());
        assertEquals(48, local.getAgent().getDataset().getTtlHours());
        assertEquals(3000, local.getTools().getResult().getMaxStringLength());
        assertEquals("openai/gpt-5.2", local.getTools().getResult().getSummaryModel());
        assertEquals("openrouter", local.getTools().getResult().getSummaryEndpoint());
        assertEquals(5, local.getTools().getSummary().getMaxRetries());
        assertEquals(4000, local.getTools().getReread().getMaxLimit());
        assertEquals(36, local.getTools().getRawRef().getTtlHours());
        assertEquals(7, local.getRuntime().getRequest().getMaxRetries());
        assertEquals("fixed", local.getRuntime().getRequest().getRetry().getBackoffType());
        assertEquals(500L, local.getRuntime().getRequest().getRetry().getBaseDelayMs());
        assertEquals(2000L, local.getRuntime().getRequest().getRetry().getMaxDelayMs());
        assertEquals(50L, local.getRuntime().getRequest().getRetry().getJitterMs());
    }

    @Test
    void load_shouldParseRagRawRefAndRereadHotConfigFields() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "tools": {
                    "raw-ref": { "ttl-seconds": 21600 },
                    "reread": {
                      "keyword-char-limit": 3000,
                      "range-max-limit": 6000,
                      "range-min-limit-without-keyword": 3000,
                      "keyword-window-radius": 150,
                      "keyword-window-max-hits": 15
                    },
                    "rag": {
                      "visible-chars": 3000,
                      "preview-chars": 500,
                      "snippet-cap-per-doc": 3,
                      "short-doc-full-threshold": 2000
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var tools = loader.current().orElseThrow().getTools();
        assertEquals(21600, tools.getRawRef().getTtlSeconds());
        assertEquals(3000, tools.getReread().getKeywordCharLimit());
        assertEquals(6000, tools.getReread().getRangeMaxLimit());
        assertEquals(3000, tools.getReread().getRangeMinLimitWithoutKeyword());
        // 014-opt-10：keyword 命中窗口两个热配置字段的解析
        assertEquals(150, tools.getReread().getKeywordWindowRadius());
        assertEquals(15, tools.getReread().getKeywordWindowMaxHits());
        assertEquals(3000, tools.getRag().getVisibleChars());
        assertEquals(500, tools.getRag().getPreviewChars());
        assertEquals(3, tools.getRag().getSnippetCapPerDoc());
        assertEquals(2000, tools.getRag().getShortDocFullThreshold());
    }

    @Test
    void load_shouldSupportFieldAliases() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "tools": {
                    "result": {
                      "max_string_length": 1500,
                      "summary_model": "moonshotai/kimi-k2.6",
                      "summary_endpoint": "openrouter"
                    },
                    "summary": { "max_retries": 2 },
                    "reread": { "max_limit": 1500 },
                    "raw_ref": { "ttl_hours": 6 }
                  },
                  "runtime": {
                    "request": {
                      "max_retries": 4,
                      "retry": {
                        "backoff_type": "exponential",
                        "base_delay_ms": 2000,
                        "max_delay_ms": 8000,
                        "jitter_ms": 200
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals(1500, local.getTools().getResult().getMaxStringLength());
        assertEquals("moonshotai/kimi-k2.6", local.getTools().getResult().getSummaryModel());
        assertEquals("openrouter", local.getTools().getResult().getSummaryEndpoint());
        assertEquals(2, local.getTools().getSummary().getMaxRetries());
        assertEquals(1500, local.getTools().getReread().getMaxLimit());
        assertEquals(6, local.getTools().getRawRef().getTtlHours());
        assertEquals(4, local.getRuntime().getRequest().getMaxRetries());
        assertEquals("exponential", local.getRuntime().getRequest().getRetry().getBackoffType());
        assertEquals(2000L, local.getRuntime().getRequest().getRetry().getBaseDelayMs());
        assertEquals(8000L, local.getRuntime().getRequest().getRetry().getMaxDelayMs());
        assertEquals(200L, local.getRuntime().getRequest().getRetry().getJitterMs());
    }

    @Test
    void load_shouldMapToolAliasToTools() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "tool": {
                    "result": { "max-string-length": 999 }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals(999, local.getTools().getResult().getMaxStringLength());
    }

    @Test
    void load_shouldMapAgentLlmRequestToRuntimeRequest() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "agent": {
                    "llm": {
                      "request": {
                        "max-retries": 9,
                        "retry": { "base-delay-ms": 3000 }
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals(9, local.getRuntime().getRequest().getMaxRetries());
        assertEquals(3000L, local.getRuntime().getRequest().getRetry().getBaseDelayMs());
    }

    @Test
    void load_shouldPreferRuntimeRequestOverAgentLlmRequest() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "agent": { "llm": { "request": { "max-retries": 9 } } },
                  "runtime": { "request": { "max-retries": 2 } }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        assertEquals(2, loader.current().orElseThrow().getRuntime().getRequest().getMaxRetries());
    }

    @Test
    void refresh_shouldReloadT6Fields() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "tools": { "result": { "max-string-length": 1000 } }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();
        assertEquals(1000, loader.current().orElseThrow().getTools().getResult().getMaxStringLength());

        Thread.sleep(5L);
        Files.writeString(configFile, """
                {
                  "tools": { "result": { "max-string-length": 5000 } }
                }
                """, StandardCharsets.UTF_8);
        loader.refresh();

        assertEquals(5000, loader.current().orElseThrow().getTools().getResult().getMaxStringLength());
    }

    @Test
    void load_shouldFailWhenNacosEnabledButMemoryConfigsMissing() {
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);

        IllegalStateException ex = assertThrows(IllegalStateException.class, loader::load);
        assertTrue(ex.getMessage().contains("NacosMemoryConfigs"));
    }

    @Test
    void overridableDataId_shouldBeUsedForMemoryGetAndEventMatch() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        memory.put("custom-agent-llm.json", """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """.getBytes(StandardCharsets.UTF_8));
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        ReflectionTestUtils.setField(loader, "nacosMemoryConfigs", memory);
        ReflectionTestUtils.setField(loader, "dataId", "custom-agent-llm.json");

        loader.load();
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());

        memory.put("agent-llm.json", """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "LEGACY" } }
                }
                """.getBytes(StandardCharsets.UTF_8));
        loader.onApplicationEvent(new world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalConfigWrittenEvent(
                this, "", "agent-llm.json", "agent-llm.json", "test"));
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());

        memory.put("custom-agent-llm.json", """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "LEGACY" } }
                }
                """.getBytes(StandardCharsets.UTF_8));
        loader.onApplicationEvent(new world.willfrog.alphafrogmicro.common.config.nacos.NacosLocalConfigWrittenEvent(
                this, "", "custom-agent-llm.json", "custom-agent-llm.json", "test"));
        assertEquals("LEGACY",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
    }

    @Test
    void nacosEnabled_shouldIgnoreSeedFileUntilNacosWritesTheCache() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "LEGACY" } }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        ReflectionTestUtils.setField(loader, "nacosMemoryConfigs", new NacosMemoryConfigs());

        loader.load();
        assertTrue(loader.current().isEmpty(), "Nacos 启用时不得把种子文件 LEGACY 载入内存");
        assertFalse(loader.hotConfigIsAuthoritative());

        loader.refresh();
        assertTrue(loader.current().isEmpty(), "Nacos 还没写缓存时，轮询也不得偷吃种子文件");

        Files.writeString(configFile, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """, StandardCharsets.UTF_8);
        loader.applyNacosWrittenFile(configFile.toString());

        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
        assertTrue(loader.hotConfigIsAuthoritative());
    }

    @Test
    void laneProcess_shouldReadIsolatedCacheAndIgnoreSharedPath() throws Exception {
        Path shared = tempDir.resolve("agent-llm.local.json");
        Path isolated = shared.getParent().resolve("stage3-dag-0922.agent-llm.local.json");
        assertEquals(shared.getParent(), isolated.getParent());
        Files.writeString(shared, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "LEGACY" } }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(isolated, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", shared.toString());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        ReflectionTestUtils.setField(loader, "laneTrafficScopeId", "stage3-dag-0922");

        loader.applyNacosWrittenFile(shared.toString());
        assertTrue(loader.current().isEmpty(), "共用路径上的主环境缓存不得被泳道加载器当成覆盖");

        loader.applyNacosWrittenFile(isolated.toString());
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
        loader.refresh();
        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
    }

    @Test
    void snakeCaseApplicationMapper_stillBindsCamelCaseSchedulerVersion() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "runtime": { "scheduler": { "newRunSchedulerVersion": "DUAL_POOL_V2" } }
                }
                """, StandardCharsets.UTF_8);

        ObjectMapper snake = new ObjectMapper()
                .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE);
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(snake);
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        assertEquals("DUAL_POOL_V2",
                loader.current().orElseThrow().getRuntime().getScheduler().getNewRunSchedulerVersion());
    }

    @Test
    void nacosWriteToADifferentFile_shouldNotMarkAgentLlmAuthoritative() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Path other = tempDir.resolve("code-refine.json");
        Files.writeString(configFile, """
                { "runtime": { "scheduler": { "newRunSchedulerVersion": "LEGACY" } } }
                """, StandardCharsets.UTF_8);
        Files.writeString(other, "{\"ok\":true}", StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);
        loader.applyNacosWrittenFile(other.toString());

        assertTrue(loader.current().isEmpty());
        assertFalse(loader.hotConfigIsAuthoritative());
    }

    @Test
    void load_shouldTolerateMalformedJson() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, "{ invalid json }", StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        assertTrue(loader.current().isEmpty());
        assertEquals(1L, loader.promptReloadFailureCount(),
                "损坏的热加载文件必须产生可告警失败信号");
    }

    @Test
    void load_shouldTolerateMissingFile() {
        Path configFile = tempDir.resolve("agent-llm.local.json");

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        assertTrue(loader.current().isEmpty());
    }

    @Test
    void load_shouldApplyDefaultsOnExplicitNulls() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "tools": { "result": { "max-string-length": null } }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        var local = loader.current().orElseThrow();
        assertEquals(2000, local.getTools().getResult().getMaxStringLength());
    }

    @Test
    void refresh_shouldRemainConsistentUnderConcurrentRefresh() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "tools": { "result": { "max-string-length": 1000 } }
                }
                """, StandardCharsets.UTF_8);

        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        int threads = 8;
        int iterations = 100;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        AtomicReference<Exception> error = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            executor.submit(() -> {
                try {
                    for (int i = 0; i < iterations; i++) {
                        loader.refresh();
                    }
                } catch (Exception e) {
                    error.set(e);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(30, TimeUnit.SECONDS));
        executor.shutdown();
        assertNull(error.get());
        assertTrue(loader.current().isPresent());
        assertEquals(1000, loader.current().orElseThrow().getTools().getResult().getMaxStringLength());
    }

    /** 金融方法解析测试使用实际加载器、解析器、模型服务和版本渲染；版本读取、路由、模型响应及输入保存采用替身。 */
    private record RealResolverChain(
            AgentLlmLocalConfigLoader loader,
            FinanceMethodResolverModelResolver modelResolver,
            FinanceMethodResolverModelService service,
            dev.langchain4j.model.chat.ChatModel chatModel) {
    }

    private RealResolverChain realChain(Path configFile, AgentLlmProperties staticProperties) {
        AgentLlmLocalConfigLoader loader = new AgentLlmLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());
        loader.load();

        FinanceMethodResolverModelResolver modelResolver =
                new FinanceMethodResolverModelResolver(staticProperties, loader);

        AgentAiServiceFactory aiServiceFactory = org.mockito.Mockito.mock(AgentAiServiceFactory.class);
        VersionedModelTestFixture versioned = new VersionedModelTestFixture();
        versioned.put("financeMethodResolverSystemPrompt", "resolver template {{RESOLVER_CATALOG}}", "RESOLVER_CATALOG");
        AgentPromptService promptService = versioned.promptService(staticProperties, loader);
        AgentRunObservabilityService observability = org.mockito.Mockito.mock(AgentRunObservabilityService.class);
        dev.langchain4j.model.chat.ChatModel chatModel = org.mockito.Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);
        AgentLlmResolver.ResolvedLlm resolved = new AgentLlmResolver.ResolvedLlm(
                "local-endpoint", "https://local.example.com/v1", "local-model", "key", "", java.util.List.of(), null);
        org.mockito.Mockito.when(aiServiceFactory.resolveLlm(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(resolved);
        org.mockito.Mockito.when(aiServiceFactory.buildChatModelWithProviderOrderAndTemperature(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(versioned.archived(chatModel, "local-endpoint"));
        org.mockito.Mockito.when(chatModel.chat(org.mockito.ArgumentMatchers.anyList())).thenReturn(
                dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(new dev.langchain4j.data.message.AiMessage("{\"status\":\"NO_ADVICE\",\"candidates\":[]}"))
                        .build());

        FinanceMethodResolverModelService service = new FinanceMethodResolverModelService(
                new ObjectMapper(), aiServiceFactory, modelResolver, promptService, observability);
        versioned.inject(service);
        return new RealResolverChain(loader, modelResolver, service, chatModel);
    }

    @Test
    void localSection_shouldDriveDefaultRouteAndBoundsThroughRealChain() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "financeMethodResolver": {
                    "defaultRoute": {
                      "enabled": true,
                      "endpointName": "local-endpoint",
                      "modelName": "local-model"
                    },
                    "requestMaxBytes": 32
                  }
                }
                """, StandardCharsets.UTF_8);

        RealResolverChain chain = realChain(configFile, new AgentLlmProperties());

        // 路由消费：无 stage 时本地 default route 产生候选
        var candidates = chain.modelResolver().resolveCandidates();
        assertEquals(1, candidates.size());
        assertEquals(FinanceMethodResolverModelResolver.ModelSource.DEFAULT_ROUTE, candidates.get(0).source());
        assertEquals("local-endpoint", candidates.get(0).config().getEndpointName());

        // 边界消费：本地 requestMaxBytes=32 在 chat() 前触发
        var result = chain.service().resolve("query", null, "catalog");
        var error = org.junit.jupiter.api.Assertions.assertInstanceOf(
                world.willfrog.agent.platform.finance.FinanceMethodResolverClient.TechnicalError.class, result);
        assertEquals(world.willfrog.agent.platform.finance.FinanceMethodResolverClient.ErrorKind.REQUEST_TOO_LARGE,
                error.kind());
        org.mockito.Mockito.verify(chain.chatModel(), org.mockito.Mockito.never())
                .chat(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void localBoundsChange_shouldTakeEffectAfterRefresh() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "financeMethodResolver": {
                    "defaultRoute": { "enabled": true, "endpointName": "local-endpoint", "modelName": "local-model" },
                    "requestMaxBytes": 100000
                  }
                }
                """, StandardCharsets.UTF_8);

        RealResolverChain chain = realChain(configFile, new AgentLlmProperties());
        var first = chain.service().resolve("query", null, "catalog");
        org.junit.jupiter.api.Assertions.assertInstanceOf(
                world.willfrog.agent.platform.finance.FinanceMethodResolverClient.Ok.class, first);

        Thread.sleep(5L);
        Files.writeString(configFile, """
                {
                  "financeMethodResolver": {
                    "defaultRoute": { "enabled": true, "endpointName": "local-endpoint", "modelName": "local-model" },
                    "requestMaxBytes": 32
                  }
                }
                """, StandardCharsets.UTF_8);
        chain.loader().refresh();

        var second = chain.service().resolve("query", null, "catalog");
        var error = org.junit.jupiter.api.Assertions.assertInstanceOf(
                world.willfrog.agent.platform.finance.FinanceMethodResolverClient.TechnicalError.class, second);
        assertEquals(world.willfrog.agent.platform.finance.FinanceMethodResolverClient.ErrorKind.REQUEST_TOO_LARGE,
                error.kind());
    }

    @Test
    void staticConfig_shouldApplyWhenLocalFileMissing() {
        Path configFile = tempDir.resolve("missing-agent-llm.local.json");
        AgentLlmProperties staticProperties = new AgentLlmProperties();
        staticProperties.getFinanceMethodResolver().getDefaultRoute().setEnabled(true);
        staticProperties.getFinanceMethodResolver().getDefaultRoute().setEndpointName("static-endpoint");
        staticProperties.getFinanceMethodResolver().getDefaultRoute().setModelName("static-model");
        staticProperties.getFinanceMethodResolver().setRequestMaxBytes(32);

        RealResolverChain chain = realChain(configFile, staticProperties);

        var candidates = chain.modelResolver().resolveCandidates();
        assertEquals(1, candidates.size());
        assertEquals("static-endpoint", candidates.get(0).config().getEndpointName());

        var result = chain.service().resolve("query", null, "catalog");
        var error = org.junit.jupiter.api.Assertions.assertInstanceOf(
                world.willfrog.agent.platform.finance.FinanceMethodResolverClient.TechnicalError.class, result);
        assertEquals(world.willfrog.agent.platform.finance.FinanceMethodResolverClient.ErrorKind.REQUEST_TOO_LARGE,
                error.kind());
    }

    @Test
    void localResponseMaxBytesAndMaxAttempts_shouldTakeEffectThroughRealChain() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "financeMethodResolver": {
                    "defaultRoute": {
                      "enabled": true,
                      "endpointName": "local-endpoint",
                      "modelName": "local-model",
                      "maxAttempts": 1
                    },
                    "responseMaxBytes": 16
                  }
                }
                """, StandardCharsets.UTF_8);

        RealResolverChain chain = realChain(configFile, new AgentLlmProperties());

        var result = chain.service().resolve("query", null, "catalog");
        var error = org.junit.jupiter.api.Assertions.assertInstanceOf(
                world.willfrog.agent.platform.finance.FinanceMethodResolverClient.TechnicalError.class, result);
        assertEquals(world.willfrog.agent.platform.finance.FinanceMethodResolverClient.ErrorKind.BAD_JSON,
                error.kind());
        // maxAttempts=1 由真实本地配置驱动：响应超限后只调用 1 次 chat（默认 2 次则计数为 2）
        org.mockito.Mockito.verify(chain.chatModel(), org.mockito.Mockito.times(1))
                .chat(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void localMaxCandidates_shouldTakeEffectThroughRealChain() throws Exception {
        Path configFile = tempDir.resolve("agent-llm.local.json");
        Files.writeString(configFile, """
                {
                  "financeMethodResolver": {
                    "defaultRoute": { "enabled": true, "endpointName": "local-endpoint", "modelName": "local-model" },
                    "maxCandidates": 1
                  }
                }
                """, StandardCharsets.UTF_8);

        RealResolverChain chain = realChain(configFile, new AgentLlmProperties());
        String twoCandidates = "{\"status\":\"AMBIGUOUS\",\"candidates\":["
                + "{\"methodId\":\"a\",\"version\":\"1.0.0\",\"specDigest\":\"sha256:a\",\"matchReason\":\"x\"},"
                + "{\"methodId\":\"b\",\"version\":\"1.0.0\",\"specDigest\":\"sha256:b\",\"matchReason\":\"y\"}]}";
        org.mockito.Mockito.when(chain.chatModel().chat(org.mockito.ArgumentMatchers.anyList())).thenReturn(
                dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(new dev.langchain4j.data.message.AiMessage(twoCandidates))
                        .build());

        var result = chain.service().resolve("query", null, "catalog");
        var error = org.junit.jupiter.api.Assertions.assertInstanceOf(
                world.willfrog.agent.platform.finance.FinanceMethodResolverClient.TechnicalError.class, result);
        assertEquals(world.willfrog.agent.platform.finance.FinanceMethodResolverClient.ErrorKind.BAD_JSON,
                error.kind());
        assertTrue(error.message().contains("candidate count"));
    }

    private static String authorityText(String path) {
        String text = PromptBatchBodies.loadResource(path);
        assertFalse(text.isBlank(), "测试所需权威 Prompt 必须存在: " + path);
        return text;
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isDirectory(current.resolve("agentPlatformShared"))
                    && Files.isDirectory(current.resolve("agentLangchainService"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录");
    }
}

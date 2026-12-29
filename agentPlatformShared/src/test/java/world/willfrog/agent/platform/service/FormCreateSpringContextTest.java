package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import world.willfrog.agent.platform.childrun.ChildRunControlBinding;
import world.willfrog.agent.platform.coordination.RunCoordinationStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.experiment.ExperimentRunPreparation;
import world.willfrog.agent.platform.form.FormExperimentCoordinator;
import world.willfrog.agent.platform.form.FormExperimentRecord;
import world.willfrog.agent.platform.form.FormExperimentUsageReporter;
import world.willfrog.agent.platform.form.SkillCatalogDigestProvider;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLease;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ExperimentUsageReceipt;
import world.willfrog.racing.idl.RecordExperimentUsageRequest;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * 真实 Spring 上下文启动测试（T6）：在真实的 {@link AnnotationConfigApplicationContext} 里装配
 * {@link AgentRunEventService}、{@link FormExperimentCoordinator}、{@link FormExperimentUsageReporter}
 * 与真实事件持久化 Bean、事务管理器，验证三者能启动且没有循环依赖。
 *
 * <p>替身边界：持久层（{@link AgentRunMapper}、{@link AgentRunEventMapper}）用 Mockito 内存替身，
 * 外部与相邻服务（{@link AgentExperimentClient}、{@link ExperimentRunPreparation}、
 * {@link SkillCatalogDigestProvider} 提供器、租约存储等）用 Mockito 替身；
 * Redis 事件流与消息服务用空实现替身。创建路径本身、冻结协调器、使用上报器、事件追加与关闭逻辑
 * 都走真实实现。</p>
 */
class FormCreateSpringContextTest {

    private static final String USER = "user-t6";
    private static final String DEPLOYMENT_ID = "stable";
    private static final String DEPLOYMENT_GENERATION_ID = "gen-" + "c".repeat(64);

    @Test
    void contextStartsAndCreateRunSuccessAppendsPendingFormEvent() {
        Harness harness = new Harness();
        harness.experimentId = "exp-success";
        harness.evaluateValue = evaluation("not-json", "asg-success",
                ValueSourceKind.EXPERIMENT, "cand-a", 1L);
        harness.recordUsageReceipt = ExperimentUsageReceipt.newBuilder().setUsageId("usage-t6").build();

        try (AnnotationConfigApplicationContext context = harness.start()) {
            assertThat(context.getBean(AgentRunEventService.class)).isNotNull();
            assertThat(context.getBean(FormExperimentCoordinator.class)).isNotNull();
            assertThat(context.getBean(FormExperimentUsageReporter.class)).isNotNull();

            AgentRunEventService.RunCreation creation = harness.createRun("{}");

            assertThat(creation.created()).isTrue();
            AgentRun run = creation.run();
            assertThat(run.getStatus()).isEqualTo(AgentRunStatus.RECEIVED);
            Map<String, Object> ext = harness.readMap(run.getExt());
            assertThat(ext).containsKey("form_experiment");
            assertThat(ext).doesNotContainKey("form_create_state");
            assertThat(harness.events).extracting(AgentRunEvent::getEventType)
                    .contains("RUN_RECEIVED", FormExperimentCoordinator.EVENT_FORM_FALLBACK);
            AgentRunEvent fallback = harness.events.stream()
                    .filter(event -> FormExperimentCoordinator.EVENT_FORM_FALLBACK.equals(event.getEventType()))
                    .findFirst()
                    .orElseThrow();
            assertThat(fallback.getDedupeKey())
                    .isEqualTo("form-create:" + run.getId() + ":" + FormExperimentCoordinator.EVENT_FORM_FALLBACK);
            assertThat(harness.confirmCalls.get()).isEqualTo(1);
            assertThat(harness.prepareCalls.get()).isEqualTo(1);
        }
    }

    @Test
    void contextCreateRunStep4FreezeRejectionClosesRunOnceAndRecordsFailureEvent() {
        Harness harness = new Harness();
        harness.experimentId = "exp-pinned";
        when(harness.experimentClient.evaluate(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(RacingCallException.failure("PINNED_CANDIDATE_NOT_ALLOWED", "当前身份未获准指定候选"));

        try (AnnotationConfigApplicationContext context = harness.start()) {
            assertThat(context.getBean(FormExperimentCoordinator.class)).isNotNull();
            String contextJson = "{\"architectureExperimentId\":\"exp-pinned\",\"pinnedCandidateId\":\"cand-p\"}";

            assertThatThrownBy(() -> harness.createRun(contextJson))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("当前身份未获准指定候选");

            AgentRun run = harness.singleRun();
            assertThat(run.getStatus()).isEqualTo(AgentRunStatus.FAILED);
            assertThat(run.getLastError()).startsWith(FormExperimentCoordinator.UNACCEPTED_CREATE_CLOSED_PREFIX);
            assertThat(harness.closeCalls.get()).isEqualTo(1);
            assertThat(harness.confirmCalls.get()).isZero();
            assertThat(harness.prepareCalls.get()).isZero();
            assertThat(harness.events).extracting(AgentRunEvent::getEventType)
                    .contains("RUN_RECEIVED", "RUN_ENQUEUE_FAILED")
                    .doesNotContain(FormExperimentCoordinator.EVENT_FORM_FALLBACK,
                            FormExperimentCoordinator.EVENT_EVALUATE_FAILED,
                            FormExperimentCoordinator.EVENT_EVALUATE_UNCONFIRMED);
            assertThat(harness.events).filteredOn(event -> "RUN_ENQUEUE_FAILED".equals(event.getEventType()))
                    .hasSize(1);
        }
    }

    @Test
    void contextCreateRunStep5ConfirmWriteFailureReportsViaInMemoryOverload() {
        Harness harness = new Harness();
        harness.experimentId = "exp-step5";
        harness.evaluateValue = evaluation(
                "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.skill\"}",
                "asg-step5", ValueSourceKind.EXPERIMENT, "cand-b", 2L);
        harness.failConfirmWithException = true;
        harness.recordUsageReceipt = ExperimentUsageReceipt.newBuilder().setUsageId("usage-step5").build();

        try (AnnotationConfigApplicationContext context = harness.start()) {
            assertThat(context.getBean(FormExperimentUsageReporter.class)).isNotNull();

            assertThatThrownBy(() -> harness.createRun("{}"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("形态冻结记录写入失败");

            AgentRun run = harness.singleRun();
            assertThat(run.getStatus()).isEqualTo(AgentRunStatus.FAILED);
            assertThat(run.getLastError()).startsWith(FormExperimentCoordinator.UNACCEPTED_CREATE_CLOSED_PREFIX);
            assertThat(harness.closeCalls.get()).isEqualTo(1);
            assertThat(harness.confirmCalls.get()).isEqualTo(2);
            Map<String, Object> ext = harness.readMap(run.getExt());
            assertThat(ext).doesNotContainKey("form_experiment");
            assertThat(ext).doesNotContainKey("form_create_state");
            assertThat(harness.events).extracting(AgentRunEvent::getEventType)
                    .containsExactly("RUN_RECEIVED", "RUN_ENQUEUE_FAILED");

            ArgumentCaptor<String> callId = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<RecordExperimentUsageRequest> request =
                    ArgumentCaptor.forClass(RecordExperimentUsageRequest.class);
            org.mockito.Mockito.verify(harness.experimentClient)
                    .recordUsage(anyString(), callId.capture(), request.capture());
            assertThat(callId.getValue()).isEqualTo("form-usage:" + run.getId() + ":exp-step5");
            assertThat(request.getValue().getExperimentId()).isEqualTo("exp-step5");
            assertThat(request.getValue().getAssignmentId()).isEqualTo("asg-step5");
            assertThat(request.getValue().getSafetyDefault()).isFalse();
            // 内存重载不写库，所以没有任何使用补丁写库调用。
            assertThat(harness.usagePatchCalls.get()).isZero();
        }
    }

    private static EvaluationValue evaluation(String valueJson, String assignmentId,
                                              ValueSourceKind kind, String candidateId,
                                              long configurationVersion) {
        ValueSource source = ValueSource.newBuilder()
                .setKind(kind)
                .setCandidateId(candidateId)
                .setConfigurationScopeInstanceId("scope-t6")
                .setConfigurationVersion(configurationVersion)
                .build();
        return EvaluationValue.newBuilder()
                .setValueJson(valueJson)
                .setAssignmentId(assignmentId)
                .setSource(source)
                .build();
    }

    private static final class Harness {
        final ObjectMapper objectMapper = new ObjectMapper();
        final Map<String, AgentRun> runs = new ConcurrentHashMap<>();
        final List<AgentRunEvent> events = new CopyOnWriteArrayList<>();
        final Map<String, AgentRunEvent> eventsBySeq = new ConcurrentHashMap<>();
        final Map<String, AgentRunEvent> eventsByDedupe = new ConcurrentHashMap<>();
        final Set<String> dedupeKeys = ConcurrentHashMap.newKeySet();
        final AtomicInteger seqCounter = new AtomicInteger();
        final AtomicInteger eventIdCounter = new AtomicInteger();
        final AtomicInteger confirmCalls = new AtomicInteger();
        final AtomicInteger closeCalls = new AtomicInteger();
        final AtomicInteger prepareCalls = new AtomicInteger();
        final AtomicInteger usagePatchCalls = new AtomicInteger();

        String experimentId = "";
        EvaluationValue evaluateValue;
        ExperimentUsageReceipt recordUsageReceipt = ExperimentUsageReceipt.newBuilder().setUsageId("usage-1").build();
        boolean failConfirmWithException;

        AgentRunMapper runMapper;
        AgentRunEventMapper eventMapper;
        AgentExperimentClient experimentClient;
        ExperimentRunPreparation preparation;
        AgentRunEventService service;

        Harness() {
            buildMocks();
        }

        @SuppressWarnings("unchecked")
        private void buildMocks() {
            runMapper = mock(AgentRunMapper.class);
            eventMapper = mock(AgentRunEventMapper.class);
            experimentClient = mock(AgentExperimentClient.class,
                    withSettings().mockMaker("mock-maker-inline"));
            preparation = mock(ExperimentRunPreparation.class);

            when(runMapper.insert(any())).thenAnswer(invocation -> {
                AgentRun run = invocation.getArgument(0);
                runs.put(run.getId(), run);
                return 1;
            });
            when(runMapper.findById(anyString())).thenAnswer(inv ->
                    runs.get(inv.<String>getArgument(0)));
            when(runMapper.findByIdAndUser(anyString(), anyString())).thenAnswer(inv -> {
                AgentRun run = runs.get(inv.<String>getArgument(0));
                return run != null && inv.<String>getArgument(1).equals(run.getUserId()) ? run : null;
            });
            when(runMapper.findByIdAndUserForDeployment(anyString(), anyString(), anyString(),
                    nullable(String.class))).thenAnswer(inv -> runs.get(inv.<String>getArgument(0)));
            when(runMapper.confirmFormExperiment(anyString(), anyString(), anyString(), anyString(),
                    nullable(String.class), nullable(String.class), nullable(String.class)))
                    .thenAnswer(invocation -> {
                        confirmCalls.incrementAndGet();
                        if (failConfirmWithException) {
                            throw new IllegalStateException("模拟确认写入失败");
                        }
                        AgentRun run = runs.get(invocation.<String>getArgument(0));
                        if (run == null || run.getStatus() != AgentRunStatus.RECEIVED) {
                            return 0;
                        }
                        Map<String, Object> ext = readMap(run.getExt());
                        ext.put("form_experiment", objectMapper.readTree(
                                invocation.<String>getArgument(3)));
                        String promptBusinessName = invocation.getArgument(4);
                        if (promptBusinessName != null && !promptBusinessName.isBlank()) {
                            ext.put("prompt_business_name", promptBusinessName);
                        }
                        String debugOverrideJson = invocation.getArgument(5);
                        if (debugOverrideJson != null && !debugOverrideJson.isBlank()) {
                            ext.put("debug_override", objectMapper.readTree(debugOverrideJson));
                        }
                        String allowedToolsJson = invocation.getArgument(6);
                        if (allowedToolsJson != null && !allowedToolsJson.isBlank()) {
                            ext.put("allowed_tools", objectMapper.readTree(allowedToolsJson));
                        }
                        run.setExt(writeJson(ext));
                        return 1;
                    });
            when(runMapper.markFormCreateAccepted(anyString(), anyString())).thenAnswer(invocation -> {
                AgentRun run = runs.get(invocation.<String>getArgument(0));
                if (run == null || run.getStatus() != AgentRunStatus.RECEIVED) {
                    return 0;
                }
                Map<String, Object> ext = readMap(run.getExt());
                if (!"PENDING".equals(ext.get("form_create_state"))) {
                    return 0;
                }
                ext.remove("form_create_state");
                run.setExt(writeJson(ext));
                return 1;
            });
            when(runMapper.markUnacceptedCreateFailed(anyString(), anyString(), anyString()))
                    .thenAnswer(invocation -> closeRun(invocation.getArgument(0),
                            invocation.getArgument(2), false));
            when(runMapper.markUnacceptedCreateFailedIfPending(anyString(), anyString(), anyString()))
                    .thenAnswer(invocation -> closeRun(invocation.getArgument(0),
                            invocation.getArgument(2), true));
            when(runMapper.confirmFormExperimentUsage(anyString(), anyString(), anyString(), anyString(),
                    anyString())).thenAnswer(invocation -> {
                        usagePatchCalls.incrementAndGet();
                        return 1;
                    });
            when(runMapper.markUsageFirstAttempt(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(1);

            when(eventMapper.insert(any())).thenAnswer(invocation -> storeEvent(invocation.getArgument(0), false));
            when(eventMapper.insertOnce(any())).thenAnswer(invocation -> storeEvent(invocation.getArgument(0), true));
            when(eventMapper.findByRunIdAndSeq(anyString(), org.mockito.ArgumentMatchers.anyInt()))
                    .thenAnswer(inv -> eventsBySeq.get(inv.<String>getArgument(0) + ":" + inv.<Integer>getArgument(1)));
            when(eventMapper.findByRunIdAndDedupeKey(anyString(), anyString()))
                    .thenAnswer(inv -> eventsByDedupe.get(inv.<String>getArgument(0) + "|" + inv.<String>getArgument(1)));
            when(eventMapper.listByRunIdAndType(anyString(), anyString())).thenReturn(List.of());
            when(eventMapper.countEventsByTypeForRootTree(anyString(), anyString())).thenReturn(0);
            when(eventMapper.findFirstByRunIdAndType(anyString(), anyString())).thenReturn(null);

            when(experimentClient.evaluate(anyString(), anyString(), anyString(), anyString()))
                    .thenAnswer(invocation -> evaluateValue);
            when(experimentClient.recordUsage(anyString(), anyString(), any(RecordExperimentUsageRequest.class)))
                    .thenAnswer(invocation -> recordUsageReceipt);

            when(preparation.freezeContext(anyString())).thenAnswer(invocation -> objectMapper.valueToTree(Map.of(
                    "root", Map.of("root_id", invocation.getArgument(0)),
                    "target", Map.of("target_scope_instance_id", "racing-main"))));
            when(preparation.ensurePrepared(anyString())).thenAnswer(invocation -> {
                prepareCalls.incrementAndGet();
                return null;
            });
        }

        private String writeJson(Object value) {
            try {
                return objectMapper.writeValueAsString(value);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        private int closeRun(String runId, String reason, boolean requirePending) {
            AgentRun run = runs.get(runId);
            if (run == null) {
                return 0;
            }
            Map<String, Object> ext = readMap(run.getExt());
            if (requirePending && !"PENDING".equals(ext.get("form_create_state"))) {
                return 0;
            }
            closeCalls.incrementAndGet();
            run.setStatus(AgentRunStatus.FAILED);
            run.setLastError(FormExperimentCoordinator.UNACCEPTED_CREATE_CLOSED_PREFIX + reason);
            ext.remove("form_create_state");
            run.setExt(writeJson(ext));
            return 1;
        }

        private int storeEvent(AgentRunEvent event, boolean once) {
            if (once && event.getDedupeKey() != null && !event.getDedupeKey().isBlank()) {
                String key = event.getRunId() + "|" + event.getDedupeKey();
                if (!dedupeKeys.add(key)) {
                    return 0;
                }
                eventsByDedupe.putIfAbsent(key, event);
            }
            if (event.getId() == null) {
                event.setId((long) eventIdCounter.incrementAndGet());
            }
            if (event.getCreatedAt() == null) {
                event.setCreatedAt(OffsetDateTime.now());
            }
            events.add(event);
            eventsBySeq.put(event.getRunId() + ":" + event.getSeq(), event);
            return 1;
        }

        Map<String, Object> readMap(String json) {
            try {
                if (json == null || json.isBlank()) {
                    return new java.util.HashMap<>();
                }
                JsonNode node = objectMapper.readTree(json);
                if (node == null || !node.isObject()) {
                    return new java.util.HashMap<>();
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> map = objectMapper.convertValue(node, java.util.LinkedHashMap.class);
                return map == null ? new java.util.HashMap<>() : map;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        AgentRunEventService.RunCreation createRun(String contextJson) {
            return service.createRun(USER, "hello", contextJson, null, "m", "e", false,
                    "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID,
                    false, false);
        }

        AgentRun singleRun() {
            assertThat(runs).hasSize(1);
            return runs.values().iterator().next();
        }

        @SuppressWarnings("unchecked")
        AnnotationConfigApplicationContext start() {
            AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
            ObjectMapper objectMapperBean = objectMapper;
            StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
            ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(valueOperations.increment(anyString()))
                    .thenAnswer(inv -> (long) seqCounter.incrementAndGet());
            AgentLlmLocalConfigLoader llmLoader = mock(AgentLlmLocalConfigLoader.class);
            when(llmLoader.hotConfigIsAuthoritative()).thenReturn(true);
            when(llmLoader.current()).thenAnswer(invocation -> {
                if (experimentId == null || experimentId.isBlank()) {
                    return Optional.empty();
                }
                world.willfrog.agent.platform.config.AgentLlmProperties properties =
                        new world.willfrog.agent.platform.config.AgentLlmProperties();
                properties.setArchitectureExperimentId(experimentId);
                return Optional.of(properties);
            });
            AgentMessageService messageService = mock(AgentMessageService.class);
            AgentPromptService promptService = mock(AgentPromptService.class);
            when(promptService.snapshotDataFreshness()).thenReturn(null);
            AgentRunEventRedisStore eventRedisStore = mock(AgentRunEventRedisStore.class);
            RunCoordinationStore coordinationStore = mock(RunCoordinationStore.class);
            when(coordinationStore.ensure(anyString())).thenReturn(true);
            RunServiceLeaseStore leaseStore = mock(RunServiceLeaseStore.class);
            when(leaseStore.acquire(anyString(), anyString(), any(Duration.class)))
                    .thenAnswer(invocation -> {
                        OffsetDateTime now = OffsetDateTime.now();
                        return Optional.of(new RunServiceLease(invocation.getArgument(0),
                                invocation.getArgument(1), 1L, now, now, now.plusMinutes(5)));
                    });
            when(leaseStore.find(anyString())).thenReturn(Optional.empty());
            ProcessInstanceIdentity instanceIdentity = mock(ProcessInstanceIdentity.class);
            when(instanceIdentity.value()).thenReturn("t6-instance");
            PlatformTransactionManager transactionManager =
                    new AgentRunEventServiceTestSupport.NestedCapableTransactionManager();
            ObjectProvider<SkillCatalogDigestProvider> digestProvider = mock(ObjectProvider.class);
            when(digestProvider.getIfAvailable()).thenReturn(null);

            context.getBeanFactory().registerSingleton("t6ObjectMapper", objectMapperBean);
            context.getBeanFactory().registerSingleton("t6StringRedisTemplate", redisTemplate);
            context.registerBean(AgentRunEventPersistService.class,
                    () -> new AgentRunEventPersistService(runMapper, eventMapper,
                            transactionManager, objectMapperBean));
            context.registerBean(ExperimentRunPreparation.class, () -> preparation);
            context.registerBean(FormExperimentCoordinator.class,
                    () -> new FormExperimentCoordinator(runMapper, experimentClient, llmLoader, objectMapperBean));
            context.registerBean(FormExperimentUsageReporter.class,
                    () -> new FormExperimentUsageReporter(runMapper, eventMapper, experimentClient,
                            digestProvider, objectMapperBean));
            context.registerBean(AgentRunEventService.class, () -> {
                AgentRunEventService built = new AgentRunEventService(
                        runMapper, eventMapper, eventRedisStore, objectMapperBean,
                        redisTemplate, llmLoader, messageService, promptService,
                        transactionManager, coordinationStore, leaseStore, instanceIdentity,
                        ChildRunControlBinding.NONE, context.getBean(AgentRunEventPersistService.class));
                service = built;
                return built;
            });
            context.refresh();
            return context;
        }
    }
}

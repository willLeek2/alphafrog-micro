package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.childrun.ChildRunControlBinding;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.workflow.PlanExecutionMode;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.data.redis.core.script.RedisScript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentRunEventServiceTest extends AgentRunEventServiceTestSupport {

    @Test
    void diagnosticDatabaseReadsDoNotFlushPendingRedisEventsButOrdinaryReadStillDoes() {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.EventStoreConfig eventStoreConfig = new AgentLlmProperties.EventStoreConfig();
        eventStoreConfig.setRedisFlushBatchSize(10);
        properties.setEventStore(eventStoreConfig);
        when(llmLocalConfigLoader.current()).thenReturn(Optional.of(properties));

        AgentRunEventRedisStore realRedisStore = new AgentRunEventRedisStore(
                redisTemplate, objectMapper, llmLocalConfigLoader, 7L);
        // 这条用例不涉及子运行控制记录，子运行控制绑定用默认的空实现。
        AgentRunEventService realService = new AgentRunEventService(
                runMapper,
                eventMapper,
                realRedisStore,
                objectMapper,
                redisTemplate,
                llmLocalConfigLoader,
                messageService,
                mockPromptService,
                transactionManager,
                coordinationStore,
                leaseStore,
                instanceIdentity,
                ChildRunControlBinding.NONE
        );
        AgentRunEvent pending = new AgentRunEvent();
        pending.setRunId("r1");
        pending.setSeq(7);
        pending.setEventType("TODO_STARTED");
        pending.setPayloadJson("{}");
        realRedisStore.append(pending);

        when(eventMapper.listByRunIdAfterSeq("r1", 2, 20)).thenReturn(List.of(pending));
        when(eventMapper.listLatestByRunId("r1", 5)).thenReturn(List.of(pending));
        when(eventMapper.listByRunId("r1")).thenReturn(List.of(pending));
        when(eventMapper.findLatestByRunId("r1")).thenReturn(pending);
        when(eventMapper.findMaxSeq("r1")).thenReturn(7);

        assertEquals(List.of(pending), realService.listByRunIdAfterSeqFromDatabase("r1", 2, 20));
        assertEquals(List.of(pending), realService.listLatestByRunIdFromDatabase("r1", 5));
        assertEquals(List.of(pending), realService.listByRunIdFromDatabase("r1"));
        assertEquals(pending, realService.findLatestByRunIdFromDatabase("r1"));
        assertEquals(7, realService.findMaxSeqFromDatabase("r1"));
        verify(redisTemplate, never()).executePipelined(any(org.springframework.data.redis.core.SessionCallback.class));

        assertEquals(List.of(pending), realService.listByRunIdAfterSeq("r1", 2, 20));
        assertEquals(List.of(pending), realService.listLatestByRunId("r1", 5));
        assertEquals(List.of(pending), realService.listByRunId("r1"));
        assertEquals(pending, realService.findLatestByRunId("r1"));
        assertEquals(7, realService.findMaxSeq("r1"));
        verify(redisTemplate, never()).executePipelined(any(org.springframework.data.redis.core.SessionCallback.class));
    }

    @Test
    void append_shouldPublishLiveEventAfterInsert() throws Exception {
        AgentRun run = run("r1", "u1");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(7L);

        service.append("r1", "u1", "PLAN_READY", Map.of("ok", true));

        verify(eventRedisStore).append(any());
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq("agent:events:r1"), payloadCaptor.capture());
        Map<?, ?> envelope = objectMapper.readValue(payloadCaptor.getValue(), Map.class);
        assertEquals("r1", envelope.get("runId"));
        assertEquals(7, ((Number) envelope.get("seq")).intValue());
        assertEquals("PLAN_READY", envelope.get("eventType"));
        assertTrue(String.valueOf(envelope.get("payloadJson")).contains("\"ok\":true"));
        assertTrue(String.valueOf(envelope.get("createdAt")).contains("T"));
    }


    @Test
    void publishLiveOnly_usesSeqZeroAndRedisOnlyWithoutDatabaseWrite() throws Exception {
        service.publishLiveOnly("r1", "ANSWER_DELTA", Map.of("delta", "你好"));

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq("agent:events:r1"), payloadCaptor.capture());
        Map<?, ?> envelope = objectMapper.readValue(payloadCaptor.getValue(), Map.class);
        assertEquals("r1", envelope.get("runId"));
        assertEquals(0, ((Number) envelope.get("seq")).intValue());
        assertEquals("ANSWER_DELTA", envelope.get("eventType"));
        assertTrue(String.valueOf(envelope.get("payloadJson")).contains("你好"));
        String createdAt = String.valueOf(envelope.get("createdAt"));
        assertTrue(createdAt.endsWith("Z"), "live event timestamps must use UTC Z: " + createdAt);

        verify(redisTemplate, never()).opsForValue();
        verify(eventRedisStore, never()).append(any());
        verify(eventMapper, never()).insert(any());
        verify(runMapper, never()).findByIdAndUser(anyString(), anyString());
    }

    private Map<String, String> stubInMemoryClaimStore() {
        Map<String, String> store = new ConcurrentHashMap<>();
        org.mockito.Mockito.lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        org.mockito.Mockito.lenient().when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> store.putIfAbsent(
                        invocation.getArgument(0), invocation.getArgument(1)) == null);
        org.mockito.Mockito.lenient().when(redisTemplate.execute(
                org.mockito.ArgumentMatchers.<org.springframework.data.redis.core.script.RedisScript>any(),
                org.mockito.ArgumentMatchers.<List<String>>any(),
                org.mockito.ArgumentMatchers.<Object>any())).thenAnswer(invocation -> {
                    List<?> keys = invocation.getArgument(1);
                    Object args = invocation.getArguments().length > 2 ? invocation.getArguments()[2] : null;
                    Object rawToken = args instanceof Object[] array && array.length > 0 ? array[0] : args;
                    String token = String.valueOf(rawToken);
                    String key = String.valueOf(keys.get(0));
                    return store.remove(key, token) ? 1L : 0L;
                });
        return store;
    }

    @Test
    void answerStreamClaim_onlyOneConcurrentFinalAnswerWinsAndFollowUpCanClaimAfterRelease() throws Exception {
        Map<String, String> store = stubInMemoryClaimStore();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<String> claim = () -> {
            start.await();
            return service.tryClaimAnswerStream("r1");
        };
        try {
            Future<String> first = pool.submit(claim);
            Future<String> second = pool.submit(claim);
            start.countDown();
            String tokenA = first.get(2, TimeUnit.SECONDS);
            String tokenB = second.get(2, TimeUnit.SECONDS);
            assertTrue((tokenA != null) ^ (tokenB != null), "exactly one concurrent final answer may stream");
            String holder = tokenA != null ? tokenA : tokenB;

            service.releaseAnswerStreamClaim("r1", "wrong-token");
            assertNotNull(store.get("agent:answer_stream:claim:r1"), "wrong token must not delete claim");
            service.releaseAnswerStreamClaim("r1", holder);
            assertNull(store.get("agent:answer_stream:claim:r1"));

            String followUp = service.tryClaimAnswerStream("r1");
            assertNotNull(followUp, "follow-up final answer may stream after previous round released");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void answerStreamClaim_afterHolderCrashAndClaimKeyExpiresNextRoundCanClaim() {
        Map<String, String> store = stubInMemoryClaimStore();
        String holder = service.tryClaimAnswerStream("r2");
        assertNotNull(holder);
        assertNull(service.tryClaimAnswerStream("r2"), "still held by crashed worker before ttl expiry");

        // 持有者异常退出没有释放；模拟有效期到期后键自动消失。
        store.remove("agent:answer_stream:claim:r2");
        assertNotNull(service.tryClaimAnswerStream("r2"), "next round can claim after expiry");
    }

    @Test
    void tryClaimAnswerStream_usesSetIfAbsentWithTtlAndReturnsToken() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("agent:answer_stream:claim:r1"), anyString(),
                eq(Duration.ofSeconds(300)))).thenReturn(true);

        String token = service.tryClaimAnswerStream("r1");

        assertNotNull(token);
        verify(valueOperations).setIfAbsent(eq("agent:answer_stream:claim:r1"), eq(token),
                eq(Duration.ofSeconds(300)));
    }

    @Test
    void tryClaimAnswerStream_returnsNullWhenAlreadyClaimedOrRedisFails() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("agent:answer_stream:claim:r1"), anyString(),
                eq(Duration.ofSeconds(300)))).thenReturn(false);
        assertNull(service.tryClaimAnswerStream("r1"));

        when(valueOperations.setIfAbsent(eq("agent:answer_stream:claim:r2"), anyString(),
                eq(Duration.ofSeconds(300)))).thenThrow(new RuntimeException("redis down"));
        assertNull(service.tryClaimAnswerStream("r2"));
        assertNull(service.tryClaimAnswerStream(" "));
    }

    @Test
    void releaseAnswerStreamClaim_deletesOnlyWhenTokenStillMatches() {
        service.releaseAnswerStreamClaim("r1", "token-1");

        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(scriptCaptor.capture(),
                eq(List.of("agent:answer_stream:claim:r1")), eq("token-1"));
        String script = String.valueOf(scriptCaptor.getValue().getScriptAsString());
        assertTrue(script.contains("redis.call('get', KEYS[1]) == ARGV[1]"), "release must compare holder token");
        assertTrue(script.contains("redis.call('del', KEYS[1])"), "release must delete atomically in the same script");
    }

    @Test
    void renewAnswerStreamClaim_comparesHolderAndExtendsTtlWithAtomicLua() {
        when(redisTemplate.execute(any(RedisScript.class),
                eq(List.of("agent:answer_stream:claim:r1")), eq("token-1"), eq("300000"))).thenReturn(1L);

        assertTrue(service.renewAnswerStreamClaim("r1", "token-1"));

        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(scriptCaptor.capture(),
                eq(List.of("agent:answer_stream:claim:r1")), eq("token-1"), eq("300000"));
        String script = String.valueOf(scriptCaptor.getValue().getScriptAsString());
        assertTrue(script.contains("redis.call('get', KEYS[1]) == ARGV[1]"), "renewal must compare holder token");
        assertTrue(script.contains("redis.call('pexpire', KEYS[1], ARGV[2])"), "renewal must extend ttl");
    }

    @Test
    void renewAnswerStreamClaim_returnsFalseWhenKeyMissingOrTokenReplaced() {
        when(redisTemplate.execute(any(RedisScript.class),
                eq(List.of("agent:answer_stream:claim:r1")), eq("old-token"), eq("300000"))).thenReturn(0L);

        assertFalse(service.renewAnswerStreamClaim("r1", "old-token"));
        assertFalse(service.renewAnswerStreamClaim("r1", " "));
        assertFalse(service.renewAnswerStreamClaim(null, "token-1"));
    }

    @Test
    void answerStreamClaimRenewal_stopsAfterClaimLostOrClosed() throws Exception {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            AtomicInteger calls = new AtomicInteger();
            CountDownLatch firstRenewed = new CountDownLatch(1);
            when(redisTemplate.execute(any(RedisScript.class),
                    eq(List.of("agent:answer_stream:claim:r1")), eq("token-1"), eq("300000")))
                    .thenAnswer(invocation -> {
                        int call = calls.incrementAndGet();
                        if (call == 1) {
                            firstRenewed.countDown();
                            return 1L;
                        }
                        return 0L;
                    });
            AutoCloseable renewal = service.startAnswerStreamClaimRenewal("r1", "token-1", scheduler, 15);
            assertTrue(firstRenewed.await(2, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (calls.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(calls.get() >= 2, "renewal must run periodically");
            int callsAfterLoss = calls.get();
            Thread.sleep(90);
            assertEquals(callsAfterLoss, calls.get(), "renewal must stop after key lost or token replaced");
            renewal.close();

            CountDownLatch activeRenewal = new CountDownLatch(1);
            AtomicInteger activeCalls = new AtomicInteger();
            when(redisTemplate.execute(any(RedisScript.class),
                    eq(List.of("agent:answer_stream:claim:r2")), eq("token-2"), eq("300000")))
                    .thenAnswer(invocation -> {
                        activeCalls.incrementAndGet();
                        activeRenewal.countDown();
                        return 1L;
                    });
            AutoCloseable active = service.startAnswerStreamClaimRenewal("r2", "token-2", scheduler, 15);
            assertTrue(activeRenewal.await(2, TimeUnit.SECONDS));
            active.close();
            Thread.sleep(60);
            int callsAfterClose = activeCalls.get();
            Thread.sleep(90);
            assertEquals(callsAfterClose, activeCalls.get(), "renewal must stop after close");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void append_shouldNotFailWhenLivePublishFails() {
        AgentRun run = run("r1", "u1");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(1L);
        doThrow(new RuntimeException("redis down"))
                .when(redisTemplate)
                .convertAndSend(anyString(), anyString());

        Assertions.assertDoesNotThrow(() -> service.append("r1", "u1", "PLAN_READY", Map.of("ok", true)));
    }

    @Test
    void appendOnce_shouldPersistAndPublishFirstLogicalEvent() {
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run("r1", "u1"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(8L);

        boolean inserted = service.appendOnce(
                "r1", "u1", "TOOL_CALL_FINISHED", "r1:tc1:logical_terminal", Map.of("success", true));

        assertTrue(inserted);
        ArgumentCaptor<AgentRunEvent> eventCaptor = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventMapper).insertOnce(eventCaptor.capture());
        assertEquals("r1:tc1:logical_terminal", eventCaptor.getValue().getDedupeKey());
        assertEquals(8, eventCaptor.getValue().getSeq());
        verify(eventRedisStore).append(eventCaptor.getValue());
        verify(eventRedisStore).flush("r1");
        verify(redisTemplate).convertAndSend(eq("agent:events:r1"), anyString());
    }

    @Test
    void appendOnce_shouldHealRedisWithoutRepublishingDuplicate() {
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run("r1", "u1"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(9L);
        when(eventMapper.insertOnce(any())).thenReturn(0);
        AgentRunEvent persisted = new AgentRunEvent();
        persisted.setRunId("r1");
        persisted.setSeq(4);
        persisted.setEventType("TOOL_CALL_FINISHED");
        persisted.setDedupeKey("r1:tc1:logical_terminal");
        persisted.setPayloadJson("{\"success\":true}");
        when(eventMapper.findByRunIdAndDedupeKey("r1", "r1:tc1:logical_terminal")).thenReturn(persisted);

        boolean inserted = service.appendOnce(
                "r1", "u1", "TOOL_CALL_FINISHED", "r1:tc1:logical_terminal", Map.of("success", true));

        assertFalse(inserted);
        verify(eventRedisStore).repairMissing(persisted);
        verify(eventRedisStore, never()).append(any());
        verify(eventRedisStore, never()).flush(anyString());
        verify(redisTemplate, never()).convertAndSend(anyString(), anyString());
    }

    @Test
    void appendOnce_newRowRedisFailureWithoutCallerTransactionThrowsAfterCommit() {
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run("r1", "u1"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(8L);
        doThrow(new RuntimeException("redis down")).when(eventRedisStore).append(any());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> service.appendOnce(
                "r1", "u1", "TOOL_CALL_FINISHED", "r1:tc1:logical_terminal", Map.of("success", true)));

        assertTrue(thrown.getMessage().contains("Redis 投影失败"));
        verify(eventMapper).insertOnce(any());
    }

    @Test
    void appendOnce_newRowRedisFailureWithCallerTransactionDoesNotThrow() {
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run("r1", "u1"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(8L);
        doThrow(new RuntimeException("redis down")).when(eventRedisStore).append(any());
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        Boolean inserted = outer.execute(status -> service.appendOnce(
                "r1", "u1", "TOOL_CALL_FINISHED", "r1:tc1:logical_terminal", Map.of("success", true)));

        assertTrue(inserted);
        verify(eventMapper).insertOnce(any());
        verify(eventRedisStore).append(any());
    }

    @Test
    void appendOnce_newRowLivePublishFailureDoesNotThrow() {
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run("r1", "u1"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(8L);
        doThrow(new RuntimeException("pubsub down")).when(redisTemplate).convertAndSend(anyString(), anyString());

        assertTrue(service.appendOnce(
                "r1", "u1", "TOOL_CALL_FINISHED", "r1:tc1:logical_terminal", Map.of("success", true)));
        verify(eventRedisStore).append(any());
    }

    @Test
    void appendOnce_logicalDuplicateRepairMissingDeferredAndSwallowedWhenCallerHasTransaction() {
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run("r1", "u1"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(9L);
        when(eventMapper.insertOnce(any())).thenReturn(0);
        AgentRunEvent persisted = new AgentRunEvent();
        persisted.setRunId("r1");
        persisted.setSeq(4);
        persisted.setEventType("TOOL_CALL_FINISHED");
        persisted.setDedupeKey("r1:tc1:logical_terminal");
        when(eventMapper.findByRunIdAndDedupeKey("r1", "r1:tc1:logical_terminal")).thenReturn(persisted);
        doThrow(new RuntimeException("repair fail")).when(eventRedisStore).repairMissing(persisted);
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        Boolean inserted = outer.execute(status -> service.appendOnce(
                "r1", "u1", "TOOL_CALL_FINISHED", "r1:tc1:logical_terminal", Map.of("success", true)));

        assertFalse(inserted);
        verify(eventRedisStore).repairMissing(persisted);
        verify(eventRedisStore, never()).append(any());
    }

    @Test
    void appendOnce_logicalDuplicateRepairMissingPropagatesWithoutCallerTransaction() {
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run("r1", "u1"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:r1")).thenReturn(9L);
        when(eventMapper.insertOnce(any())).thenReturn(0);
        AgentRunEvent persisted = new AgentRunEvent();
        persisted.setRunId("r1");
        persisted.setSeq(4);
        persisted.setDedupeKey("r1:tc1:logical_terminal");
        when(eventMapper.findByRunIdAndDedupeKey("r1", "r1:tc1:logical_terminal")).thenReturn(persisted);
        doThrow(new IllegalStateException("repair fail")).when(eventRedisStore).repairMissing(persisted);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> service.appendOnce(
                "r1", "u1", "TOOL_CALL_FINISHED", "r1:tc1:logical_terminal", Map.of("success", true)));
        assertEquals("repair fail", thrown.getMessage());
    }

    @Test
    void createRun_projectsReceivedEventOnceAfterCommit() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run("r-recv", "u-recv"));

        service.createRun("u-recv", "hello", "{}",
                "idem-recv", "m", "e", false, "openrouter", 2, false, "{}",
                DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        ArgumentCaptor<AgentRunEvent> eventCaptor = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRedisStore, times(1)).append(eventCaptor.capture());
        assertEquals("RUN_RECEIVED", eventCaptor.getValue().getEventType());
        verify(eventRedisStore, never()).repairMissing(any());
    }

    @Test
    void createChildRun_projectsReceivedEventOnceAfterCommit() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        AgentRun parent = run("parent-recv", "u-recv");
        parent.setSchedulerVersion("DUAL_POOL_V2");
        parent.setExt("{}");

        createChild(parent, "child-recv", member(1, "branch-a", 0, 2, 3, 0, "call-a"));

        ArgumentCaptor<AgentRunEvent> eventCaptor = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventRedisStore, times(1)).append(eventCaptor.capture());
        assertEquals("RUN_RECEIVED", eventCaptor.getValue().getEventType());
        verify(eventRedisStore, never()).repairMissing(any());
    }

    @Test
    void extractRunConfig_shouldParseNestedContextConfig() throws Exception {
        String contextJson = objectMapper.writeValueAsString(Map.of(
                "config", Map.of(
                        "webSearch", Map.of(
                                "enabled", true,
                                "backend", "exa",
                                "strength", "fast",
                                "skipHotCache", true,
                                "skipRagPrefetch", true,
                                "maxResults", 6
                        ),
                        "codeInterpreter", Map.of(
                                "enabled", false,
                                "maxCredits", 128
                        ),
                        "smartRetrieval", Map.of("enabled", true)
                )
        ));
        String extJson = objectMapper.writeValueAsString(Map.of("context_json", contextJson));

        AgentRunEventService.RunConfig config = service.extractRunConfig(extJson);

        assertTrue(config.webSearchEnabled());
        assertEquals("exa", config.webSearchConfig().backend());
        assertEquals("fast", config.webSearchConfig().strength());
        assertTrue(config.webSearchConfig().skipHotCache());
        assertTrue(config.webSearchConfig().skipRagPrefetch());
        assertEquals(6, config.webSearchConfig().maxResults());
        assertFalse(config.codeInterpreterEnabled());
        assertEquals(128, config.codeInterpreterMaxCredits());
        assertTrue(config.smartRetrievalEnabled());
    }

    @Test
    void extractRunConfig_shouldFallbackToCompatibleDefaultsWhenConfigMissing() throws Exception {
        String extJson = objectMapper.writeValueAsString(Map.of("context_json", "{}"));

        AgentRunEventService.RunConfig config = service.extractRunConfig(extJson);

        assertFalse(config.webSearchEnabled());
        assertTrue(config.codeInterpreterEnabled());
        assertEquals(0, config.codeInterpreterMaxCredits());
        assertFalse(config.smartRetrievalEnabled());
    }

    @Test
    void extractRunConfig_shouldFallbackToDefaultsWhenContextJsonMalformed() throws Exception {
        String extJson = objectMapper.writeValueAsString(Map.of("context_json", "{broken-json"));

        AgentRunEventService.RunConfig config = service.extractRunConfig(extJson);

        assertFalse(config.webSearchEnabled());
        assertTrue(config.codeInterpreterEnabled());
        assertEquals(0, config.codeInterpreterMaxCredits());
        assertFalse(config.smartRetrievalEnabled());
    }

    @Test
    void extractExecutionMode_shouldNormalizeAliasesAndHonorSnakeCasePrecedence() throws Exception {
        assertEquals("AUTO", service.extractExecutionMode("{}"));
        assertEquals(PlanExecutionMode.AUTO, service.extractPlanExecutionMode("{}"));
        assertEquals("LINEAR", service.extractExecutionMode(objectMapper.writeValueAsString(Map.of(
                "execution_mode", "  linear  "))));
        assertEquals("DAG", service.extractExecutionMode(objectMapper.writeValueAsString(Map.of(
                "executionMode", "dAg"))));
        assertEquals("LINEAR", service.extractExecutionMode(objectMapper.writeValueAsString(Map.of(
                "execution_mode", "LINEAR",
                "executionMode", "DAG"))));
    }

    @Test
    void extractExecutionMode_shouldRejectUnsupportedValue() throws Exception {
        String ext = objectMapper.writeValueAsString(Map.of("execution_mode", "parallel"));

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.extractPlanExecutionMode(ext));

        assertEquals("unsupported_execution_mode:PARALLEL", error.getMessage());
    }

    @Test
    void createRun_shouldRejectUnsupportedExecutionModeBeforeInsert() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.createRun(
                        "u-invalid",
                        "hello",
                        "{\"execution_mode\":\"parallel\"}",
                        "idem",
                        "m",
                        "e",
                        false,
                        "openrouter",
                        2,
                        false,
                        "{}",
                        DEPLOYMENT_ID,
                        DEPLOYMENT_GENERATION_ID,
                        false,
                        false));

        assertEquals("unsupported_execution_mode:PARALLEL", error.getMessage());
        verify(runMapper, never()).insert(any());
    }

    @Test
    void createRun_shouldSnapshotDataFreshnessIntoExt() throws Exception {
        AgentLlmProperties.DataFreshness freshness = new AgentLlmProperties.DataFreshness();
        freshness.setStartDate("2020-01-01");
        freshness.setEndDate("2026-06-24");
        freshness.setAsOfDate("2026-06-24");
        freshness.setDescription("test snapshot");
        when(mockPromptService.snapshotDataFreshness()).thenReturn(freshness);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);

        // 创建这条路不再回头读一次 Run：接收事实直接跟在刚插入的那一行后面写。
        AgentRun run = run("r-test", "u-test");
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run);

        service.createRun("u-test", "hello", "{\"executionMode\":\" dag \"}",
                "idem", "m", "e", false, "openrouter", 2, false, "{}",
                DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        AgentRun captured = runCaptor.getValue();
        assertEquals("{}", captured.getExecutionCheckpointJson());
        assertEquals(0, captured.getRestartAttempt());
        Map<?, ?> ext = objectMapper.readValue(captured.getExt(), Map.class);
        assertEquals("DAG", ext.get("execution_mode"));
        assertEquals(false, ext.get("generate_artifacts"));
        assertFalse(ext.containsKey("prompt_selection"));
        assertEquals(LocalDate.now().toString(), ext.get("prompt_reference_date"));
        Map<?, ?> binding = (Map<?, ?>) ext.get("experiment_context");
        assertEquals(captured.getId(), ((Map<?, ?>) binding.get("root")).get("root_id"));
        Map<?, ?> df = (Map<?, ?>) ext.get("data_freshness");
        assertEquals("2020-01-01", df.get("start_date"));
        assertEquals("2026-06-24", df.get("end_date"));
        assertEquals("2026-06-24", df.get("as_of_date"));
        assertEquals("test snapshot", df.get("description"));
    }

    @Test
    void pythonWorkspaceSettingIsFrozenPerRunAndInheritedByChild() throws Exception {
        ReflectionTestUtils.setField(service, "pythonWorkspaceEnabled", true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run("r-workspace", "u-workspace"));

        service.createRun("u-workspace", "hello", "{}", "workspace-idem", "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID,
                DEPLOYMENT_GENERATION_ID, false, false);

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        AgentRun parent = runCaptor.getValue();
        assertTrue(objectMapper.readTree(parent.getExt()).path("python_workspace_enabled").asBoolean());

        // 新建 Run 的配置随后变化，已创建的父 Run 和由它计算的子 Run 仍保留原值。
        ReflectionTestUtils.setField(service, "pythonWorkspaceEnabled", false);
        parent.setSchedulerVersion("DUAL_POOL_V2");
        AgentRun child = createChild(parent, "workspace-child",
                member(1, "branch-a", 0, 2, 3, 0, "call-a"));
        assertTrue(objectMapper.readTree(child.getExt()).path("python_workspace_enabled").asBoolean());
        assertEquals("workspace-child", child.getId());
    }

    @Test
    void createRunFreezesRestoreObjectKeyFromVersionRow() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        world.willfrog.agent.platform.mapper.WorkspaceArchiveVersionMapper versions =
                org.mockito.Mockito.mock(world.willfrog.agent.platform.mapper.WorkspaceArchiveVersionMapper.class);
        ReflectionTestUtils.setField(service, "workspaceArchiveVersionMapper", versions);
        world.willfrog.agent.platform.entity.WorkspaceArchiveVersion version =
                new world.willfrog.agent.platform.entity.WorkspaceArchiveVersion();
        version.setVersionId("11111111-1111-1111-1111-111111111111");
        version.setLogicalWorkspaceId("22222222-2222-2222-2222-222222222222");
        version.setUserId("u-restore");
        version.setObjectKey("alphafrog-sandbox-v1/run-old/2026-01-01T00:00:00Z.tgz");
        version.setArchiveSha256("abc123");
        version.setStatus("READY");
        when(versions.findById("11111111-1111-1111-1111-111111111111")).thenReturn(version);
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run("r-restore", "u-restore"));

        service.createRun("u-restore", "hello", "{}", "restore-idem", "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID,
                null, "DUAL_POOL_V2", false, false, null,
                "11111111-1111-1111-1111-111111111111", null);

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        var ext = objectMapper.readTree(runCaptor.getValue().getExt());
        assertEquals("11111111-1111-1111-1111-111111111111",
                ext.path("workspace_restore_version_id").asText());
        assertEquals("alphafrog-sandbox-v1/run-old/2026-01-01T00:00:00Z.tgz",
                ext.path("workspace_restore_object_key").asText());
        assertEquals("abc123", ext.path("workspace_restore_sha256").asText());
        assertEquals("22222222-2222-2222-2222-222222222222",
                ext.path("workspace_restore_logical_workspace_id").asText());
    }

    @Test
    void createRunRejectsCrossAccountRestore() {
        world.willfrog.agent.platform.mapper.WorkspaceArchiveVersionMapper versions =
                org.mockito.Mockito.mock(world.willfrog.agent.platform.mapper.WorkspaceArchiveVersionMapper.class);
        ReflectionTestUtils.setField(service, "workspaceArchiveVersionMapper", versions);
        world.willfrog.agent.platform.entity.WorkspaceArchiveVersion version =
                new world.willfrog.agent.platform.entity.WorkspaceArchiveVersion();
        version.setVersionId("11111111-1111-1111-1111-111111111111");
        version.setLogicalWorkspaceId("22222222-2222-2222-2222-222222222222");
        version.setUserId("other-user");
        version.setObjectKey("alphafrog-sandbox-v1/run-old/v.tgz");
        version.setArchiveSha256("abc123");
        version.setStatus("READY");
        when(versions.findById("11111111-1111-1111-1111-111111111111")).thenReturn(version);

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () ->
                service.createRun("u-restore", "hello", "{}", null, "m", "e",
                        false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID,
                        null, "DUAL_POOL_V2", false, false, null,
                        "11111111-1111-1111-1111-111111111111", null));
        assertTrue(thrown.getMessage().contains("跨账号"));
        verify(runMapper, never()).insert(any());
    }

    @Test
    void createRunResolvesLatestRecoverableVersionFromLogicalWorkspaceId() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        world.willfrog.agent.platform.mapper.WorkspaceArchiveVersionMapper versions =
                org.mockito.Mockito.mock(world.willfrog.agent.platform.mapper.WorkspaceArchiveVersionMapper.class);
        ReflectionTestUtils.setField(service, "workspaceArchiveVersionMapper", versions);
        world.willfrog.agent.platform.entity.WorkspaceArchiveVersion version =
                new world.willfrog.agent.platform.entity.WorkspaceArchiveVersion();
        version.setVersionId("33333333-3333-3333-3333-333333333333");
        version.setLogicalWorkspaceId("22222222-2222-2222-2222-222222222222");
        version.setUserId("u-restore");
        version.setObjectKey("alphafrog-sandbox-v1/run-latest/v.tgz");
        version.setArchiveSha256("def456");
        version.setStatus("PARTIAL");
        when(versions.findLatestRecoverable("22222222-2222-2222-2222-222222222222")).thenReturn(version);
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run("r-restore-logical", "u-restore"));

        service.createRun("u-restore", "hello", "{}", null, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID,
                null, "DUAL_POOL_V2", false, false, null,
                null, "22222222-2222-2222-2222-222222222222");

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        var ext = objectMapper.readTree(runCaptor.getValue().getExt());
        assertEquals("33333333-3333-3333-3333-333333333333",
                ext.path("workspace_restore_version_id").asText());
        assertEquals("alphafrog-sandbox-v1/run-latest/v.tgz",
                ext.path("workspace_restore_object_key").asText());
        verify(versions, never()).findById(anyString());
    }

    @Test
    void createChildRunStripsCopiedWorkspaceRestoreFields() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        AgentRun parent = run("parent-restore", "u-restore");
        parent.setSchedulerVersion("DUAL_POOL_V2");
        parent.setExt(objectMapper.writeValueAsString(Map.of(
                "user_goal", "hello",
                "context_json", "{}",
                "workspace_restore_version_id", "11111111-1111-1111-1111-111111111111",
                "workspace_restore_object_key", "alphafrog-sandbox-v1/run-old/v.tgz",
                "workspace_restore_sha256", "abc123",
                "workspace_restore_logical_workspace_id", "22222222-2222-2222-2222-222222222222",
                "workspace_restore_parent_version_id", "11111111-1111-1111-1111-111111111111")));

        AgentRun child = createChild(parent, "child-restore",
                member(1, "branch-a", 0, 2, 3, 0, "call-a"));
        var ext = objectMapper.readTree(child.getExt());
        ext.fieldNames().forEachRemaining(name ->
                assertFalse(name.startsWith("workspace_restore_"), name));
    }

    @Test
    void newRunFreezesLatestNacosWorkspaceSwitchAndFailsClosedBeforeSync() throws Exception {
        ReflectionTestUtils.setField(service, "pythonWorkspaceEnabled", true);
        AgentLlmProperties disabled = objectMapper.readValue(
                "{\"agent\":{\"python-workspace\":{\"enabled\":false}}}", AgentLlmProperties.class);
        AgentLlmProperties enabled = objectMapper.readValue(
                "{\"agent\":{\"python-workspace\":{\"enabled\":true}}}", AgentLlmProperties.class);
        AtomicReference<Optional<AgentLlmProperties>> current = new AtomicReference<>(Optional.of(disabled));
        AtomicReference<Boolean> authoritative = new AtomicReference<>(true);
        when(llmLocalConfigLoader.current()).thenAnswer(ignored -> current.get());
        when(llmLocalConfigLoader.hotConfigIsAuthoritative())
                .thenAnswer(ignored -> authoritative.get());
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run("r-workspace-hot", "u-workspace-hot"));

        createWorkspaceTestRun("disabled");
        current.set(Optional.of(enabled));
        createWorkspaceTestRun("enabled");
        authoritative.set(false);
        createWorkspaceTestRun("not-synced");

        ArgumentCaptor<AgentRun> inserted = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper, org.mockito.Mockito.times(3)).insert(inserted.capture());
        List<AgentRun> runs = inserted.getAllValues();
        assertFalse(objectMapper.readTree(runs.get(0).getExt()).path("python_workspace_enabled").asBoolean());
        assertTrue(objectMapper.readTree(runs.get(1).getExt()).path("python_workspace_enabled").asBoolean());
        assertFalse(objectMapper.readTree(runs.get(2).getExt()).path("python_workspace_enabled").asBoolean());
    }

    private void createWorkspaceTestRun(String key) {
        service.createRun("u-workspace-hot", "hello", "{}", key, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID,
                DEPLOYMENT_GENERATION_ID, false, false);
    }

    /**
     * 新建的每一条 Run 都在共享候选里排队，不管它将来由哪一种调度器消费。
     *
     * <p>资格行缺了，这条 Run 在候选里没有位置；候选是三个版本共用的唯一入口，旧版本那条路
     * 也不会来补它，所以这一步必须跟着创建走。断言按创建时的那个 runId 核。</p>
     */
    @Test
    void createRun_shouldPutTheRunIntoTheSharedCandidateSet() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        AgentRun run = run("r-candidate", "u-candidate");
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run);

        service.createRun("u-candidate", "hello", "{}",
                "idem-candidate", "m", "e", false, "openrouter", 2, false, "{}",
                DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        verify(coordinationStore).ensure(runCaptor.getValue().getId());
    }

    @Test
    void createRun_shouldNotWriteDataFreshnessWhenSnapshotReturnsNull() throws Exception {
        when(mockPromptService.snapshotDataFreshness()).thenReturn(null);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);

        AgentRun run = run("r-test2", "u-test2");
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run);

        service.createRun("u-test2", "hello", "{}", "idem", "m", "e", false,
                "openrouter", 2, false, "{}", DEPLOYMENT_ID,
                DEPLOYMENT_GENERATION_ID, false, false);

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(runCaptor.getValue().getExt(), Map.class);
        assertEquals("AUTO", ext.get("execution_mode"));
        assertFalse(ext.containsKey("data_freshness"));
    }

    @Test
    void createRun_shouldFreezeExplicitArtifactRequestInExt() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run("r-artifact", "u-artifact"));

        service.createRun("u-artifact", "hello", "{}", "idem", "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID,
                DEPLOYMENT_GENERATION_ID, true, false);

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(runCaptor.getValue().getExt(), Map.class);
        assertEquals(true, ext.get("generate_artifacts"));
    }

    @Test
    void createRunMergesCapabilitySnapshotAndSetsFirstTurn() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        when(runMapper.findByIdAndUserForDeployment(
                anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(run("r-cap", "u-cap"));

        service.createRun("u-cap", "hello", "{}", "idem-cap", "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID,
                DEPLOYMENT_GENERATION_ID, "lane-a", "DUAL_POOL_V2", false, false,
                Map.of("role_key", "strategy_backtest",
                        "allowed_tools", List.of("queryMarketDb", "searchWeb"),
                        "default_tool_call_budget", 50));

        ArgumentCaptor<AgentRun> runCaptor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(runCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(runCaptor.getValue().getExt(), Map.class);
        assertEquals(1, ext.get("turn_generation"));
        assertEquals("strategy_backtest", ext.get("role_key"));
        assertEquals(false, ext.get("is_admin"));
        Assertions.assertTrue(((List<?>) ext.get("allowed_tools")).contains("queryMarketDb"));
    }

    @Test
    void refreshCapabilitySnapshotIncrementsTurnGeneration() throws Exception {
        AgentRun existing = run("r1", "u1");
        existing.setExt("{\"allowed_tools\":[\"searchWeb\"],\"turn_generation\":1,\"role_key\":\"general_research\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(existing);
        when(runMapper.updateExt(eq("r1"), eq("u1"), anyString())).thenReturn(1);

        service.refreshCapabilitySnapshot("r1", "u1", Map.of(
                "role_key", "info_collection",
                "allowed_tools", List.of("searchWeb")));

        ArgumentCaptor<String> extCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).updateExt(eq("r1"), eq("u1"), extCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(extCaptor.getValue(), Map.class);
        assertEquals(2, ext.get("turn_generation"));
        assertEquals("info_collection", ext.get("role_key"));
    }

    @Test
    void refreshCapabilitySnapshotInSkillModeIntersectsWhitelistWithRoleSnapshot() throws Exception {
        AgentRun existing = run("r1", "u1");
        existing.setExt(objectMapper.writeValueAsString(Map.of(
                "turn_generation", 1,
                "form_experiment", Map.of("applied", Map.of("mode", "SKILL_ON_DEMAND")))));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(existing);
        when(runMapper.updateExt(eq("r1"), eq("u1"), anyString())).thenReturn(1);

        service.refreshCapabilitySnapshot("r1", "u1", Map.of(
                "role_key", "strategy_backtest",
                "allowed_tools", List.of("searchWeb", "queryMarketDb"),
                "denied_tools", List.of("searchWeb")));

        ArgumentCaptor<String> extCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).updateExt(eq("r1"), eq("u1"), extCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(extCaptor.getValue(), Map.class);
        assertEquals(List.of("listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                ext.get("allowed_tools"));
        assertEquals(2, ext.get("turn_generation"));
        assertEquals("strategy_backtest", ext.get("role_key"));
    }

    @Test
    void refreshCapabilitySnapshotInSkillModeKeepsBaseToolsAllowedBySnapshot() throws Exception {
        AgentRun existing = run("r1", "u1");
        existing.setExt(objectMapper.writeValueAsString(Map.of(
                "form_experiment", Map.of("applied", Map.of("mode", "SKILL_ON_DEMAND")))));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(existing);
        when(runMapper.updateExt(eq("r1"), eq("u1"), anyString())).thenReturn(1);

        service.refreshCapabilitySnapshot("r1", "u1", Map.of(
                "allowed_tools", List.of("executePython", "queryMarketDb")));

        ArgumentCaptor<String> extCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).updateExt(eq("r1"), eq("u1"), extCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(extCaptor.getValue(), Map.class);
        assertEquals(List.of("executePython", "listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                ext.get("allowed_tools"));
    }

    @Test
    void refreshCapabilitySnapshotChildRunUsesRootFormModeAndKeepsRootLink() throws Exception {
        AgentRun child = run("child-1", "u1");
        child.setExt(objectMapper.writeValueAsString(Map.of(
                "root_run_id", "root-1",
                "turn_generation", 3)));
        AgentRun root = run("root-1", "u1");
        root.setExt(objectMapper.writeValueAsString(Map.of(
                "form_experiment", Map.of("applied", Map.of("mode", "SKILL_ON_DEMAND")))));
        when(runMapper.findByIdAndUser("child-1", "u1")).thenReturn(child);
        when(runMapper.findByIdAndUser("root-1", "u1")).thenReturn(root);
        when(runMapper.updateExt(eq("child-1"), eq("u1"), anyString())).thenReturn(1);

        service.refreshCapabilitySnapshot("child-1", "u1", Map.of(
                "allowed_tools", List.of("searchWeb"),
                "denied_tools", List.of("readFile")));

        ArgumentCaptor<String> extCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).updateExt(eq("child-1"), eq("u1"), extCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(extCaptor.getValue(), Map.class);
        assertEquals("root-1", ext.get("root_run_id"));
        assertEquals(List.of("searchWeb", "listFiles", "writeFile", "editFile", "deleteFile", "grepFiles", "queryBusinessData"),
                ext.get("allowed_tools"));
        assertEquals(4, ext.get("turn_generation"));
    }

    @Test
    void refreshCapabilitySnapshotLegacyModeKeepsSnapshotAllowedToolsAsIs() throws Exception {
        AgentRun existing = run("r1", "u1");
        existing.setExt(objectMapper.writeValueAsString(Map.of("turn_generation", 1)));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(existing);
        when(runMapper.updateExt(eq("r1"), eq("u1"), anyString())).thenReturn(1);

        service.refreshCapabilitySnapshot("r1", "u1", Map.of(
                "allowed_tools", List.of("queryMarketDb", "searchWeb")));

        ArgumentCaptor<String> extCaptor = ArgumentCaptor.forClass(String.class);
        verify(runMapper).updateExt(eq("r1"), eq("u1"), extCaptor.capture());
        Map<?, ?> ext = objectMapper.readValue(extCaptor.getValue(), Map.class);
        assertEquals(List.of("queryMarketDb", "searchWeb"), ext.get("allowed_tools"));
    }

    @Test
    void refreshCapabilitySnapshotRejectsMalformedRootFormWithoutWriting() throws Exception {
        AgentRun existing = run("r1", "u1");
        existing.setExt(objectMapper.writeValueAsString(Map.of(
                "form_experiment", Map.of("applied", Map.of("mode", "mystery_mode")))));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(existing);

        IllegalStateException failure = Assertions.assertThrows(IllegalStateException.class,
                () -> service.refreshCapabilitySnapshot("r1", "u1", Map.of("allowed_tools", List.of("searchWeb"))));

        assertTrue(failure.getMessage().contains("拒绝刷新"));
        verify(runMapper, org.mockito.Mockito.never()).updateExt(anyString(), anyString(), anyString());
    }

    @Test
    void refreshCapabilitySnapshotRejectsMalformedCurrentExtWithoutWriting() {
        AgentRun existing = run("r1", "u1");
        existing.setExt("not-json");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(existing);

        Assertions.assertThrows(IllegalStateException.class,
                () -> service.refreshCapabilitySnapshot("r1", "u1", Map.of("allowed_tools", List.of("searchWeb"))));

        verify(runMapper, org.mockito.Mockito.never()).updateExt(anyString(), anyString(), anyString());
    }

    @Test
    void extractRunConfig_shouldIntersectSavedSourcesWithPermissionSnapshot() throws Exception {
        String contextJson = objectMapper.writeValueAsString(Map.of(
                "config", Map.of(
                        "webSearch", Map.of(
                                "enabled", true,
                                "sources", List.of("external_info", "removed_provider")
                        ),
                        "smartRetrieval", Map.of(
                                "enabled", true,
                                "sources", List.of("announcement", "research_report")
                        )
                )
        ));
        String extJson = objectMapper.writeValueAsString(Map.of(
                "context_json", contextJson,
                "allowed_search_sources", List.of("external_info"),
                "allowed_retrieval_sources", List.of("announcement")
        ));

        AgentRunEventService.RunConfig config = service.extractRunConfig(extJson);

        assertTrue(config.webSearchEnabled());
        assertEquals(List.of("external_info"), config.webSearchSources());
        assertTrue(config.smartRetrievalEnabled());
        assertEquals(List.of("announcement"), config.retrievalSources());
    }

    @Test
    void extractRunConfig_shouldDisableSmartRetrievalWhenSnapshotAllowsNoRagSource() throws Exception {
        String contextJson = objectMapper.writeValueAsString(Map.of(
                "config", Map.of(
                        "smartRetrieval", Map.of(
                                "enabled", true,
                                "sources", List.of("announcement")
                        )
                )
        ));
        String extJson = objectMapper.writeValueAsString(Map.of(
                "context_json", contextJson,
                "allowed_retrieval_sources", List.of()
        ));

        AgentRunEventService.RunConfig config = service.extractRunConfig(extJson);

        assertFalse(config.smartRetrievalEnabled());
        assertTrue(config.retrievalSources().isEmpty());
    }

    @Test
    void extractRunConfig_shouldDisableLegacyWebSearchWhenNoSavedSourcesOrSnapshot() throws Exception {
        // 升级前创建的旧运行只有 webSearch.enabled，没有 sources，也没有权限快照里的允许来源；
        // 按未选来源不调用、不扣费的规则从严处理：来源为空，工具层拒绝执行。
        String contextJson = objectMapper.writeValueAsString(Map.of(
                "config", Map.of("webSearch", Map.of("enabled", true))
        ));
        String extJson = objectMapper.writeValueAsString(Map.of("context_json", contextJson));

        AgentRunEventService.RunConfig config = service.extractRunConfig(extJson);

        assertTrue(config.webSearchEnabled());
        assertTrue(config.webSearchSources().isEmpty());
        assertFalse(config.smartRetrievalEnabled());
    }

    @Test
    void extractRunConfig_shouldKeepSavedSourcesWhenSnapshotMissing() throws Exception {
        String contextJson = objectMapper.writeValueAsString(Map.of(
                "config", Map.of(
                        "webSearch", Map.of("enabled", true, "sources", List.of("external_info")),
                        "smartRetrieval", Map.of("enabled", true, "sources", List.of("announcement", "research_report"))
                )
        ));
        String extJson = objectMapper.writeValueAsString(Map.of("context_json", contextJson));

        AgentRunEventService.RunConfig config = service.extractRunConfig(extJson);

        assertEquals(List.of("external_info"), config.webSearchSources());
        assertTrue(config.smartRetrievalEnabled());
        assertEquals(List.of("announcement", "research_report"), config.retrievalSources());
    }
}

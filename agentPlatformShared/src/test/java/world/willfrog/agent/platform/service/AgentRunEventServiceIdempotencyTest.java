package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.idempotency.RunIdempotencyConflictException;
import world.willfrog.agent.platform.idempotency.RunRequestDigest;
import world.willfrog.agent.platform.idempotency.RunRequestFingerprint;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLease;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.prompt.PromptRunSelection;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 创建 Run 的幂等行为：带键时按「用户 + 键」去重，同键同摘要读回原 Run，同键异摘要直接拒绝，
 * 两种都不新建第二条；不带键（或只给空白）时行为与原来完全一样。
 */
@ExtendWith(MockitoExtension.class)
class AgentRunEventServiceIdempotencyTest {

    private static final String USER = "u-idem";
    private static final String KEY = "idem-key-1";
    private static final String DEPLOYMENT_ID = "stable";
    private static final String DEPLOYMENT_GENERATION_ID = "gen-" + "b".repeat(64);

    @Mock
    private AgentRunMapper runMapper;
    @Mock
    private AgentRunEventMapper eventMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private AgentLlmLocalConfigLoader llmLocalConfigLoader;
    @Mock
    private AgentMessageService messageService;
    @Mock
    private AgentRunEventRedisStore eventRedisStore;
    @Mock
    private AgentPromptService mockPromptService;
    private AgentRunEventServiceTestSupport.NestedCapableTransactionManager transactionManager;
    @Mock
    private RunServiceLeaseStore leaseStore;
    @Mock
    private ProcessInstanceIdentity instanceIdentity;

    private world.willfrog.agent.platform.coordination.RunCoordinationStore coordinationStore;
    private AgentRunEventService service;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        transactionManager = new AgentRunEventServiceTestSupport.NestedCapableTransactionManager();
        objectMapper = new ObjectMapper();
        coordinationStore = org.mockito.Mockito.mock(world.willfrog.agent.platform.coordination.RunCoordinationStore.class);
        org.mockito.Mockito.lenient().when(coordinationStore.ensure(anyString())).thenReturn(true);
        org.mockito.Mockito.lenient().when(instanceIdentity.value()).thenReturn("test-instance");
        org.mockito.Mockito.lenient().when(leaseStore.acquire(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    OffsetDateTime now = OffsetDateTime.now();
                    return Optional.of(new RunServiceLease(
                            invocation.getArgument(0), invocation.getArgument(1), 1L,
                            now, now, now.plusMinutes(2)));
                });
        service = new AgentRunEventService(runMapper, eventMapper, eventRedisStore, objectMapper,
                redisTemplate, llmLocalConfigLoader, messageService, mockPromptService, transactionManager,
                coordinationStore, leaseStore, instanceIdentity);
        var experimentPreparation = org.mockito.Mockito.mock(
                world.willfrog.agent.platform.experiment.ExperimentRunPreparation.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,
                "experimentRunPreparation", experimentPreparation);
        org.mockito.Mockito.lenient().when(experimentPreparation.freezeContext(anyString()))
                .thenAnswer(invocation -> objectMapper.valueToTree(java.util.Map.of(
                        "root", java.util.Map.of("root_id", invocation.getArgument(0)),
                        "target", java.util.Map.of("target_scope_instance_id", "racing-main"))));
        var formCoordinator = org.mockito.Mockito.mock(
                world.willfrog.agent.platform.form.FormExperimentCoordinator.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,
                "formExperimentCoordinator", formCoordinator);
        org.mockito.Mockito.lenient().when(formCoordinator.freezeForm(anyString(), anyString()))
                .thenAnswer(invocation -> AgentRunEventServiceTestSupport.legacyFreezeOutcome());
        org.mockito.Mockito.lenient().when(formCoordinator.confirmFormExperiment(
                        anyString(), anyString(), anyString(),
                        org.mockito.ArgumentMatchers.any(world.willfrog.agent.platform.form.FreezeOutcome.class)))
                .thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(service,
                "formExperimentUsageReporter",
                org.mockito.Mockito.mock(world.willfrog.agent.platform.form.FormExperimentUsageReporter.class));
        org.mockito.Mockito.lenient().when(runMapper.markFormCreateAccepted(anyString(), anyString()))
                .thenReturn(1);
        org.mockito.Mockito.lenient().when(runMapper.markUnacceptedCreateFailed(
                anyString(), anyString(), anyString())).thenReturn(1);
        org.mockito.Mockito.lenient().when(mockPromptService.snapshotDataFreshness()).thenReturn(null);
        stubCanonicalEventReadBack(eventMapper);
    }

    /**
     * 让「写进去的那一条」和「读回来的那一条」是同一份内容。
     *
     * <p>投射按库里读回来的那一行做，所以这两条在测试里要指向同一份内容，断言看的才是投出去的东西。
     * 真库上时间与负载文本由库决定（写入不写 created_at、负载存成 jsonb）——那部分行为由真库用例量。</p>
     */
    private static void mirrorPersistedEvent(java.util.Map<String, AgentRunEvent> persisted,
                                             AgentRunEvent event) {
        if (event != null && event.getRunId() != null && event.getSeq() != null) {
            persisted.put(event.getRunId() + ":" + event.getSeq(), event);
        }
    }

    private static void stubCanonicalEventReadBack(AgentRunEventMapper eventMapper) {
        java.util.Map<String, AgentRunEvent> persisted = new java.util.concurrent.ConcurrentHashMap<>();
        org.mockito.Mockito.lenient().doAnswer(invocation -> {
            mirrorPersistedEvent(persisted, invocation.getArgument(0));
            return 1;
        }).when(eventMapper).insert(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.lenient().doAnswer(invocation -> {
            mirrorPersistedEvent(persisted, invocation.getArgument(0));
            return 1;
        }).when(eventMapper).insertOnce(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.lenient()
                .when(eventMapper.findByRunIdAndSeq(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(invocation -> persisted.get(
                        invocation.getArgument(0) + ":" + invocation.getArgument(1)));
    }


    @Test
    void sameKeyAndSameDigestReadBackTheOriginalRun() {
        AgentRun existing = existingRun("r-original", digest("hello", "{}"));
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.run()).isSameAs(existing);
        assertThat(creation.created())
                .as("读回原来那条 Run 不算新建：上层据此不再准入、不再启动")
                .isFalse();
        verify(runMapper, never()).insert(any());
        verify(eventMapper, never()).insert(any());
        verify(messageService, never()).createInitialMessage(anyString(), anyString());
    }

    @Test
    void sameKeyWithDifferentContentIsRejectedWithoutCreatingASecondRun() {
        AgentRun existing = existingRun("r-original", digest("hello", "{}"));
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);

        assertThatThrownBy(() -> service.createRun(USER, "hello but different", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false))
                .isInstanceOf(RunIdempotencyConflictException.class)
                .hasMessageContaining("r-original");
        verify(runMapper, never()).insert(any());
    }

    @Test
    void legacyRunWithoutDigestIsNotReused() {
        AgentRun existing = existingRun("r-legacy", null);
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);

        assertThatThrownBy(() -> service.createRun(USER, "hello", "{}", KEY, "m", "e", false,
                "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false))
                .as("存量 Run 没有摘要，凭现在的数据算不出它当时是什么请求，只能拒绝")
                .isInstanceOf(RunIdempotencyConflictException.class);
    }

    @Test
    void concurrentDuplicateReadsBackTheWinnerInsteadOfFailing() {
        AgentRun winner = existingRun("r-winner", digest("hello", "{}"));
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(null, winner);
        when(runMapper.insert(any())).thenThrow(new DuplicateKeyException("同键并发"));

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.run()).isSameAs(winner);
        assertThat(creation.created()).isFalse();
        verify(runMapper).insert(any());
    }

    @Test
    void hiddenRunWithSameKeyInsertsANewRunId() {
        stubFreshCreate();
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(null);

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.created()).isTrue();
        ArgumentCaptor<AgentRun> insertedRun = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(insertedRun.capture());
        String newRunId = insertedRun.getValue().getId();
        assertThat(newRunId).isNotBlank().isNotEqualTo("r-hidden");
        assertThat(insertedRun.getValue().getIdempotencyKey()).isEqualTo(KEY);

        ArgumentCaptor<AgentRunEvent> insertedEvent = ArgumentCaptor.forClass(AgentRunEvent.class);
        verify(eventMapper).insert(insertedEvent.capture());
        assertThat(insertedEvent.getValue().getRunId()).isEqualTo(newRunId);

        ArgumentCaptor<String> messageRunId = ArgumentCaptor.forClass(String.class);
        verify(messageService).createInitialMessage(messageRunId.capture(), org.mockito.ArgumentMatchers.eq("hello"));
        assertThat(messageRunId.getValue()).isEqualTo(newRunId);

        org.mockito.ArgumentCaptor<String> ensuredRunId = ArgumentCaptor.forClass(String.class);
        verify(coordinationStore).ensure(ensuredRunId.capture());
        assertThat(ensuredRunId.getValue()).isEqualTo(newRunId);

        verify(runMapper, never()).hideUnarchived(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void blankKeyBehavesLikeNoKeyAtAll() {
        stubFreshCreate();

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", "   ", "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.created()).isTrue();
        verify(runMapper, never()).findByUserIdempotencyKey(anyString(), anyString());
        ArgumentCaptor<AgentRun> captor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(captor.capture());
        assertThat(captor.getValue().getIdempotencyKey()).isNull();
        assertThat(captor.getValue().getRequestDigest()).isNull();
    }

    @Test
    void newRunWithKeyStoresKeyAndDigest() {
        stubFreshCreate();

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.created()).isTrue();
        ArgumentCaptor<AgentRun> captor = ArgumentCaptor.forClass(AgentRun.class);
        verify(runMapper).insert(captor.capture());
        assertThat(captor.getValue().getIdempotencyKey()).isEqualTo(KEY);
        assertThat(captor.getValue().getRequestDigest()).isEqualTo(digest("hello", "{}"));
    }

    /**
     * 同键读回时把接收事实补投一次：这是「库里有、事件流里没有」最容易碰上的那条路。
     *
     * <p>补投发生在读回路径上，所以只写持久事件流，不再发一次实时事件——订阅端已经看过的
     * 那一条不该因为补投再出现一次。</p>
     */
    @Test
    void sameKeyReadBackAlsoReprojectsTheReceivedFact() {
        AgentRun existing = existingRun("r-original", digest("hello", "{}"));
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);
        AgentRunEvent received = new AgentRunEvent();
        received.setId(7L);
        received.setRunId("r-original");
        received.setSeq(1);
        received.setEventType("RUN_RECEIVED");
        received.setPayloadJson("{}");
        received.setCreatedAt(java.time.OffsetDateTime.now());
        when(eventMapper.findFirstByRunIdAndType("r-original", "RUN_RECEIVED")).thenReturn(received);

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.created()).isFalse();
        verify(eventRedisStore).repairMissing(received);
        verify(redisTemplate, never()).convertAndSend(anyString(), anyString());
    }

    @Test
    void failedRunClosedBeforeAcceptanceReportsExplicitFailure() {
        AgentRun existing = existingRun("r-closed", digest("hello", "{}"));
        existing.setStatus(world.willfrog.agent.platform.model.AgentRunStatus.FAILED);
        existing.setLastError("unaccepted_create_closed:步骤 4 冻结失败");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);

        assertThatThrownBy(() -> service.createRun(USER, "hello", "{}", KEY, "m", "e", false,
                "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false))
                .isInstanceOf(world.willfrog.agent.platform.idempotency.RunUnacceptedCreateClosedException.class)
                .hasMessageContaining("步骤 4 冻结失败");
        verify(runMapper, never()).markUnacceptedCreateFailed(anyString(), anyString(), anyString());
        verify(runMapper, never()).markUnacceptedCreateFailedIfPending(anyString(), anyString(), anyString());
    }

    @Test
    void failedRunAcceptedBeforeFailureIsReadBackAsNormal() {
        AgentRun existing = existingRun("r-failed", digest("hello", "{}"));
        existing.setStatus(world.willfrog.agent.platform.model.AgentRunStatus.FAILED);
        existing.setLastError("模型调用失败");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.run()).isSameAs(existing);
        assertThat(creation.created()).isFalse();
        verify(runMapper, never()).markUnacceptedCreateFailedIfPending(anyString(), anyString(), anyString());
    }

    @Test
    void receivedPendingRunWithActiveLeaseIsReadBackWithoutClosing() {
        AgentRun existing = pendingReceivedRun("r-active");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);
        when(leaseStore.find("r-active")).thenReturn(Optional.of(new RunServiceLease(
                "r-active", "other-instance", 1L,
                OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now().plusMinutes(5))));

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.run()).isSameAs(existing);
        assertThat(creation.created()).isFalse();
        verify(runMapper, never()).markUnacceptedCreateFailedIfPending(anyString(), anyString(), anyString());
    }

    @Test
    void receivedPendingRunWithExpiredLeaseIsClosedAndThrowsExplicitFailure() {
        AgentRun existing = pendingReceivedRun("r-expired");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);
        when(leaseStore.find("r-expired")).thenReturn(Optional.of(new RunServiceLease(
                "r-expired", "dead-instance", 1L,
                OffsetDateTime.now().minusMinutes(10), OffsetDateTime.now().minusMinutes(10),
                OffsetDateTime.now().minusMinutes(5))));
        when(runMapper.markUnacceptedCreateFailedIfPending(eq("r-expired"), eq(USER), anyString()))
                .thenReturn(1);

        assertThatThrownBy(() -> service.createRun(USER, "hello", "{}", KEY, "m", "e", false,
                "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false))
                .isInstanceOf(world.willfrog.agent.platform.idempotency.RunUnacceptedCreateClosedException.class)
                .hasMessageContaining("上一次创建未完成受理");
        verify(runMapper).markUnacceptedCreateFailedIfPending(eq("r-expired"), eq(USER), anyString());
        verify(runMapper, never()).markUnacceptedCreateFailed(anyString(), anyString(), anyString());
    }

    @Test
    void receivedPendingRunWithoutLeaseIsClosedAndThrowsExplicitFailure() {
        AgentRun existing = pendingReceivedRun("r-no-lease");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);
        when(leaseStore.find("r-no-lease")).thenReturn(Optional.empty());
        when(runMapper.markUnacceptedCreateFailedIfPending(eq("r-no-lease"), eq(USER), anyString()))
                .thenReturn(1);

        assertThatThrownBy(() -> service.createRun(USER, "hello", "{}", KEY, "m", "e", false,
                "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false))
                .isInstanceOf(world.willfrog.agent.platform.idempotency.RunUnacceptedCreateClosedException.class);
        verify(runMapper).markUnacceptedCreateFailedIfPending(eq("r-no-lease"), eq(USER), anyString());
    }

    @Test
    void readbackCloseZeroRowsRereadsClosedRunAndReportsExplicitFailure() {
        AgentRun existing = pendingReceivedRun("r-raced");
        AgentRun closed = pendingReceivedRun("r-raced");
        closed.setStatus(world.willfrog.agent.platform.model.AgentRunStatus.FAILED);
        closed.setLastError("unaccepted_create_closed:并发的创建已关闭");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);
        when(leaseStore.find("r-raced")).thenReturn(Optional.empty());
        when(runMapper.markUnacceptedCreateFailedIfPending(eq("r-raced"), eq(USER), anyString()))
                .thenReturn(0);
        when(runMapper.findByIdAndUser("r-raced", USER)).thenReturn(closed);

        assertThatThrownBy(() -> service.createRun(USER, "hello", "{}", KEY, "m", "e", false,
                "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false))
                .isInstanceOf(world.willfrog.agent.platform.idempotency.RunUnacceptedCreateClosedException.class)
                .hasMessageContaining("并发的创建已关闭");
    }

    @Test
    void readbackCloseZeroRowsRereadsAcceptedRunAsNormalReadback() {
        AgentRun existing = pendingReceivedRun("r-raced");
        AgentRun accepted = pendingReceivedRun("r-raced");
        accepted.setExt("{}");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);
        when(leaseStore.find("r-raced")).thenReturn(Optional.empty());
        when(runMapper.markUnacceptedCreateFailedIfPending(eq("r-raced"), eq(USER), anyString()))
                .thenReturn(0);
        when(runMapper.findByIdAndUser("r-raced", USER)).thenReturn(accepted);

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.run()).isSameAs(accepted);
        assertThat(creation.created()).isFalse();
    }

    @Test
    void leaseLookupFailureTreatsCreateAsStillOwnedAndDoesNotClose() {
        AgentRun existing = pendingReceivedRun("r-lease-error");
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);
        when(leaseStore.find("r-lease-error")).thenThrow(new IllegalStateException("Redis 暂时不可用"));

        AgentRunEventService.RunCreation creation = service.createRun(USER, "hello", "{}", KEY, "m", "e",
                false, "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        assertThat(creation.run()).isSameAs(existing);
        verify(runMapper, never()).markUnacceptedCreateFailedIfPending(anyString(), anyString(), anyString());
    }

    @Test
    void digestMismatchDoesNotCloseExistingRun() {
        AgentRun existing = pendingReceivedRun("r-mismatch");
        existing.setStatus(world.willfrog.agent.platform.model.AgentRunStatus.COMPLETED);
        when(runMapper.findByUserIdempotencyKey(USER, KEY)).thenReturn(existing);

        assertThatThrownBy(() -> service.createRun(USER, "other message", "{}", KEY, "m", "e", false,
                "openrouter", 2, false, "{}", DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false))
                .isInstanceOf(RunIdempotencyConflictException.class);
        verify(runMapper, never()).markUnacceptedCreateFailed(anyString(), anyString(), anyString());
        verify(runMapper, never()).markUnacceptedCreateFailedIfPending(anyString(), anyString(), anyString());
    }

    private static AgentRun pendingReceivedRun(String runId) {
        AgentRun run = existingRun(runId, digest("hello", "{}"));
        run.setStatus(world.willfrog.agent.platform.model.AgentRunStatus.RECEIVED);
        run.setExt("{\"form_create_state\":\"PENDING\"}");
        return run;
    }

    /**
     * 接收事实先落库、再投射到事件流：反过来会在库回滚时留下不存在的 Run 的事件。
     *
     * <p>投射放在提交之后，所以顺序必须是「先数据库、后 Redis」。创建这条路走的是同一份实现
     * （{@code persistEvent} 加 {@code projectAppended}），这里量的就是它。</p>
     */
    @Test
    void theReceivedFactIsPersistedBeforeItIsProjected() {
        stubFreshCreate();

        service.createRun(USER, "hello", "{}", KEY, "m", "e", false, "openrouter", 2, false, "{}",
                DEPLOYMENT_ID, DEPLOYMENT_GENERATION_ID, false, false);

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(eventMapper, eventRedisStore);
        inOrder.verify(eventMapper).insert(any());
        inOrder.verify(eventRedisStore).append(any());
    }

    /**
     * 新建 Run 这条路上用到的桩。两种情形（带键与不带键）走到的分支略有不同，
     * 共用一份桩并把它们设成宽松：用不到的那几个不算测试失败的理由。
     */
    private void stubFreshCreate() {
        org.mockito.Mockito.lenient()
                .when(runMapper.findByUserIdempotencyKey(anyString(), anyString())).thenReturn(null);
        org.mockito.Mockito.lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        org.mockito.Mockito.lenient().when(valueOperations.increment(anyString())).thenReturn(1L);
        AgentRun created = new AgentRun();
        created.setId("r-new");
        created.setUserId(USER);
        org.mockito.Mockito.lenient()
                .when(runMapper.findByIdAndUserForDeployment(
                        anyString(), anyString(), anyString(),
                        org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(created);
    }

    private static String digest(String message, String contextJson) {
        return RunRequestDigest.digest(new RunRequestFingerprint(USER, message, contextJson, "m", "e",
                "openrouter", false, 2, false, false, "{}", null, null), new ObjectMapper());
    }

    private static AgentRun existingRun(String runId, String requestDigest) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setUserId(USER);
        run.setRequestDigest(requestDigest);
        return run;
    }
}

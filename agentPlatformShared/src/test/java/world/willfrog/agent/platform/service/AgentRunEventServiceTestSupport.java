package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mock;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.SavepointManager;
import world.willfrog.agent.platform.childrun.ChildRunControlBinding;
import world.willfrog.agent.platform.childrun.ChildRunMemberIdentity;
import world.willfrog.agent.platform.coordination.RunCoordinationStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLease;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 运行事件服务测试共用的准备：各协作者的替身，按「写进去的那一条」与「读回来的那一条」是同一份内容
 * 回答的事件读取替身，以及创建子运行、造一条运行记录与服务租约的辅助方法。本类不放用例。
 *
 * <p>默认构建里的 {@link AgentRunEventServiceTest} 与验收构建里的子运行绑定验收测试都继承它：
 * 两边的用例用同一套替身，准备代码只写一份。</p>
 */
abstract class AgentRunEventServiceTestSupport {

    static final String DEPLOYMENT_ID = "stable";
    static final String DEPLOYMENT_GENERATION_ID = "gen-" + "a".repeat(64);
    static final String INSTANCE_OWNER = "test-instance";

    @Mock
    AgentRunMapper runMapper;
    @Mock
    AgentRunEventMapper eventMapper;
    @Mock
    StringRedisTemplate redisTemplate;
    @Mock
    ValueOperations<String, String> valueOperations;
    @Mock
    AgentLlmLocalConfigLoader llmLocalConfigLoader;
    @Mock
    AgentMessageService messageService;
    @Mock
    AgentRunEventRedisStore eventRedisStore;
    @Mock
    AgentPromptService mockPromptService;
    NestedCapableTransactionManager transactionManager;
    @Mock
    RunServiceLeaseStore leaseStore;
    @Mock
    ProcessInstanceIdentity instanceIdentity;

    world.willfrog.agent.platform.coordination.RunCoordinationStore coordinationStore;
    AgentRunEventService service;
    ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        transactionManager = new NestedCapableTransactionManager();
        objectMapper = new ObjectMapper();
        org.mockito.Mockito.lenient().when(llmLocalConfigLoader.hotConfigIsAuthoritative()).thenReturn(true);
        org.mockito.Mockito.lenient().when(llmLocalConfigLoader.current()).thenReturn(Optional.empty());
        coordinationStore = org.mockito.Mockito.mock(world.willfrog.agent.platform.coordination.RunCoordinationStore.class);
        org.mockito.Mockito.lenient().when(coordinationStore.ensure(anyString())).thenReturn(true);
        org.mockito.Mockito.lenient().when(instanceIdentity.value()).thenReturn(INSTANCE_OWNER);
        org.mockito.Mockito.lenient().when(leaseStore.acquire(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> Optional.of(ownedLease(
                        invocation.getArgument(0), invocation.getArgument(1))));
        service = buildService(ChildRunControlBinding.NONE);
    }

    /** 按给定的子运行控制绑定造出被测服务；默认构建传空绑定，验收构建换成真正的解析规则。 */
    AgentRunEventService buildService(ChildRunControlBinding childRunControlBinding) {
        AgentRunEventService built = new AgentRunEventService(
                runMapper,
                eventMapper,
                eventRedisStore,
                objectMapper,
                redisTemplate,
                llmLocalConfigLoader,
                messageService,
                mockPromptService,
                transactionManager,
                coordinationStore,
                leaseStore,
                instanceIdentity,
                childRunControlBinding
        );
        ReflectionTestUtils.setField(built, "serviceLeaseTtlSeconds", 120L);
        var experimentPreparation = org.mockito.Mockito.mock(
                world.willfrog.agent.platform.experiment.ExperimentRunPreparation.class);
        ReflectionTestUtils.setField(built,
                "experimentRunPreparation", experimentPreparation);
        org.mockito.Mockito.lenient().when(experimentPreparation.freezeContext(anyString()))
                .thenAnswer(invocation -> objectMapper.valueToTree(java.util.Map.of(
                        "root", java.util.Map.of("root_id", invocation.getArgument(0)),
                        "target", java.util.Map.of("target_scope_instance_id", "racing-main"))));
        var formCoordinator = org.mockito.Mockito.mock(
                world.willfrog.agent.platform.form.FormExperimentCoordinator.class);
        ReflectionTestUtils.setField(built, "formExperimentCoordinator", formCoordinator);
        org.mockito.Mockito.lenient().when(formCoordinator.freezeForm(anyString(), anyString()))
                .thenAnswer(invocation -> legacyFreezeOutcome());
        org.mockito.Mockito.lenient().when(formCoordinator.confirmFormExperiment(
                        anyString(), anyString(), anyString(),
                        org.mockito.ArgumentMatchers.any(world.willfrog.agent.platform.form.FreezeOutcome.class)))
                .thenReturn(true);
        var usageReporter = org.mockito.Mockito.mock(
                world.willfrog.agent.platform.form.FormExperimentUsageReporter.class);
        ReflectionTestUtils.setField(built, "formExperimentUsageReporter", usageReporter);
        org.mockito.Mockito.lenient().when(runMapper.markFormCreateAccepted(anyString(), anyString()))
                .thenReturn(1);
        org.mockito.Mockito.lenient().when(runMapper.markUnacceptedCreateFailed(
                anyString(), anyString(), anyString())).thenReturn(1);
        org.mockito.Mockito.lenient().when(runMapper.markUnacceptedCreateFailedIfPending(
                anyString(), anyString(), anyString())).thenReturn(1);
        stubCanonicalEventReadBack(eventMapper);
        return built;
    }

    /** 旧形态冻结结果：无实验、跳过上报、无待追加事件。 */
    static world.willfrog.agent.platform.form.FreezeOutcome legacyFreezeOutcome() {
        var record = new world.willfrog.agent.platform.form.FormExperimentRecord();
        record.sourceKind = world.willfrog.agent.platform.form.FormExperimentRecord.SOURCE_HOT_DEFAULT;
        record.usageStatus = world.willfrog.agent.platform.form.FormExperimentRecord.USAGE_SKIPPED;
        record.skippedReason = world.willfrog.agent.platform.form.FormExperimentCoordinator.SKIPPED_NO_EXPERIMENT;
        return new world.willfrog.agent.platform.form.FreezeOutcome(record, null, null, null, java.util.List.of());
    }

    /**
     * 让「写进去的那一条」和「读回来的那一条」是同一份内容。
     *
     * <p>投射按库里读回来的那一行做，所以这两条在测试里要指向同一份内容，断言看的才是投出去的东西。
     * 真库上时间与负载文本由库决定（写入不写 created_at、负载存成 jsonb）——那部分行为由真库用例量。</p>
     */
    static void mirrorPersistedEvent(java.util.Map<String, AgentRunEvent> persisted,
                                             AgentRunEvent event) {
        if (event != null && event.getRunId() != null && event.getSeq() != null) {
            persisted.put(event.getRunId() + ":" + event.getSeq(), event);
        }
    }

    static void stubCanonicalEventReadBack(AgentRunEventMapper eventMapper) {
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

    AgentRun createChild(AgentRun parent, String childId,
                                 ChildRunMemberIdentity identity) {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("agent:run:event_seq:" + childId)).thenReturn(1L);
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        return template.execute(status -> service.createChildRun(
                parent, childId, parent.getId(), "calculate", "",
                null, null, 6, identity));
    }

    static ChildRunMemberIdentity member(int plan, String node, int attempt,
                                                                     int segment, int turn, int sequence,
                                                                     String call) {
        return new ChildRunMemberIdentity(plan, node, attempt, segment, turn,
                sequence, call);
    }

    AgentRun run(String runId, String userId) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setUserId(userId);
        return run;
    }

    static RunServiceLease ownedLease(String runId, String owner) {
        OffsetDateTime now = OffsetDateTime.now();
        return new RunServiceLease(runId, owner, 1L, now, now, now.plusMinutes(2));
    }

    /**
     * 内存事务管理器：允许 {@code NESTED} 保存点，并在提交时触发 {@code afterCommit}。
     */
    static final class NestedCapableTransactionManager extends AbstractPlatformTransactionManager {
        private final ThreadLocal<TxResource> current = new ThreadLocal<>();

        NestedCapableTransactionManager() {
            setNestedTransactionAllowed(true);
        }

        @Override
        protected Object doGetTransaction() {
            return new TxHandle(current.get());
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return ((TxHandle) transaction).resource != null;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            TxResource resource = new TxResource();
            ((TxHandle) transaction).resource = resource;
            current.set(resource);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            TxHandle handle = (TxHandle) transaction;
            if (current.get() == handle.resource) {
                current.remove();
            }
        }

        static final class TxHandle implements SavepointManager {
            private TxResource resource;

            TxHandle(TxResource resource) {
                this.resource = resource;
            }

            @Override
            public Object createSavepoint() {
                return resource == null ? new Object() : resource.nextSavepoint();
            }

            @Override
            public void rollbackToSavepoint(Object savepoint) {
            }

            @Override
            public void releaseSavepoint(Object savepoint) {
            }
        }

        static final class TxResource {
            private int seq;

            Object nextSavepoint() {
                return ++seq;
            }
        }
    }
}

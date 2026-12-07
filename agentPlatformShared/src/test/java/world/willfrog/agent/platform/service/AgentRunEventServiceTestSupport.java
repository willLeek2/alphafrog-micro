package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mock;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
    @Mock
    org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Mock
    RunServiceLeaseStore leaseStore;
    @Mock
    ProcessInstanceIdentity instanceIdentity;

    world.willfrog.agent.platform.coordination.RunCoordinationStore coordinationStore;
    AgentRunEventService service;
    ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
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
        stubCanonicalEventReadBack(eventMapper);
        return built;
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
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            return service.createChildRun(parent, childId, parent.getId(), "calculate", "",
                    null, null, 6, identity);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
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
}

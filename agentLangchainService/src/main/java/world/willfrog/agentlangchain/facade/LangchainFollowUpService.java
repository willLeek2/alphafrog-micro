package world.willfrog.agentlangchain.facade;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunMessage;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentMessageService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipeline;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.control.dualpool.SchedulerVersionPolicy;
import world.willfrog.alphafrogmicro.agent.idl.SendAgentMessageRequest;
import world.willfrog.alphafrogmicro.agent.idl.SendAgentMessageResponse;
import world.willfrog.agent.platform.backtest.BacktestSceneCapabilityComposer;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.DebugParamInspector;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.form.FormDebugParams;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
public class LangchainFollowUpService {

    private final LangchainRunReadService runReadService;
    private final AgentRunMapper runMapper;
    private final AgentRunEventService agentEventService;
    private final AgentMessageService messageService;
    private final AgentRunStateStore stateStore;
    private final LangchainLinearRunPipeline pipeline;
    private final RunOwnershipGateway ownershipGateway;
    private final UserCapabilityResolver userCapabilityResolver;
    private final UserDao userDao;
    /** 解析追问运行所属根运行编号，刷新权限快照时按根运行锁定形态计算允许工具交集。 */
    private final ChildRunIntentStore childRunIntentStore;

    private static final ObjectMapper DEBUG_PARAM_JSON = new ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SchedulerVersionPolicy schedulerVersionPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DualPoolRunAdmissionRegistry dualPoolRunAdmissionRegistry;

    public SendAgentMessageResponse sendMessage(SendAgentMessageRequest request) {
        return sendMessageWhileActive(request);
    }

    private <T> T executeAdmissionTransaction(Supplier<T> operation) {
        if (transactionManager == null) {
            return operation.get();
        }
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        // 退役的进程内串行区间要覆盖数据库提交，因此不能加入外层事务后延迟提交。
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return transaction.execute(status -> operation.get());
    }

    private SendAgentMessageResponse sendMessageWhileActive(SendAgentMessageRequest request) {
        String userId = requireNonBlank(request.getUserId(), "user_id is required");
        String runId = requireNonBlank(request.getRunId(), "run_id is required");
        String content = requireNonBlank(request.getContent(), "content is required");

        // 归属判定在 gateway 的受理入口完成：只受理本部署代际的 Run。
        // Run 上的部署身份由数据库触发器保持不可变，判定结论在本次处理内保持有效。
        if (ownershipGateway.findOwnedRunForUser(runId, userId) == null) {
            return rejectedInactiveDeployment();
        }
        AgentRun run = runReadService.requireWritableRun(runId, userId);
        UserCapabilities capabilities = resolveCapabilities(userId);
        interceptFollowUpDebugParams(request, capabilities);
        if (SchedulerVersion.isRetiredRaw(run.getSchedulerVersion())) {
            return SendAgentMessageResponse.newBuilder()
                    .setStatus("rejected")
                    .setRejectReason("历史版本运行不再支持该操作")
                    .setRunStatus(run.getStatus().name())
                    .build();
        }
        if (run.getStatus() != AgentRunStatus.COMPLETED) {
            return SendAgentMessageResponse.newBuilder()
                    .setStatus("rejected")
                    .setRejectReason("run not completed, current status: "
                            + run.getStatus().name() + ", please wait or create a new run")
                    .setRunStatus(run.getStatus().name())
                    .build();
        }
        if (!dualPoolFollowUpAllowed(run)) {
            return SendAgentMessageResponse.newBuilder()
                    .setStatus("rejected")
                    .setRejectReason("双池 Run 来自本次进程启动之前，不能自动接续；请新建 Run")
                    .setRunStatus(run.getStatus().name())
                    .build();
        }
        if (agentEventService.shouldMarkExpired(run)) {
            runMapper.updateStatus(
                    runId, userId, AgentRunStatus.COMPLETED, AgentRunStatus.EXPIRED);
            agentEventService.append(runId, userId, "RUN_EXPIRED", Map.of(
                    "run_id", runId,
                    "expired_at", java.time.OffsetDateTime.now().toString()));
            return SendAgentMessageResponse.newBuilder()
                    .setStatus("rejected")
                    .setRejectReason("run expired")
                    .setRunStatus(AgentRunStatus.EXPIRED.name())
                    .build();
        }
        DualPoolRunAdmissionRegistry.Admission dualPoolReservation = reserveDualPoolRun(run);
        if (schedulerVersionPolicy != null && schedulerVersionPolicy.isDualPool(run)
                && (dualPoolReservation == null || !dualPoolReservation.admitted())) {
            return SendAgentMessageResponse.newBuilder()
                    .setStatus("rejected")
                    .setRejectReason("双池业务准入名额已满，请稍后重试")
                    .setRunStatus(run.getStatus().name())
                    .build();
        }

        AgentRunMessage userMessage;
        boolean durableReceived = false;
        try {
            userMessage = executeAdmissionTransaction(() -> {
                if (ownershipGateway.admitFollowUp(
                        runId, userId, agentEventService.nextTtlExpiresAt()) != 1) {
                    return null;
                }
                String metaJson = messageService.buildMetaJson(null, null, null, null);
                return messageService.createUserMessage(runId, content, metaJson);
            });
            if (userMessage == null) {
                releaseDualPoolReservation(run, dualPoolReservation);
                return rejectedInactiveDeployment();
            }
            if (dualPoolReservation != null && dualPoolReservation.admitted()
                    && !dualPoolRunAdmissionRegistry.activateReservedAdmission(
                    run.getId(), dualPoolReservation)) {
                throw new IllegalStateException("追问已落库，但双池准入预留无法激活");
            }
            // 这里之后 Run 已经持久化为 RECEIVED。后续事件、缓存或提示投递失败时，
            // 必须保留业务名额，让数据库扫描继续发现它；否则会留下永远无人消费的 Run。
            durableReceived = true;

            // Run 重置与用户消息已经提交，调度线程现在能读到 RECEIVED 及新消息。
            agentEventService.append(runId, userId, "FOLLOW_UP_RECEIVED", Map.of(
                    "seq", userMessage.getSeq(),
                    "content_preview", preview(content, 200),
                    "message_id", userMessage.getId()));

            stateStore.clearPlanCache(runId);
            stateStore.clearTasks(runId);
            agentEventService.append(runId, userId, "WORKFLOW_RESUMED", Map.of(
                    "run_id", runId,
                    "reason", "follow_up",
                    "message_seq", userMessage.getSeq(),
                    "engine", "agentLangchainService"));
            stateStore.markRunStatus(runId, AgentRunStatus.RECEIVED.name());

            String rootRunId = resolveRootRunId(runId);
            Map<String, Object> capabilitySnapshot = new LinkedHashMap<>(capabilities.toRunExtSnapshot());
            AgentRun sceneRoot = run;
            if (rootRunId != null && !rootRunId.equals(runId)) {
                AgentRun found = runMapper.findByIdAndUser(rootRunId, userId);
                if (found != null) {
                    sceneRoot = found;
                }
            }
            if (BacktestSceneCapabilityComposer.isBacktestRunExt(sceneRoot.getExt())) {
                BacktestSceneCapabilityComposer.overlay(capabilitySnapshot, capabilities);
            }
            agentEventService.refreshCapabilitySnapshot(
                    runId, userId, capabilitySnapshot, rootRunId);
            AgentRun refreshed = runMapper.findByIdAndUser(runId, userId);
            if (refreshed == null) {
                throw new IllegalStateException("追问准入后无法读取 Run");
            }
            pipeline.launchAsync(refreshed);

            return SendAgentMessageResponse.newBuilder()
                    .setMessageId(userMessage.getId())
                    .setSeq(userMessage.getSeq())
                    .setStatus("accepted")
                    .setRunStatus(AgentRunStatus.RECEIVED.name())
                    .build();
        } catch (RuntimeException e) {
            if (!durableReceived) {
                releaseDualPoolReservation(run, dualPoolReservation);
            }
            throw e;
        }
    }

    private static SendAgentMessageResponse rejectedInactiveDeployment() {
        return SendAgentMessageResponse.newBuilder()
                .setStatus("rejected")
                .setRejectReason("原测试部署已停用")
                .build();
    }

    private boolean dualPoolFollowUpAllowed(AgentRun run) {
        if (schedulerVersionPolicy == null || dualPoolRunAdmissionRegistry == null) {
            return true;
        }
        return !schedulerVersionPolicy.isDualPool(run)
                || dualPoolRunAdmissionRegistry.isKnownInCurrentProcess(run.getId());
    }

    private DualPoolRunAdmissionRegistry.Admission reserveDualPoolRun(AgentRun run) {
        if (schedulerVersionPolicy == null || dualPoolRunAdmissionRegistry == null
                || !schedulerVersionPolicy.isDualPool(run)) {
            return null;
        }
        return dualPoolRunAdmissionRegistry.admitExistingRunWithLease(run.getId());
    }

    private void releaseDualPoolReservation(
            AgentRun run, DualPoolRunAdmissionRegistry.Admission reservation) {
        if (reservation != null && reservation.admitted()
                && schedulerVersionPolicy != null && schedulerVersionPolicy.isDualPool(run)) {
            dualPoolRunAdmissionRegistry.rollbackReservedAdmission(run.getId(), reservation);
        }
    }

    private UserCapabilities resolveCapabilities(String userId) {
        User user = null;
        if (userDao != null && userId != null && !userId.isBlank()) {
            try {
                user = userDao.getUserById(Long.parseLong(userId.trim()));
            } catch (Exception ignored) {
                user = null;
            }
        }
        if (userCapabilityResolver == null) {
            return UserCapabilities.builder().build();
        }
        UserCapabilities capabilities = userCapabilityResolver.resolve(user);
        return capabilities == null ? UserCapabilities.builder().build() : capabilities;
    }

    private void interceptFollowUpDebugParams(SendAgentMessageRequest request, UserCapabilities capabilities) {
        Map<String, Object> topLevel = new LinkedHashMap<>();
        if (request.getDebugMode()) {
            topLevel.put("debugMode", true);
            topLevel.put("debug_mode", true);
        }
        String contextOverride = request.getContextOverride();
        // 架构调试参数只在创建运行的请求中有效：在权限判断之前拦截，keys 存在即算出现（值即使为 null 也算），
        // 不论账号是否有调试权限一律以中文参数错误拒绝。
        if (contextOverride != null && !contextOverride.isBlank()) {
            JsonNode overrideNode = parseContextOverrideQuietly(contextOverride);
            if (overrideNode != null && FormDebugParams.containsAnyKey(overrideNode)) {
                throw new IllegalArgumentException(FormDebugParams.FOLLOW_UP_REJECT_MESSAGE);
            }
            topLevel.put("contextOverride", contextOverride);
            topLevel.put("context_override", contextOverride);
        }
        if (FormDebugParams.containsAnyKey(topLevel)) {
            throw new IllegalArgumentException(FormDebugParams.FOLLOW_UP_REJECT_MESSAGE);
        }
        List<String> denied = DebugParamInspector.deniedFields(capabilities, topLevel, Map.of());
        if (!denied.isEmpty()) {
            throw new AgentPermissionDeniedException(
                    AgentPermissionDeniedException.ERROR_CODE + ": 当前角色无权使用 " + denied,
                    denied,
                    capabilities == null ? "" : capabilities.roleKey());
        }
    }

    private String resolveRootRunId(String runId) {
        if (childRunIntentStore == null) {
            return runId;
        }
        try {
            Optional<String> found = childRunIntentStore.rootRunIdOf(runId);
            if (found != null && found.isPresent() && !found.get().isBlank()) {
                return found.get().trim();
            }
        } catch (RuntimeException ignored) {
            // 查询失败按当前运行编号处理，由刷新逻辑从当前 ext 的 root_run_id 回退解析。
        }
        return runId;
    }

    private static JsonNode parseContextOverrideQuietly(String contextOverride) {
        try {
            return DEBUG_PARAM_JSON.readTree(contextOverride);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    private static String preview(String content, int maxLen) {
        if (content == null) {
            return "";
        }
        if (content.length() <= maxLen) {
            return content;
        }
        return content.substring(0, maxLen);
    }
}

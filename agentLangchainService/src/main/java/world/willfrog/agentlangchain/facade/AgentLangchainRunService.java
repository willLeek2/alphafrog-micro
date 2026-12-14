package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.DebugParamInspector;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentModelCatalogService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agentlangchain.extension.RunAdmissionExtension;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipeline;
import world.willfrog.agentlangchain.control.dualpool.SchedulerVersionPolicy;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.gateway.LaneScopeGateway;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class AgentLangchainRunService {

    private static final int ADMIN_USER_TYPE = 1127;

    private final ObjectProvider<AgentRunEventService> agentEventServiceProvider;
    private final ObjectProvider<LangchainLinearRunPipeline> linearRunPipelineProvider;
    private final AgentRunMapper runMapper;
    private final AgentCreditService creditService;
    private final UserDao userDao;
    private final RunOwnershipGateway ownershipGateway;
    private final SchedulerVersionPolicy schedulerVersionPolicy;
    private final DualPoolRunAdmissionRegistry dualPoolRunAdmissionRegistry;
    private final RunAdmissionExtension runAdmissionExtension;
    private final UserCapabilityResolver userCapabilityResolver;
    private final AgentModelCatalogService modelCatalogService;
    private final ObjectMapper objectMapper;

    public AgentRunMessage createRun(CreateAgentRunRequest request) {
        String userId = request.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("user_id is required");
        }
        String message = request.getMessage();
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message is required");
        }
        DeploymentIdentity deploymentIdentity = ownershipGateway.requireIdentity();
        if (!isAdminUser(userId) && !creditService.hasPositiveCredit(userId)) {
            throw new IllegalStateException("credit 余额不足，无法创建新任务");
        }

        AgentRunEventService agentEventService = agentEventServiceProvider.getIfAvailable();
        if (agentEventService == null) {
            throw new IllegalStateException("agent_event_service_unavailable");
        }

        // 受理扩展在所有写库动作之前：上下文里带了预置数据编号，就要么按这条预置数据跑，
        // 要么当场报错，不存在「预置数据不可用就照普通请求跑一遍」这条路。不带编号的请求
        // 在这里连预置数据表都不会查，行为与从前一致。预置数据内容本身由执行层从 Run 的 ext 里
        // 读回来（请求上下文原样存在那里），这里只负责确认这次请求可以用它。
        // 默认实现永远放行；验收实现一次调用就把预置数据与控制编号都核对完。
        runAdmissionExtension.admitRequestContext(
                request.getContextJson(), deploymentIdentity.deploymentId(), deploymentIdentity.generationId());

        User user = loadUser(userId);
        UserCapabilities capabilities = userCapabilityResolver.resolve(user);
        if (capabilities == null) {
            capabilities = UserCapabilities.builder().build();
        }
        boolean testCaptureUser = userCapabilityResolver.isTestCaptureUser(
                userId, LaneScopeGateway.currentLaneTag());
        ConfirmedModelTarget modelTarget = interceptDeniedDebugParams(request, capabilities, testCaptureUser);
        boolean captureLlmRequests = request.getCaptureLlmRequests();
        Map<String, Object> capabilitySnapshot = new LinkedHashMap<>(capabilities.toRunExtSnapshot());
        if (testCaptureUser) {
            // 测试抓包名单只在运行内部打开抓包，不写进对外权限快照，也不写 capture_llm_requests。
            capabilitySnapshot.put(RunCapabilitySnapshot.INTERNAL_CAPTURE_LLM_REQUESTS, true);
            captureLlmRequests = false;
        }

        LangchainLinearRunPipeline pipeline = linearRunPipelineProvider.getIfAvailable();
        AgentRun run = null;
        boolean createdNow = false;
        // 版本在创建前选择并写进 Run。只有旧版本预占旧调度器名额；双池版本只在数据库
        // 记录写稳后补发提示，提示丢失由扫描恢复。
        String schedulerVersion = schedulerVersionPolicy.versionForNewRun();
        boolean dualPoolFamily = schedulerVersionPolicy.isDualPoolFamily(schedulerVersion);
        if (dualPoolFamily && dualPoolRunAdmissionRegistry.startupResidueBlockedFor(schedulerVersion)) {
            throw new world.willfrog.agentlangchain.control.LangchainRunRejectedException(
                    "dual_pool_startup_residue_blocked", "startup_residue_blocked");
        }
        try {
            AgentRunEventService.RunCreation creation = agentEventService.createRun(
                    userId,
                    message,
                    request.getContextJson(),
                    request.getIdempotencyKey(),
                    modelTarget.modelName(),
                    modelTarget.endpointName(),
                    captureLlmRequests,
                    request.getProvider(),
                    request.getPlannerCandidateCount(),
                    request.getDebugMode(),
                    request.getStageConfigJson(),
                    deploymentIdentity.deploymentId(),
                    deploymentIdentity.generationId(),
                    LaneScopeGateway.currentLaneTag(),
                    schedulerVersion,
                    request.getGenerateArtifacts(),
                    isAdminUser(userId),
                    capabilitySnapshot
            );
            run = creation.run();
            createdNow = creation.created();
            if (!createdNow) {
                // 幂等键命中：这条 Run 早就建好、也早就交给执行入口了，这次只是一次重复提交。
                // 既不预留名额，也不启动 pipeline；本次为它临时占下的名额当场还回去。
                log.info("幂等键命中，本次不启动 pipeline: runId={} schedulerVersion={}",
                        run.getId(), schedulerVersion);
                return AgentLangchainRunMessageMapper.toRunMessage(run);
            }

            if (pipeline != null) {
                if (dualPoolFamily) {
                    // 持久交接凭据不在这里补写：协调资格由创建那一条事务一起写（见
                    // AgentRunEventService.createRun 里 Run 主记录、协调资格、接收事实同一次提交），
                    // 所以「Run 已经落库、却没有资格记录」这个窗口不存在，再写一次只会多出一个
                    // 看起来像是保证来源的第二次写入。
                    // 这里只把当前进程新建且已经落库的 Run 加入双池；该集合不跨重启恢复。
                    if (!dualPoolRunAdmissionRegistry.admitNewRun(run.getId(), schedulerVersion)) {
                        throw new world.willfrog.agentlangchain.control.LangchainRunRejectedException(
                                "dual_pool_business_admission_full", "business_admission_full");
                    }
                }
                log.info("Launching langchain pipeline for run {} with schedulerVersion={}",
                        run.getId(), schedulerVersion);
                pipeline.launchAsync(run);
            } else {
                log.warn("Langchain run pipeline not registered; run {} created but not executed", run.getId());
            }
            return AgentLangchainRunMessageMapper.toRunMessage(run);
        } catch (RuntimeException e) {
            log.error("创建后启动失败: runId={} schedulerVersion={} createdNow={}",
                    run == null ? null : run.getId(), schedulerVersion, createdNow, e);
            // 只有这次真的新建了 Run 才收尾：幂等读回的旧 Run 属于别人的执行流程，
            // 一次重复提交的失败不该把它改成失败态。
            if (run != null && createdNow) {
                if (dualPoolFamily) {
                    dualPoolRunAdmissionRegistry.forgetFailedAdmission(run.getId());
                }
                markEnqueueFailed(agentEventService, run, e);
            }
            throw e;
        }
    }

    private boolean isAdminUser(String userId) {
        User user = loadUser(userId);
        return user != null && user.getUserType() != null && user.getUserType() == ADMIN_USER_TYPE;
    }

    private User loadUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return userDao.getUserById(Long.parseLong(userId.trim()));
        } catch (Exception e) {
            return null;
        }
    }

    private ConfirmedModelTarget interceptDeniedDebugParams(CreateAgentRunRequest request,
                                                           UserCapabilities capabilities,
                                                           boolean testCaptureUser) {
        Map<String, Object> topLevel = new LinkedHashMap<>();
        if (request.getDebugMode()) {
            topLevel.put("debugMode", true);
        }
        if (request.getCaptureLlmRequests() && !testCaptureUser) {
            topLevel.put("captureLlmRequests", true);
        }
        if (request.getStageConfigJson() != null && !request.getStageConfigJson().isBlank()) {
            topLevel.put("stageConfigJson", request.getStageConfigJson());
        }
        if (request.getPlannerCandidateCount() > 0) {
            topLevel.put("plannerCandidateCount", request.getPlannerCandidateCount());
        }
        Map<String, Object> context = readJsonMap(request.getContextJson());
        if (testCaptureUser) {
            context.remove("captureLlmRequests");
            context.remove("capture_llm_requests");
        }
        String confirmedModelName = request.getModelName();
        String confirmedEndpointName = request.getEndpointName();
        String catalogModel = null;
        if (capabilities == null || !capabilities.allowCustomProvider()) {
            catalogModel = extractCatalogModel(context);
        }
        if (catalogModel != null) {
            AgentModelCatalogService.ModelCatalogItem selected = resolveAuthorizedCatalogModel(
                    request, context, capabilities, catalogModel);
            confirmedModelName = selected.id();
            confirmedEndpointName = selected.endpoint();
        } else {
            if (request.getProvider() != null && !request.getProvider().isBlank()) {
                topLevel.put("provider", request.getProvider());
            }
            if (request.getEndpointName() != null && !request.getEndpointName().isBlank()) {
                topLevel.put("endpointName", request.getEndpointName());
                topLevel.put("endpoint_name", request.getEndpointName());
            }
            if (request.getModelName() != null && !request.getModelName().isBlank()) {
                topLevel.put("modelName", request.getModelName());
                topLevel.put("model_name", request.getModelName());
            }
        }
        List<String> denied = DebugParamInspector.deniedFields(capabilities, topLevel, context);
        if (!denied.isEmpty()) {
            throw new AgentPermissionDeniedException(
                    AgentPermissionDeniedException.ERROR_CODE + ": 当前角色无权使用 " + denied,
                    denied,
                    capabilities == null ? "" : capabilities.roleKey());
        }
        return new ConfirmedModelTarget(confirmedModelName, confirmedEndpointName);
    }

    private String extractCatalogModel(Map<String, Object> context) {
        Object configRaw = context == null ? null : context.get("config");
        if (!(configRaw instanceof Map<?, ?> configMap)) {
            return null;
        }
        Object modelRaw = configMap.get("model");
        if (modelRaw == null) {
            return null;
        }
        String model = String.valueOf(modelRaw).trim();
        return model.isEmpty() ? null : model;
    }

    private AgentModelCatalogService.ModelCatalogItem resolveAuthorizedCatalogModel(
            CreateAgentRunRequest request,
            Map<String, Object> context,
            UserCapabilities capabilities,
            String configModel) {
        if (hasText(request.getProvider()) || (context != null && hasText(context.get("provider")))) {
            throw catalogModelDenied(capabilities);
        }
        String requestedModel = trimToEmpty(request.getModelName());
        String requestedEndpoint = trimToEmpty(request.getEndpointName());
        boolean composite = configModel.contains("@");
        for (AgentModelCatalogService.ModelCatalogItem item : modelCatalogService.listModels()) {
            boolean matched = composite
                    ? configModel.equals(nvl(item.compositeId()))
                    : configModel.equals(nvl(item.id()));
            if (!matched) {
                continue;
            }
            if (!capabilities.allowsModelFeatures(item.features())) {
                continue;
            }
            if (!requestedModel.isEmpty() && !requestedModel.equals(nvl(item.id()))) {
                continue;
            }
            if (!requestedEndpoint.isEmpty() && !requestedEndpoint.equals(nvl(item.endpoint()))) {
                continue;
            }
            return item;
        }
        throw catalogModelDenied(capabilities);
    }

    private AgentPermissionDeniedException catalogModelDenied(UserCapabilities capabilities) {
        List<String> denied = List.of("config.model");
        return new AgentPermissionDeniedException(
                AgentPermissionDeniedException.ERROR_CODE + ": 当前角色无权使用 " + denied,
                denied,
                capabilities == null ? "" : capabilities.roleKey());
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean hasText(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private record ConfirmedModelTarget(String modelName, String endpointName) {
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJsonMap(String json) {
        if (json == null || json.isBlank() || objectMapper == null) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, Map.class);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
    }

    private void markEnqueueFailed(AgentRunEventService agentEventService, AgentRun run, RuntimeException error) {
        try {
            agentEventService.closeUnacceptedCreate(run.getId(), run.getUserId(), describeFailure(error));
        } catch (Exception markError) {
            log.warn("Failed to mark langchain run enqueue failure: runId={}, error={}",
                    run.getId(), markError.getMessage());
        }
    }

    /**
     * 排队失败事件要能从库里直接读出下一层原因。Spring 包过的数据库访问异常经常把
     * {@code getMessage()} 留空，真正的语句错误在 cause 上。
     */
    static String describeFailure(Throwable error) {
        if (error == null) {
            return "unknown";
        }
        StringBuilder text = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 8) {
            String message = current.getMessage();
            String piece = (message == null || message.isBlank())
                    ? current.getClass().getSimpleName()
                    : current.getClass().getSimpleName() + ": " + message;
            if (text.length() > 0) {
                text.append(" | ");
            }
            text.append(piece);
            current = current.getCause();
            depth++;
        }
        return text.toString();
    }
}

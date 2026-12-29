package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.DebugParamInspector;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agent.platform.channel.SourceSelectionValidator;
import world.willfrog.agent.platform.form.FormExperimentCoordinator;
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
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.externalinfo.channel.DynamicChannelDescriptor;

import java.util.ArrayList;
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

    /**
     * 外部资讯渠道目录服务（按需注入）。未注入时，开启来源选择的请求按 fail-closed 拒绝，
     * 不创建 Run；来源全部关闭的历史请求不依赖它。
     */
    @Autowired(required = false)
    @Qualifier("externalInfoDubboService")
    private ExternalInfoDubboService externalInfoDubboService;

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
        // 第二层来源校验：网关之后，运行服务按账号权限与实时渠道目录再校验一次来源选择，
        // 通过后把规范化后的来源写回 context_json，再创建 Run。
        String validatedContextJson = validateAndNormalizeSourceSelection(
                request.getContextJson(), user, capabilities);
        // 步骤 1：插入之前的纯本地参数校验——三个架构调试参数只能取「只给覆盖值」或
        // 「实验编号与指定候选同时给出」两种组合，覆盖值必须是合法三元组；不写任何库。
        FormExperimentCoordinator.validateCreateParams(validatedContextJson, objectMapper);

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
                    validatedContextJson,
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
                    capabilitySnapshot,
                    request.getWorkspaceRestoreVersionId(),
                    request.getWorkspaceRestoreLogicalWorkspaceId()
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

    /**
     * 校验并规范化本次创建请求里的来源选择。
     *
     * <p>从 {@code context_json.config} 读取网页搜索与智能检索的开关和来源清单；
     * 能力开关关闭或请求没有配置时按全部关闭处理，原样返回上下文文本。
     * 渠道目录在需要校验启用中的能力时实时拉取，拉取失败按 fail-closed 拒绝创建。</p>
     */
    private String validateAndNormalizeSourceSelection(String contextJson,
                                                       User user,
                                                       UserCapabilities capabilities) {
        ParsedSourceSelection parsed = parseSourceSelection(contextJson);
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                parsed.webSearchEnabled(),
                parsed.webSearchSources(),
                parsed.smartRetrievalEnabled(),
                parsed.smartRetrievalSources());
        boolean ragOpen = userCapabilityResolver.isRagOpenFor(user);
        List<DynamicChannelDescriptor> channelCatalog = List.of();
        // 按需拉取对应渠道大类的目录：知识库未开放时智能检索会直接按权限拒绝，
        // 只开网页搜索或只开知识库时也不应探测另一类渠道（尤其是知识库会访问向量数据库）。
        boolean needWebSearchCatalog = parsed.webSearchEnabled();
        boolean needKnowledgeBaseCatalog = parsed.smartRetrievalEnabled() && ragOpen;
        if (needWebSearchCatalog || needKnowledgeBaseCatalog) {
            channelCatalog = loadChannelCatalogFailClosed(needWebSearchCatalog, needKnowledgeBaseCatalog);
        }
        SourceSelectionValidator.NormalizedSelection normalized = SourceSelectionValidator.validate(
                raw, capabilities, ragOpen, channelCatalog);
        return applyNormalizedSourceSelection(contextJson, parsed, normalized);
    }

    /**
     * 解析 context_json.config 中的来源配置；空文本、没有 config 或解析失败都按全部关闭处理。
     */
    private ParsedSourceSelection parseSourceSelection(String contextJson) {
        if (contextJson == null || contextJson.isBlank() || objectMapper == null) {
            return ParsedSourceSelection.allOff();
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(contextJson);
        } catch (Exception ignored) {
            return ParsedSourceSelection.allOff();
        }
        if (root == null || !root.isObject()) {
            return ParsedSourceSelection.allOff();
        }
        JsonNode config = root.get("config");
        if (config == null || !config.isObject()) {
            return ParsedSourceSelection.allOff();
        }
        String webSearchField = firstObjectSection(config, "webSearch", "web_search");
        String smartRetrievalField = firstObjectSection(config, "smartRetrieval", "smart_retrieval");
        JsonNode webSearch = webSearchField == null ? null : config.get(webSearchField);
        JsonNode smartRetrieval = smartRetrievalField == null ? null : config.get(smartRetrievalField);
        return new ParsedSourceSelection(
                readEnabled(webSearch),
                readSources(webSearch),
                readEnabled(smartRetrieval),
                readSources(smartRetrieval),
                root,
                webSearchField,
                smartRetrievalField);
    }

    private static String firstObjectSection(JsonNode config, String camelKey, String snakeKey) {
        JsonNode camel = config.get(camelKey);
        if (camel != null && camel.isObject()) {
            return camelKey;
        }
        JsonNode snake = config.get(snakeKey);
        if (snake != null && snake.isObject()) {
            return snakeKey;
        }
        return null;
    }

    private static boolean readEnabled(JsonNode section) {
        if (section == null || !section.isObject()) {
            return false;
        }
        JsonNode enabled = section.get("enabled");
        if (enabled == null || enabled.isNull()) {
            return false;
        }
        return enabled.asBoolean(false);
    }

    /** 缺失或 null 返回 null；显式空数组返回空列表。 */
    private static List<String> readSources(JsonNode section) {
        if (section == null || !section.isObject() || !section.has("sources")) {
            return null;
        }
        JsonNode sources = section.get("sources");
        if (sources == null || sources.isNull()) {
            return null;
        }
        List<String> result = new ArrayList<>();
        if (sources.isArray()) {
            for (JsonNode item : sources) {
                if (item == null || item.isNull()) {
                    continue;
                }
                result.add(item.asText());
            }
            return result;
        }
        result.add(sources.asText());
        return result;
    }

    /**
     * 把校验器规范化后的来源写回 context_json.config 里原有的配置分区。
     *
     * <p>只更新原本存在的 webSearch / smartRetrieval 分区，不新增分区、不改动其他字段；
     * 没有任何需要写回的分区时原样返回原始文本，保持历史请求格式不变。</p>
     */
    private String applyNormalizedSourceSelection(String contextJson,
                                                  ParsedSourceSelection parsed,
                                                  SourceSelectionValidator.NormalizedSelection normalized) {
        if (!(parsed.root() instanceof ObjectNode root) || objectMapper == null) {
            return contextJson;
        }
        JsonNode configNode = root.get("config");
        if (!(configNode instanceof ObjectNode config)) {
            return contextJson;
        }
        boolean changed = false;
        if (parsed.webSearchField() != null && config.get(parsed.webSearchField()) instanceof ObjectNode section) {
            section.put("enabled", normalized.webSearchEnabled());
            writeSources(section, normalized.webSearchSources());
            changed = true;
        }
        if (parsed.smartRetrievalField() != null
                && config.get(parsed.smartRetrievalField()) instanceof ObjectNode section) {
            section.put("enabled", normalized.smartRetrievalEnabled());
            writeSources(section, normalized.smartRetrievalSources());
            changed = true;
        }
        if (!changed) {
            return contextJson;
        }
        try {
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("无法写回来源选择配置", e);
        }
    }

    private static void writeSources(ObjectNode section, List<String> sources) {
        ArrayNode array = section.putArray("sources");
        if (sources == null) {
            return;
        }
        for (String source : sources) {
            array.add(source);
        }
    }

    /**
     * 只拉取本次校验需要的渠道大类目录。服务未注入或远程调用失败时记录错误并拒绝继续，
     * 不允许在没有目录的情况下创建启用来源的 Run。
     */
    private List<DynamicChannelDescriptor> loadChannelCatalogFailClosed(boolean includeWebSearch,
                                                                        boolean includeKnowledgeBase) {
        ExternalInfoDubboService service = externalInfoDubboService;
        if (service == null) {
            log.error("外部资讯渠道目录服务未注入，无法校验来源选择");
            throw new IllegalStateException("无法获取渠道目录，暂不能校验来源");
        }
        List<String> families = new ArrayList<>();
        if (includeWebSearch) {
            families.add("WEB_SEARCH");
        }
        if (includeKnowledgeBase) {
            families.add("KNOWLEDGE_BASE");
        }
        List<DynamicChannelDescriptor> channels = new ArrayList<>();
        Map<String, Boolean> seen = new LinkedHashMap<>();
        try {
            for (String family : families) {
                ListExternalChannelsResponse response = service.listExternalChannels(
                        ListExternalChannelsRequest.newBuilder().setChannelFamily(family).build());
                if (response == null) {
                    log.warn("外部资讯渠道目录返回为空，来源校验按空目录处理: family={}", family);
                    continue;
                }
                for (DynamicChannelDescriptor descriptor : SourceSelectionValidator.fromProtoDescriptors(
                        response.getChannelsList())) {
                    if (descriptor == null || descriptor.channelId() == null) {
                        continue;
                    }
                    if (seen.putIfAbsent(descriptor.channelId(), Boolean.TRUE) == null) {
                        channels.add(descriptor);
                    }
                }
            }
            return List.copyOf(channels);
        } catch (Exception e) {
            log.error("查询外部资讯渠道目录失败，暂不能校验来源: {}", e.getMessage(), e);
            throw new IllegalStateException("无法获取渠道目录，暂不能校验来源", e);
        }
    }

    private record ParsedSourceSelection(
            boolean webSearchEnabled,
            List<String> webSearchSources,
            boolean smartRetrievalEnabled,
            List<String> smartRetrievalSources,
            JsonNode root,
            String webSearchField,
            String smartRetrievalField
    ) {
        static ParsedSourceSelection allOff() {
            return new ParsedSourceSelection(false, null, false, null, null, null, null);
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

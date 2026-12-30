package world.willfrog.alphafrogmicro.frontend.controller.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunResultMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunStatusMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactPartMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactPartsMetaMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentSnapshotPartMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentSnapshotPartsMetaMessage;
import world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.DeleteAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.DownloadAgentArtifactRequest;
import world.willfrog.alphafrogmicro.agent.idl.DownloadAgentArtifactResponse;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCallDetailRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCallDetailResponse;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentDiagnosticReadCapabilitiesRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentDiagnosticReadCapabilitiesResponse;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentArtifactPartRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentArtifactPartsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCostRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCreditsResponse;
import world.willfrog.alphafrogmicro.agent.idl.RefreshAgentRunCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunStatusRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentSnapshotPartRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentSnapshotPartsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunEventsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunEventsResponse;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunsResponse;
import world.willfrog.alphafrogmicro.agent.idl.CancelAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.ExportAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.ExportAgentRunResponse;
import world.willfrog.alphafrogmicro.agent.idl.PauseAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.ResumeAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentArtifactsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentArtifactsResponse;
import world.willfrog.alphafrogmicro.agent.idl.SubmitAgentFeedbackRequest;
import world.willfrog.alphafrogmicro.agent.idl.UpdateAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.SendAgentMessageRequest;
import world.willfrog.alphafrogmicro.agent.idl.SendAgentMessageResponse;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentMessagesRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentMessagesResponse;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.agent.platform.capability.DebugParamInspector;
import world.willfrog.agent.platform.capability.ObservabilityTier;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agent.platform.form.FormDebugParams;
import world.willfrog.agent.platform.channel.SourceSelectionValidator;
import world.willfrog.externalinfo.channel.DynamicChannelDescriptor;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.alphafrogmicro.common.agent.AgentRunTerminalStatus;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunCreateConfig;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunCreateRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.ExperimentResultMetricsRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentArtifactResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentArtifactPartsMetaResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentExportRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentExportResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentFeedbackRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunEventResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunEventsPageResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunResumeRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunCostResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunCreditsResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunResultResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunListItemResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunListResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentSnapshotPartsMetaResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunStatusResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunUpdateRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentMessageSendRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentMessageSendResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentMessageItemResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentMessageListResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.TraceListResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentCallDetailResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.TraceDetailResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.TraceSpanItem;
import world.willfrog.alphafrogmicro.frontend.model.agent.TimelineResponse;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;
import world.willfrog.alphafrogmicro.frontend.service.agent.ExperimentResultMetricAssembler;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentCallDetailMapper;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentStructuredRpc;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentEventEnvelopeMapper;
import world.willfrog.agent.platform.display.CredentialRedactor;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentExternalObservabilityMapper;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentRawTraceDetailMapper;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentRunResultCacheService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentCreditGateway;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentTracePartsService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentTimelineMergeService;
import world.willfrog.alphafrogmicro.frontend.service.agent.WorkspaceArchiveWebService;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.frontend.advice.BacktestHttpStatusAdvice;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminOperationAuditService;

import java.util.Optional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Agent run HTTP API.
 * {@code /api/agent/**} routes exclusively to the {@code langchain} Dubbo group.
 * 棱镜（AlphaLens）。
 */
@RestController
@RequiredArgsConstructor
@Slf4j
public class AgentController {

    private static final String AGENT_RUNS = "/api/agent/runs";
    private static final String CHANNEL_FAMILY_WEB_SEARCH = "WEB_SEARCH";
    private static final String CHANNEL_FAMILY_KNOWLEDGE_BASE = "KNOWLEDGE_BASE";

    private static final int OBSERVABILITY_FULL_MAX_BYTES = 5 * 1024 * 1024;
    private static final int INLINE_FULL_MAX_BYTES = 256 * 1024;

    @DubboReference(group = "langchain", check = false)
    private AgentDubboService agentDubboServiceLangchain;

    @Autowired
    @Qualifier("marketNewsExternalInfoService")
    private ExternalInfoDubboService externalInfoDubboService;

    private final AgentAuthSupport authSupport;
    private final AgentCreditGateway creditGateway;
    private final ObjectMapper objectMapper;
    private final AgentRunResultCacheService runResultCacheService;
    private final AgentTracePartsService tracePartsService;
    private final AgentTimelineMergeService timelineMergeService;
    private final ExperimentResultMetricAssembler experimentResultMetricAssembler;
    private final UserCapabilityResolver userCapabilityResolver;

    @Autowired(required = false)
    private WorkspaceArchiveWebService workspaceArchiveWebService;

    @Autowired(required = false)
    private AdminOperationAuditService adminOperationAuditService;

    private AgentDubboService resolveService() {
        return agentDubboServiceLangchain;
    }

    /**
     * 管理员采集脚本的无副作用读取握手。通过 Dubbo provider 实际返回能力，避免
     * frontend 已升级而后端仍是旧版本时错误放行。
     */
    public ResponseWrapper<Map<String, Boolean>> diagnosticReadCapabilities(
            Authentication authentication) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (!caller.admin()) {
            return ResponseWrapper.error(ResponseCode.FORBIDDEN, "仅管理员可读取诊断采集能力");
        }
        try {
            GetAgentDiagnosticReadCapabilitiesResponse capabilities =
                    resolveService().getDiagnosticReadCapabilities(
                            GetAgentDiagnosticReadCapabilitiesRequest.newBuilder()
                                    .setUserId(userId)
                                    .setIsAdmin(true)
                                    .build());
            return ResponseWrapper.success(Map.of(
                    "adminCrossUserRead", capabilities.getAdminCrossUserRead(),
                    "noTouchRunLifecycle", capabilities.getNoTouchRunLifecycle(),
                    "artifactSkipLazyRegistration", capabilities.getArtifactSkipLazyRegistration()));
        } catch (RpcException e) {
            return handleRpcError(e, "查询管理员诊断读取能力");
        } catch (Exception e) {
            return handleError(e, "查询管理员诊断读取能力");
        }
    }

    @PostMapping(AGENT_RUNS)
    public ResponseWrapper<AgentRunResponse> create(Authentication authentication,
                                                    @RequestBody AgentRunCreateRequest request) {
        return createRun(authentication, request, agentDubboServiceLangchain);
    }

    private ResponseWrapper<AgentRunResponse> createRun(Authentication authentication,
                                                        AgentRunCreateRequest request,
                                                        AgentDubboService dubboService) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (!caller.active()) {
            return ResponseWrapper.error(ResponseCode.FORBIDDEN, "账号已被禁用，无法创建新任务");
        }
        boolean admin = caller.admin();
        if (!admin) {
            try {
                if (!creditGateway.hasPositiveRemainingCredit(userId)) {
                    return ResponseWrapper.error(ResponseCode.FORBIDDEN, "credit 余额不足，无法创建新任务");
                }
            } catch (RpcException e) {
                return handleRpcError(e, "查询 agent credit");
            } catch (Exception e) {
                return handleError(e, "查询 agent credit");
            }
        }
        if (request == null || request.message() == null || request.message().isBlank()) {
            return ResponseWrapper.paramError("message 不能为空");
        }
        try {
            AgentRunCreateConfig requestedConfig = request.config();
            UserCapabilities capabilities = userCapabilityResolver.resolve(caller.user());
            boolean ragOpen = userCapabilityResolver.isRagOpenFor(caller.user());
            SourceSelectionValidator.RawSelection rawSelection = requestedConfig != null
                    ? rawSelectionFromConfig(requestedConfig)
                    : rawSelectionFromContext(request.context());
            boolean webSearchEnabled = rawSelection.webSearchEnabled();
            List<String> webSearchSources = rawSelection.webSearchSources();
            boolean smartRetrievalEnabled = rawSelection.smartRetrievalEnabled();
            List<String> smartRetrievalSources = rawSelection.smartRetrievalSources();
            List<DynamicChannelDescriptor> channelCatalog = List.of();
            // 按需拉取对应渠道大类目录：知识库未开放时智能检索会直接按权限拒绝，
            // 只开网页搜索或只开知识库时也不应探测另一类渠道（尤其是知识库会访问向量数据库）。
            boolean needWebSearchCatalog = webSearchEnabled;
            boolean needKnowledgeBaseCatalog = smartRetrievalEnabled && ragOpen;
            if (needWebSearchCatalog || needKnowledgeBaseCatalog) {
                List<DynamicChannelDescriptor> mergedCatalog = new ArrayList<>();
                if (needWebSearchCatalog) {
                    mergedCatalog.addAll(loadChannelCatalog(CHANNEL_FAMILY_WEB_SEARCH));
                }
                if (needKnowledgeBaseCatalog) {
                    mergedCatalog.addAll(loadChannelCatalog(CHANNEL_FAMILY_KNOWLEDGE_BASE));
                }
                channelCatalog = mergedCatalog;
            }
            SourceSelectionValidator.NormalizedSelection normalizedSelection = SourceSelectionValidator.validate(
                    rawSelection,
                    capabilities,
                    ragOpen,
                    channelCatalog);
            AgentRunCreateConfig normalizedConfig = normalizeSourceSelection(requestedConfig, normalizedSelection);
            Map<String, Object> contextMap = request.context() == null
                    ? new HashMap<>()
                    : new HashMap<>(request.context());
            Map<String, Object> topLevel = new LinkedHashMap<>();
            putIfPresent(topLevel, "stage_config_json", request.stageConfigJson());
            putIfPresent(topLevel, "debugMode", request.debugMode());
            putIfPresent(topLevel, "captureLlmRequests", request.captureLlmRequests());
            putIfPresent(topLevel, "plannerCandidateCount", request.plannerCandidateCount());
            putIfPresent(topLevel, "provider", request.provider());
            putIfPresent(topLevel, "endpointName", request.endpointName());
            putIfPresent(topLevel, "modelName", request.modelName());
            assertDebugParamsAllowed(caller.user(), topLevel, contextMap);
            boolean captureLlmRequests = Boolean.TRUE.equals(request.captureLlmRequests());
            boolean debugMode = Boolean.TRUE.equals(request.debugMode())
                    || toBoolean(contextMap.get("debugMode"))
                    || toBoolean(contextMap.get("debug_mode"));
            String provider = nvl(request.provider());
            String modelName = nvl(request.modelName());
            String endpointName = nvl(request.endpointName());
            Integer plannerCandidateCount = request.plannerCandidateCount();
            if (normalizedConfig != null) {
                contextMap.put("config", normalizedConfig);
                ParsedModelSelection modelSelection = parseModelSelection(normalizedConfig.model());
                if (!modelSelection.modelName().isBlank()) {
                    modelName = modelSelection.modelName();
                }
                if (!modelSelection.endpointName().isBlank()) {
                    endpointName = modelSelection.endpointName();
                }
            }
            if (captureLlmRequests) {
                contextMap.put("captureLlmRequests", true);
            }
            if (debugMode) {
                contextMap.put("debugMode", true);
            }
            if (!provider.isBlank()) {
                contextMap.put("provider", provider);
            }
            int plannerCandidateCountForRpc = 0;
            if (plannerCandidateCount != null && plannerCandidateCount > 0) {
                plannerCandidateCountForRpc = plannerCandidateCount;
            }
            String contextJson = contextMap.isEmpty() ? "" : objectMapper.writeValueAsString(contextMap);
            String stageConfigJson = nvl(request.stageConfigJson());
            log.info("[AgentController] 创建 Run: userId={}, stageConfigJson={}", userId, stageConfigJson);
            AgentRunMessage run = dubboService.createRun(
                    CreateAgentRunRequest.newBuilder()
                            .setUserId(userId)
                            .setMessage(request.message())
                            .setContextJson(contextJson)
                            .setIdempotencyKey(nvl(request.idempotencyKey()))
                            .setModelName(modelName)
                            .setEndpointName(endpointName)
                            .setCaptureLlmRequests(captureLlmRequests)
                            .setProvider(provider)
                            .setPlannerCandidateCount(plannerCandidateCountForRpc)
                            .setDebugMode(debugMode)
                            .setStageConfigJson(stageConfigJson)
                            .setGenerateArtifacts(Boolean.TRUE.equals(request.generateArtifacts()))
                            .setWorkspaceRestoreVersionId(nvl(request.workspaceRestoreVersionId()))
                            .setWorkspaceRestoreLogicalWorkspaceId(
                                    nvl(request.workspaceRestoreLogicalWorkspaceId()))
                            .build());
            String auditError = recordAgentAudit(
                    caller.user(),
                    AdminOperationActions.RUN_START,
                    AdminOperationActions.TARGET_AGENT_RUN,
                    run.getId(),
                    AdminOperationActions.RESULT_SUCCESS);
            if (auditError != null) {
                return ResponseWrapper.systemError(auditError);
            }
            return ResponseWrapper.success(toRunResponse(run, caller.observabilityTier()));
        } catch (AgentPermissionDeniedException e) {
            recordAgentAudit(caller.user(), AdminOperationActions.RUN_START,
                    AdminOperationActions.TARGET_AGENT_RUN, "", AdminOperationActions.RESULT_DENIED);
            throw e;
        } catch (AgentSourceInvalidException e) {
            throw e;
        } catch (RpcException e) {
            recordAgentAudit(caller.user(), AdminOperationActions.RUN_START,
                    AdminOperationActions.TARGET_AGENT_RUN, "", AdminOperationActions.RESULT_FAILED);
            return handleRpcError(e, "创建 agent run");
        } catch (Exception e) {
            recordAgentAudit(caller.user(), AdminOperationActions.RUN_START,
                    AdminOperationActions.TARGET_AGENT_RUN, "", AdminOperationActions.RESULT_FAILED);
            return handleError(e, "创建 agent run");
        }
    }

    @GetMapping(AGENT_RUNS)
    public ResponseWrapper<AgentRunListResponse> list(Authentication authentication,
                                                      @RequestParam(value = "limit", required = false) Integer limit,
                                                      @RequestParam(value = "offset", required = false) Integer offset,
                                                      @RequestParam(value = "page", required = false) Integer page,
                                                      @RequestParam(value = "size", required = false) Integer size,
                                                      @RequestParam(value = "max", required = false) Integer max,
                                                      @RequestParam(value = "status", required = false, defaultValue = "") String status,
                                                      @RequestParam(value = "days", required = false, defaultValue = "0") int days) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            int resolvedLimit = resolveLimit(limit, size, max);
            int resolvedOffset = resolveOffset(offset, page, resolvedLimit);
            ListAgentRunsResponse resp = resolveService().listRuns(
                    ListAgentRunsRequest.newBuilder()
                            .setUserId(userId)
                            .setLimit(resolvedLimit)
                            .setOffset(resolvedOffset)
                            .setStatus(nvl(status))
                            .setDays(days)
                            .build()
            );
            List<AgentRunListItemResponse> items = new ArrayList<>();
            for (var item : resp.getItemsList()) {
                items.add(new AgentRunListItemResponse(
                        item.getId(),
                        emptyToNull(item.getMessage()),
                        item.getStatus(),
                        emptyToNull(item.getCreatedAt()),
                        emptyToNull(item.getCompletedAt()),
                        item.getHasArtifacts(),
                        item.getDurationMs() <= 0 ? null : item.getDurationMs(),
                        item.getTotalTokens() <= 0 ? null : item.getTotalTokens(),
                        item.getToolCalls() <= 0 ? null : item.getToolCalls()
                ));
            }
            return ResponseWrapper.success(new AgentRunListResponse(items, resp.getTotal(), resp.getHasMore()));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 agent run 列表");
        } catch (Exception e) {
            return handleError(e, "查询 agent run 列表");
        }
    }

    @GetMapping(AGENT_RUNS + "/{runId}")
    public ResponseWrapper<AgentRunResponse> get(Authentication authentication,
                                                @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            AgentRunMessage run = resolveService().getRun(GetAgentRunRequest.newBuilder()
                    .setUserId(userId)
                    .setId(runId)
                    .setIsAdmin(caller.admin())
                    .build());
            return ResponseWrapper.success(toRunResponse(run, caller.observabilityTier()));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 agent run");
        } catch (Exception e) {
            return handleError(e, "查询 agent run");
        }
    }

    @GetMapping(AGENT_RUNS + "/{runId}/workspace-versions")
    public ResponseWrapper<Map<String, Object>> listWorkspaceVersions(Authentication authentication,
                                                                      @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (workspaceArchiveWebService == null) {
            return ResponseWrapper.error(ResponseCode.SERVICE_UNAVAILABLE, "工作区归档查询暂不可用");
        }
        try {
            Map<String, Object> payload = workspaceArchiveWebService.listForUser(userId, runId);
            if (payload == null) {
                return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "run 不存在");
            }
            return ResponseWrapper.success(payload);
        } catch (Exception e) {
            return handleError(e, "查询工作区归档版本");
        }
    }

    public ResponseWrapper<AgentSnapshotPartsMetaResponse> snapshotParts(Authentication authentication,
                                                                        @PathVariable("runId") String runId,
                                                                        @RequestParam(value = "maxPartSize", required = false, defaultValue = "0") int maxPartSize) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (!caller.observabilityTier().atLeast(ObservabilityTier.ADMIN)) {
            return ResponseWrapper.permissionDenied("完整 snapshot 仅管理员可访问", null);
        }
        try {
            AgentSnapshotPartsMetaMessage meta = resolveService().getSnapshotPartsMeta(
                    GetAgentSnapshotPartsRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setMaxPartSize(maxPartSize)
                            .setIsAdmin(true)
                            .build()
            );
            if (AgentStructuredRpc.failed(meta.getSuccess(), meta.getErrorCode())) {
                return ResponseWrapper.error(
                        AgentStructuredRpc.responseCode(meta.getErrorCode()),
                        meta.getMessage());
            }
            return ResponseWrapper.success(toSnapshotPartsMetaResponse(meta));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 agent snapshot parts");
        } catch (Exception e) {
            return handleError(e, "查询 agent snapshot parts");
        }
    }

    public ResponseEntity<byte[]> snapshotPart(Authentication authentication,
                                               @PathVariable("runId") String runId,
                                               @PathVariable("partIndex") int partIndex,
                                               @RequestParam(value = "maxPartSize", required = false, defaultValue = "0") int maxPartSize) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return snapshotPartError(401, "UNAUTHORIZED");
        }
        if (!caller.observabilityTier().atLeast(ObservabilityTier.ADMIN)) {
            return snapshotPartError(403, "AGENT_PERMISSION_DENIED");
        }
        try {
            AgentSnapshotPartMessage part = resolveService().getSnapshotPart(
                    GetAgentSnapshotPartRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setPartIndex(partIndex)
                            .setMaxPartSize(maxPartSize)
                            .setIsAdmin(true)
                            .build()
            );
            if (AgentStructuredRpc.failed(part.getSuccess(), part.getErrorCode())) {
                return snapshotPartError(
                        AgentStructuredRpc.httpStatus(part.getErrorCode()),
                        part.getErrorCode());
            }
            byte[] content = part.getContent().toByteArray();
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentLength(content.length);
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
            headers.set("X-Snapshot-Compression", nvl(part.getCompression()));
            headers.set("X-Snapshot-Part-Index", String.valueOf(part.getPartIndex()));
            headers.set("X-Snapshot-Part-Size", String.valueOf(part.getPartSize()));
            headers.set("X-Snapshot-Total-Parts", String.valueOf(part.getTotalParts()));
            return ResponseEntity.ok().headers(headers).body(content);
        } catch (RpcException e) {
            log.error("查询 agent snapshot part 失败: {}", e.getMessage());
            return snapshotPartError(502, "RPC_ERROR");
        } catch (Exception e) {
            log.error("查询 agent snapshot part 失败", e);
            return snapshotPartError(500, "ERROR");
        }
    }

    @PutMapping(AGENT_RUNS + "/{runId}")
    public ResponseWrapper<AgentRunResponse> update(Authentication authentication,
                                                    @PathVariable("runId") String runId,
                                                    @RequestBody(required = false) AgentRunUpdateRequest request) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (request == null || request.title() == null || request.title().isBlank()) {
            return ResponseWrapper.paramError("title 不能为空");
        }
        String title = request.title().trim();
        if (title.length() > 120) {
            return ResponseWrapper.paramError("title 长度不能超过 120");
        }
        try {
            AgentRunMessage run = resolveService().updateRun(
                    UpdateAgentRunRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setTitle(title)
                            .build()
            );
            return ResponseWrapper.success(toRunResponse(run, caller.observabilityTier()));
        } catch (RpcException e) {
            return handleRpcError(e, "更新 agent run");
        } catch (Exception e) {
            return handleError(e, "更新 agent run");
        }
    }

    /**
     * 删除指定的 Agent Run（运行中的任务禁止删除）。
     * <p>
     * 删除行为说明：
     * <ul>
     *   <li>只能删除属于自己的 run（通过当前登录用户鉴权）</li>
     *   <li>运行中的 run（状态为 RECEIVED/PLANNING/EXECUTING/SUMMARIZING）禁止删除，需先取消或暂停</li>
     *   <li>删除后会同步清理 Redis 中的状态缓存</li>
     * </ul>
     * <p>
     * 异常响应：
     * <ul>
     *   <li>401：用户未登录</li>
     *   <li>404：run 不存在</li>
     *   <li>409：run 正在运行中，或子代理/外部任务仍在收尾，需稍后再删除</li>
     * </ul>
     *
     * @param authentication 当前用户认证信息
     * @param runId          要删除的 run ID（路径参数）
     * @return 删除成功返回 "ok"，失败返回对应错误码
     */
    @DeleteMapping(AGENT_RUNS + "/{runId}")
    public ResponseEntity<ResponseWrapper<String>> delete(Authentication authentication,
                                                          @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return toDeleteHttpEntity(ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在"));
        }
        try {
            resolveService().deleteRun(DeleteAgentRunRequest.newBuilder().setUserId(userId).setId(runId).build());
            return ResponseEntity.ok(ResponseWrapper.success("ok"));
        } catch (RpcException e) {
            return toDeleteHttpEntity(handleRpcError(e, "删除 agent run"));
        } catch (Exception e) {
            return toDeleteHttpEntity(handleError(e, "删除 agent run"));
        }
    }

    public ResponseWrapper<AgentRunEventsPageResponse> events(Authentication authentication,
                                                             @PathVariable("runId") String runId,
                                                             @RequestParam(value = "after_seq", required = false, defaultValue = "0") int afterSeq,
                                                             @RequestParam(value = "limit", required = false, defaultValue = "200") int limit) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListAgentRunEventsResponse resp = resolveService().listEvents(
                    ListAgentRunEventsRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setAfterSeq(Math.max(0, afterSeq))
                            .setLimit(Math.min(Math.max(1, limit), 500))
                            .setIsAdmin(caller.admin())
                            .build()
            );
            List<AgentRunEventResponse> items = new ArrayList<>();
            ObservabilityTier tier = caller.observabilityTier();
            for (var e : resp.getItemsList()) {
                items.add(AgentEventEnvelopeMapper.fromEventMessage(objectMapper, e, tier));
            }
            return ResponseWrapper.success(new AgentRunEventsPageResponse(items, resp.getNextAfterSeq(), resp.getHasMore()));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 agent events");
        } catch (Exception e) {
            return handleError(e, "查询 agent events");
        }
    }

    public ResponseWrapper<TimelineResponse> timeline(Authentication authentication,
                                                      @PathVariable("runId") String runId,
                                                      @RequestParam(value = "after_seq", required = false, defaultValue = "0") int afterSeq,
                                                      @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            int safeLimit = Math.min(Math.max(1, limit), 500);
            ListAgentRunEventsResponse resp = resolveService().listEvents(
                    ListAgentRunEventsRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setAfterSeq(Math.max(0, afterSeq))
                            .setLimit(safeLimit)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            List<TimelineResponse.TimelineItem> items = new ArrayList<>();
            String minEventTime = null;
            String maxEventTime = null;
            ObservabilityTier tier = caller.observabilityTier();
            for (var e : resp.getItemsList()) {
                Object payload = AgentExternalObservabilityMapper.parseEvent(
                        objectMapper, e.getPayloadJson(), e.getEventType(), tier);
                String eventTime = safeTimelineString(e.getCreatedAt(), 128);
                String eventType = safeTimelineString(e.getEventType(), 200);
                if (minEventTime == null || eventTime.compareTo(minEventTime) < 0) {
                    minEventTime = eventTime;
                }
                if (maxEventTime == null || eventTime.compareTo(maxEventTime) > 0) {
                    maxEventTime = eventTime;
                }
                items.add(new TimelineResponse.TimelineItem(
                        e.getSeq(),
                        "event",
                        null,
                        eventType,
                        eventTime,
                        safeTimelineString(timelineTitle(eventType, payload), 120),
                        null,
                        payload
                ));
            }
            appendTraceTimelineItems(userId, runId, caller.admin(), items, minEventTime, maxEventTime,
                    Math.max(0, safeLimit - items.size()), tier);
            items.sort(Comparator
                    .comparing(TimelineResponse.TimelineItem::time, Comparator.nullsLast(String::compareTo))
                    .thenComparing(TimelineResponse.TimelineItem::source, Comparator.nullsLast(String::compareTo))
                    .thenComparingInt(TimelineResponse.TimelineItem::seq));
            return ResponseWrapper.success(new TimelineResponse(items, resp.getNextAfterSeq(), resp.getHasMore()));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 timeline");
        } catch (Exception e) {
            return handleError(e, "查询 timeline");
        }
    }

    @PostMapping(AGENT_RUNS + "/{runId}:cancel")
    public ResponseWrapper<AgentRunResponse> cancel(Authentication authentication,
                                                   @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            AgentRunMessage run = resolveService().cancelRun(CancelAgentRunRequest.newBuilder().setUserId(userId).setId(runId).build());
            return ResponseWrapper.success(toRunResponse(run, caller.observabilityTier()));
        } catch (RpcException e) {
            return handleRpcError(e, "取消 agent run");
        } catch (Exception e) {
            return handleError(e, "取消 agent run");
        }
    }

    @PostMapping(AGENT_RUNS + "/{runId}:pause")
    public ResponseWrapper<AgentRunResponse> pause(Authentication authentication,
                                                  @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            AgentRunMessage run = resolveService().pauseRun(PauseAgentRunRequest.newBuilder().setUserId(userId).setId(runId).build());
            return ResponseWrapper.success(toRunResponse(run, caller.observabilityTier()));
        } catch (RpcException e) {
            return handleRpcError(e, "暂停 agent run");
        } catch (Exception e) {
            return handleError(e, "暂停 agent run");
        }
    }

    @PostMapping(AGENT_RUNS + "/{runId}:resume")
    public ResponseWrapper<AgentRunResponse> resume(Authentication authentication,
                                                   @PathVariable("runId") String runId,
                                                   @RequestBody(required = false) AgentRunResumeRequest request) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            String planOverrideJson = request == null ? "" : nvl(request.planOverrideJson());
            AgentRunMessage run = resolveService().resumeRun(ResumeAgentRunRequest.newBuilder()
                    .setUserId(userId)
                    .setId(runId)
                    .setPlanOverrideJson(planOverrideJson)
                    .build());
            return ResponseWrapper.success(toRunResponse(run, caller.observabilityTier()));
        } catch (RpcException e) {
            return handleRpcError(e, "续做 agent run");
        } catch (Exception e) {
            return handleError(e, "续做 agent run");
        }
    }

    @GetMapping(AGENT_RUNS + "/{runId}/result")
    public ResponseEntity<ResponseWrapper<AgentRunResultResponse>> result(Authentication authentication,
                                                                          @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseEntity.status(401).body(ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在"));
        }
        try {
            ObservabilityTier tier = caller.observabilityTier();
            AgentRunResultMessage result = loadRunResult(userId, runId, caller.admin());
            AgentRunResultResponse body = new AgentRunResultResponse(
                    result.getId(),
                    result.getStatus(),
                    emptyToNull(result.getAnswer()),
                    emptyToNull(result.getAnswerMarkdown()),
                    parseOutboundJson(result.getStructuredAnswerJson(),
                            AgentExternalObservabilityMapper.viewFor(
                                    tier, AgentExternalObservabilityMapper.View.STRUCTURED),
                            tier),
                    parseOutboundJson(result.getPayloadJson(),
                            AgentExternalObservabilityMapper.viewFor(
                                    tier, AgentExternalObservabilityMapper.View.RUN_SNAPSHOT),
                            tier),
                    null,
                    Math.max(0, result.getTotalCreditsConsumed())
            );
            if (!"COMPLETED".equalsIgnoreCase(result.getStatus())) {
                return ResponseEntity.status(202).body(ResponseWrapper.success(body, "任务未完成"));
            }
            return ResponseEntity.ok(ResponseWrapper.success(body));
        } catch (RpcException e) {
            return ResponseEntity.ok(handleRpcError(e, "获取 agent result"));
        } catch (Exception e) {
            return ResponseEntity.ok(handleError(e, "获取 agent result"));
        }
    }

    @GetMapping(AGENT_RUNS + "/{runId}/cost")
    public ResponseWrapper<AgentRunCostResponse> cost(Authentication authentication,
                                                      @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            AgentRunCostMessage cost = resolveService().getRunCost(
                    GetAgentRunCostRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setIsAdmin(caller.allowAdminDiagnostics())
                            .build()
            );
            return ResponseWrapper.success(toCostResponse(cost));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 agent run cost");
        } catch (Exception e) {
            return handleError(e, "查询 agent run cost");
        }
    }

    /**
     * 解析一次登录上下文，再按根运行编号批量读取指标。
     * 用户编号为空时返回未登录；有效上下文交由批量读取服务核对和去重。
     */
    @PostMapping("/api/agent/experiment-results/metrics")
    public ResponseWrapper<Map<String, ExperimentResultMetricAssembler.RootRunMetrics>> experimentResultMetrics(
            Authentication authentication,
            @RequestBody ExperimentResultMetricsRequest request) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (caller.userId() == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        List<String> rootRunIds = request == null ? null : request.rootRunIds();
        return ResponseWrapper.success(experimentResultMetricAssembler.loadByRoots(caller, rootRunIds));
    }

    @GetMapping(AGENT_RUNS + "/{runId}/credits")
    public ResponseWrapper<AgentRunCreditsResponse> runCredits(Authentication authentication,
                                                               @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            GetAgentRunCreditsResponse resp = resolveService().getRunCredits(
                    GetAgentRunCreditsRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            return ResponseWrapper.success(toRunCreditsResponse(resp, caller.observabilityTier()));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 agent run credits");
        } catch (Exception e) {
            return handleError(e, "查询 agent run credits");
        }
    }

    @PostMapping(AGENT_RUNS + "/{runId}/credits:refresh")
    public ResponseWrapper<AgentRunCreditsResponse> refreshRunCredits(Authentication authentication,
                                                                       @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            GetAgentRunCreditsResponse resp = agentDubboServiceLangchain.refreshRunCredits(
                    RefreshAgentRunCreditsRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            return ResponseWrapper.success(toRunCreditsResponse(resp, caller.observabilityTier()));
        } catch (RpcException e) {
            return handleRpcError(e, "刷新 agent run credits");
        } catch (Exception e) {
            return handleError(e, "刷新 agent run credits");
        }
    }

    @GetMapping(AGENT_RUNS + "/{runId}/status")
    public ResponseWrapper<AgentRunStatusResponse> status(Authentication authentication,
                                                          @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            AgentDubboService service = resolveService();
            AgentRunStatusMessage status = service.getStatus(
                    GetAgentRunStatusRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            boolean admin = caller.admin();
            ObservabilityTier tier = caller.observabilityTier();
            boolean adminView = tier.atLeast(ObservabilityTier.ADMIN);
            return ResponseWrapper.success(new AgentRunStatusResponse(
                    status.getId(),
                    AgentRunTerminalStatus.normalize(status.getStatus()),
                    emptyToNull(status.getPhase()),
                    emptyToNull(status.getCurrentTool()),
                    emptyToNull(status.getLastEventType()),
                    emptyToNull(status.getLastEventAt()),
                    AgentExternalObservabilityMapper.parseEvent(
                            objectMapper, status.getLastEventPayloadJson(), status.getLastEventType(), tier),
                    parseOutboundJson(status.getPlanJson(),
                            AgentExternalObservabilityMapper.viewFor(tier, AgentExternalObservabilityMapper.View.PLAN),
                            tier),
                    parseOutboundJson(status.getProgressJson(),
                            AgentExternalObservabilityMapper.viewFor(tier, AgentExternalObservabilityMapper.View.STATUS),
                            tier),
                    adminView ? parseOutboundJson(status.getObservabilityJson(),
                            AgentExternalObservabilityMapper.View.ADMIN, tier) : null,
                    parseOutboundJson(status.getObservabilitySummaryJson(),
                            AgentExternalObservabilityMapper.viewFor(tier, AgentExternalObservabilityMapper.View.STATUS),
                            tier),
                    adminView && status.getObservabilityFullAvailable(),
                    Math.max(0, status.getTotalCreditsConsumed()),
                    status.getEventCount() > 0 ? status.getEventCount() : null,
                    latestEventSeq(service, userId, runId, admin),
                    status.getStartedAtMs() > 0 ? status.getStartedAtMs() : null,
                    status.getCompletedAtMs() > 0 ? status.getCompletedAtMs() : null,
                    status.getElapsedMs() > 0 ? status.getElapsedMs() : null,
                    emptyToNull(status.getPlanningMode())
            ));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 agent status");
        } catch (Exception e) {
            return handleError(e, "查询 agent status");
        }
    }

    /** REST 恢复只使用实际 durable seq，禁止用 eventCount 推算游标。 */
    private Integer latestEventSeq(AgentDubboService service, String userId, String runId, boolean admin) {
        try {
            ListAgentRunEventsResponse latest = service.listEvents(
                    ListAgentRunEventsRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setLatest(true)
                            .setLimit(1)
                            .setIsAdmin(admin)
                            .build());
            if (latest == null) {
                return null;
            }
            int maxSeq = 0;
            for (var event : latest.getItemsList()) {
                maxSeq = Math.max(maxSeq, event.getSeq());
            }
            return maxSeq > 0 ? maxSeq : null;
        } catch (Exception e) {
            log.debug("Unable to load latest durable seq for runId={}: {}", runId, e.getMessage());
            return null;
        }
    }

    public ResponseWrapper<Object> observabilityFull(Authentication authentication,
                                                     @PathVariable("runId") String runId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (!caller.observabilityTier().atLeast(ObservabilityTier.ADMIN)) {
            return ResponseWrapper.permissionDenied(
                    "完整 observability 仅管理员可访问，请使用 traces、timeline 或 call detail", null);
        }
        try {
            AgentRunResultMessage result = loadRunResult(userId, runId, true);
            String observabilityJson = result.getObservabilityJson();
            if (observabilityJson != null
                    && observabilityJson.getBytes(StandardCharsets.UTF_8).length > OBSERVABILITY_FULL_MAX_BYTES) {
                return ResponseWrapper.error(
                        ResponseCode.BUSINESS_ERROR,
                        "observability 过大，请使用 /traces 或 /timeline 分页接口"
                );
            }
            Object observability = parseOutboundJson(observabilityJson, AgentExternalObservabilityMapper.View.ADMIN);
            if (observability == null) {
                return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "observability 不存在");
            }
            List<AgentArtifactResponse> artifacts = loadArtifactResponses(
                    userId, runId, caller.admin(), true);
            return ResponseWrapper.success(attachArtifactsToObservability(observability, runId, artifacts));
        } catch (RpcException e) {
            return handleRpcError(e, "查询完整 observability");
        } catch (Exception e) {
            return handleError(e, "查询完整 observability");
        }
    }

    public ResponseWrapper<TraceListResponse> traces(Authentication authentication,
                                                     @PathVariable("runId") String runId,
                                                     @RequestParam(value = "type", required = false, defaultValue = "") String type,
                                                     @RequestParam(value = "phase", required = false, defaultValue = "") String phase,
                                                     @RequestParam(value = "after", required = false, defaultValue = "0") int after,
                                                     @RequestParam(value = "limit", required = false, defaultValue = "100") int limit) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            boolean admin = caller.admin();
            ObservabilityTier tier = caller.observabilityTier();
            AgentRunResultMessage result = loadRunResult(userId, runId, admin);
            String obsJson = result.getObservabilityJson();
            if (obsJson == null || obsJson.isBlank()) {
                return ResponseWrapper.success(new TraceListResponse(List.of(),
                        new TraceListResponse.TraceSummary(0, 0, 0, 0)));
            }

            Map<String, Object> obs = objectMapper.readValue(obsJson, Map.class);
            Map<String, Object> diagnostics = obs.get("diagnostics") instanceof Map
                    ? (Map<String, Object>) obs.get("diagnostics") : Map.of();
            Map<String, Object> summary = obs.get("summary") instanceof Map
                    ? (Map<String, Object>) obs.get("summary") : Map.of();

            List<TraceSpanItem> spans = new ArrayList<>();

            // LLM Traces
            Object llmTracesObj = diagnostics.get("llmTraces");
            if (llmTracesObj instanceof List<?> llmTraces) {
                for (Object item : llmTraces) {
                    if (item instanceof Map<?, ?> m) {
                        spans.add(TraceSpanItem.builder()
                                .type("llm")
                                .traceId(strVal(m.get("traceId")))
                                .time(strVal(m.get("time")))
                                .phase(strVal(m.get("phase")))
                                .todoId(emptyToNull(strVal(m.get("todoId"))))
                                .durationMs(longVal(m.get("durationMs")))
                                .model(strVal(m.get("model")))
                                .inputTokens(nullableLong(m.get("inputTokens")))
                                .outputTokens(nullableLong(m.get("outputTokens")))
                                .hasError(boolVal(m.get("hasError")))
                                .hasInputMessages(m.get("inputMessages") != null)
                                .hasReasoning(m.get("reasoningText") != null
                                        && !strVal(m.get("reasoningText")).isBlank())
                                .outputSummary(AgentExternalObservabilityMapper.safePreview(m.get("responsePreview"), 200))
                                .build());
                    }
                }
            }

            // Tool Traces
            Object toolTracesObj = diagnostics.get("toolTraces");
            if (toolTracesObj instanceof List<?> toolTraces) {
                for (Object item : toolTraces) {
                    if (item instanceof Map<?, ?> m) {
                        spans.add(TraceSpanItem.builder()
                                .type("tool")
                                .traceId(strVal(m.get("traceId")))
                                .time(strVal(m.get("time")))
                                .phase(strVal(m.get("phase")))
                                .todoId(emptyToNull(strVal(m.get("todoId"))))
                                .durationMs(longVal(m.get("durationMs")))
                                .toolName(strVal(m.get("toolName")))
                                .displayName(safeDisplayField(m.get("toolDisplayName")))
                                .displaySummary(safeDisplayField(m.get("displaySummary")))
                                .success(boolVal(m.get("success")))
                                .cacheHit(boolVal(m.get("cacheHit")))
                                .decisionLlmTraceId(emptyToNull(strVal(m.get("decisionLlmTraceId"))))
                                .outputSummary(AgentExternalObservabilityMapper.safePreview(m.get("outputPreview"), 200))
                                .build());
                    }
                }
            }

            String typeFilter = nvl(type).trim().toLowerCase();
            String phaseFilter = nvl(phase).trim().toLowerCase();
            if (!typeFilter.isBlank()) {
                spans.removeIf(s -> s.getType() == null || !typeFilter.equalsIgnoreCase(s.getType()));
            }
            if (!phaseFilter.isBlank()) {
                spans.removeIf(s -> s.getPhase() == null || !phaseFilter.equalsIgnoreCase(s.getPhase()));
            }

            // Sort by time, assign seq
            spans.sort(Comparator.comparing(s -> s.getTime() == null ? "" : s.getTime()));
            AtomicInteger seqCounter = new AtomicInteger(1);
            spans.forEach(s -> s.setSeq(seqCounter.getAndIncrement()));
            int safeAfter = Math.max(0, after);
            int safeLimit = Math.min(Math.max(1, limit), 500);
            spans = spans.stream()
                    .filter(s -> s.getSeq() > safeAfter)
                    .limit(safeLimit)
                    .toList();

            spans.forEach(span -> applyTraceSpanTier(span, tier));
            boolean runStats = tier.atLeast(ObservabilityTier.EXTENDED);
            TraceListResponse.TraceSummary traceSummary = new TraceListResponse.TraceSummary(
                    runStats ? longVal(summary.get("llmCalls")) : 0,
                    runStats ? longVal(summary.get("toolCalls")) : 0,
                    runStats ? longVal(summary.get("totalDurationMs")) : 0,
                    runStats ? longVal(summary.get("totalTokens")) : 0
            );

            return ResponseWrapper.success(new TraceListResponse(spans, traceSummary));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 traces");
        } catch (Exception e) {
            return handleError(e, "查询 traces");
        }
    }

    public ResponseWrapper<TraceDetailResponse> traceDetail(Authentication authentication,
                                                            @PathVariable("runId") String runId,
                                                            @PathVariable("traceId") String traceId,
                                                            @RequestParam(value = "full", defaultValue = "false") boolean full,
                                                            @RequestParam(value = "maxPartSize", required = false, defaultValue = "0") int maxPartSize) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        boolean admin = caller.admin();
        ObservabilityTier tier = caller.observabilityTier();
        if (full && !tier.atLeast(ObservabilityTier.ADMIN)) {
            return ResponseWrapper.permissionDenied("完整 trace 仅管理员可访问", null);
        }
        try {
            AgentRunResultMessage result = loadRunResult(userId, runId, admin);
            String obsJson = result.getObservabilityJson();
            if (obsJson == null || obsJson.isBlank()) {
                return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "trace 不存在");
            }

            Map<String, Object> obs = objectMapper.readValue(obsJson, Map.class);
            Map<String, Object> diagnostics = obs.get("diagnostics") instanceof Map
                    ? (Map<String, Object>) obs.get("diagnostics") : Map.of();

            // Search in LLM Traces
            Object llmTracesObj = diagnostics.get("llmTraces");
            if (llmTracesObj instanceof List<?> llmTraces) {
                for (Object item : llmTraces) {
                    if (item instanceof Map<?, ?> m && traceId.equals(strVal(m.get("traceId")))) {
                        TraceDetailResponse response = TraceDetailResponse.builder()
                                .type("llm")
                                .traceId(strVal(m.get("traceId")))
                                .phase(strVal(m.get("phase")))
                                .todoId(emptyToNull(strVal(m.get("todoId"))))
                                .todoSequence(m.get("todoSequence") instanceof Number n ? n.intValue() : null)
                                .time(strVal(m.get("time")))
                                .durationMs(tier.atLeast(ObservabilityTier.STANDARD) ? longVal(m.get("durationMs")) : null)
                                .model(tier.atLeast(ObservabilityTier.STANDARD) ? strVal(m.get("model")) : null)
                                .endpoint(tier.atLeast(ObservabilityTier.STANDARD)
                                        ? AgentExternalObservabilityMapper.safePreview(m.get("endpoint"), 2000) : null)
                                .inputTokens(tier.atLeast(ObservabilityTier.STANDARD) ? nullableLong(m.get("inputTokens")) : null)
                                .outputTokens(tier.atLeast(ObservabilityTier.STANDARD) ? nullableLong(m.get("outputTokens")) : null)
                                .cachedTokens(tier.atLeast(ObservabilityTier.STANDARD)
                                        && m.get("cachedTokens") instanceof Number n ? n.intValue() : null)
                                .actualCost(tier.atLeast(ObservabilityTier.EXTENDED)
                                        && m.get("actualCost") instanceof Number n ? n.doubleValue() : null)
                                .inputMessages(null)
                                .outputText(null)
                                .reasoningText(null)
                                .hasError(boolVal(m.get("hasError")))
                                .error(emptyToNull(AgentExternalObservabilityMapper.safePreview(m.get("error"), 2000)))
                                .attempts(null)
                                .httpRequest(null)
                                .httpResponse(null)
                                .curlCommand(null)
                                .build();
                        return full ? enrichFullTraceResponse(response, userId, runId, traceId, admin, m, maxPartSize)
                                : ResponseWrapper.success(response);
                    }
                }
            }

            // Search in Tool Traces
            Object toolTracesObj = diagnostics.get("toolTraces");
            if (toolTracesObj instanceof List<?> toolTraces) {
                for (Object item : toolTraces) {
                    if (item instanceof Map<?, ?> m && traceId.equals(strVal(m.get("traceId")))) {
                        TraceDetailResponse response = TraceDetailResponse.builder()
                                .type("tool")
                                .traceId(strVal(m.get("traceId")))
                                .phase(strVal(m.get("phase")))
                                .todoId(emptyToNull(strVal(m.get("todoId"))))
                                .todoSequence(m.get("todoSequence") instanceof Number n ? n.intValue() : null)
                                .time(strVal(m.get("time")))
                                .durationMs(tier.atLeast(ObservabilityTier.STANDARD) ? longVal(m.get("durationMs")) : null)
                                .error(emptyToNull(AgentExternalObservabilityMapper.safePreview(m.get("error"), 2000)))
                                .toolName(strVal(m.get("toolName")))
                                .params(null)
                                .output(null)
                                .success(boolVal(m.get("success")))
                                .cacheHit(boolVal(m.get("cacheHit")))
                                .cacheKey(null)
                                .decisionLlmTraceId(emptyToNull(strVal(m.get("decisionLlmTraceId"))))
                                .decisionExcerpt(null)
                                .build();
                        return full ? enrichFullTraceResponse(response, userId, runId, traceId, admin, m, maxPartSize)
                                : ResponseWrapper.success(response);
                    }
                }
            }

            return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "trace 不存在");
        } catch (RpcException e) {
            return handleRpcError(e, "查询 trace 详情");
        } catch (Exception e) {
            return handleError(e, "查询 trace 详情");
        }
    }

    public ResponseWrapper<AgentCallDetailResponse> llmCallDetail(Authentication authentication,
                                                                @PathVariable("runId") String runId,
                                                                @PathVariable("llmCallId") String llmCallId,
                                                                @RequestParam(value = "includeThinking", defaultValue = "false") boolean includeThinking) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        if (includeThinking && !caller.observabilityTier().atLeast(ObservabilityTier.ADMIN)) {
            return ResponseWrapper.permissionDenied("includeThinking 仅管理员可使用", null);
        }
        boolean effectiveIncludeThinking = includeThinking
                && caller.observabilityTier().atLeast(ObservabilityTier.ADMIN);
        return safeCallDetail(caller, runId, "llm", llmCallId, effectiveIncludeThinking);
    }

    public ResponseWrapper<AgentCallDetailResponse> toolCallDetail(Authentication authentication,
                                                                   @PathVariable("runId") String runId,
                                                                   @PathVariable("toolCallId") String toolCallId) {
        return safeCallDetail(authSupport.resolve(authentication), runId, "tool", toolCallId, false);
    }

    private ResponseWrapper<AgentCallDetailResponse> safeCallDetail(AgentAuthSupport.AgentAuthContext caller,
                                                                  String runId,
                                                                  String type,
                                                                  String callId,
                                                                  boolean includeThinking) {
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            GetAgentCallDetailResponse resp = loadCallDetail(userId, runId, callId, type, caller.admin(), false);
            if (AgentStructuredRpc.failed(resp.getSuccess(), resp.getErrorCode())) {
                return ResponseWrapper.error(
                        AgentStructuredRpc.responseCode(resp.getErrorCode()),
                        resp.getMessage());
            }
            Optional<Map<String, Object>> trace = parseTraceJson(resp.getObservabilityTraceJson());
            if (trace.isEmpty()) {
                return ResponseWrapper.success(AgentCallDetailMapper.unavailable(type, callId, runId));
            }
            Optional<String> blob = blankToEmpty(resp.getDetailJson());
            ObservabilityTier tier = caller.observabilityTier();
            if ("llm".equals(type)) {
                return ResponseWrapper.success(AgentCallDetailMapper.resolveLlmDetail(
                        trace.get(), callId, runId, blob, includeThinking, tier));
            }
            return ResponseWrapper.success(AgentCallDetailMapper.resolveToolDetail(
                    trace.get(), callId, runId, blob, tier));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 call 详情");
        } catch (Exception e) {
            return handleError(e, "查询 call 详情");
        }
    }

    public ResponseWrapper<TraceDetailResponse.FullDetailParts> traceFullParts(Authentication authentication,
                                                                              @PathVariable("runId") String runId,
                                                                              @PathVariable("traceId") String traceId,
                                                                              @RequestParam(value = "maxPartSize", required = false, defaultValue = "0") int maxPartSize) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (!caller.observabilityTier().atLeast(ObservabilityTier.ADMIN)) {
            return ResponseWrapper.permissionDenied("完整 trace parts 仅管理员可访问", null);
        }
        try {
            AgentRunResultMessage result = loadRunResult(userId, runId, true);
            Optional<TraceLookup> lookup = findTrace(result.getObservabilityJson(), traceId);
            if (lookup.isEmpty()) {
                return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "trace 不存在");
            }
            AgentRawTraceDetailMapper.FullTracePayload payload = resolveFullPayload(
                    userId, runId, traceId, true, lookup.get())
                    .orElse(null);
            if (payload == null) {
                return rawTraceMissingResponse(userId, runId, traceId, true, lookup.get());
            }
            return ResponseWrapper.success(tracePartsService.describe(runId, traceId, payload, maxPartSize));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 trace full parts");
        } catch (Exception e) {
            return handleError(e, "查询 trace full parts");
        }
    }

    public ResponseEntity<byte[]> traceFullPart(Authentication authentication,
                                                @PathVariable("runId") String runId,
                                                @PathVariable("traceId") String traceId,
                                                @PathVariable("partIndex") int partIndex,
                                                @RequestParam(value = "maxPartSize", required = false, defaultValue = "0") int maxPartSize) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return traceFullPartError(401, "UNAUTHORIZED");
        }
        if (!caller.observabilityTier().atLeast(ObservabilityTier.ADMIN)) {
            return traceFullPartError(403, "AGENT_PERMISSION_DENIED");
        }
        try {
            AgentRunResultMessage result = loadRunResult(userId, runId, true);
            Optional<TraceLookup> lookup = findTrace(result.getObservabilityJson(), traceId);
            if (lookup.isEmpty()) {
                return traceFullPartError(404, "TRACE_NOT_FOUND");
            }
            AgentRawTraceDetailMapper.FullTracePayload payload = resolveFullPayload(
                    userId, runId, traceId, true, lookup.get())
                    .orElse(null);
            if (payload == null) {
                boolean expired = rawTraceExpired(userId, runId, traceId, true, lookup.get());
                return traceFullPartError(expired ? 410 : 404,
                        expired ? "RAW_TRACE_EXPIRED" : "RAW_TRACE_NOT_FOUND");
            }
            AgentTracePartsService.PreparedFullParts prepared = tracePartsService.prepare(payload, maxPartSize);
            if (partIndex < 0 || partIndex >= prepared.totalParts()) {
                return traceFullPartError(400, "PART_INDEX_OUT_OF_RANGE");
            }
            byte[] content = tracePartsService.part(prepared, partIndex);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentLength(content.length);
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
            headers.set("X-Trace-Full-Run-Id", nvl(runId));
            headers.set("X-Trace-Full-Trace-Id", nvl(traceId));
            headers.set("X-Trace-Full-Compression", "gzip");
            headers.set("X-Trace-Full-Part-Index", String.valueOf(partIndex));
            headers.set("X-Trace-Full-Part-Size", String.valueOf(prepared.partSize()));
            headers.set("X-Trace-Full-Total-Parts", String.valueOf(prepared.totalParts()));
            headers.set("X-Trace-Full-Checksum", prepared.checksum());
            return ResponseEntity.ok().headers(headers).body(content);
        } catch (RpcException e) {
            log.error("查询 trace full part 失败: runId={}, traceId={}, err={}", runId, traceId, e.getMessage());
            return traceFullPartError(502, "RPC_ERROR");
        } catch (Exception e) {
            log.error("查询 trace full part 失败: runId={}, traceId={}", runId, traceId, e);
            return traceFullPartError(500, "ERROR");
        }
    }

    private ResponseWrapper<TraceDetailResponse> enrichFullTraceResponse(TraceDetailResponse response,
                                                                         String userId,
                                                                         String runId,
                                                                         String traceId,
                                                                         boolean admin,
                                                                         Map<?, ?> trace,
                                                                         int maxPartSize) {
        TraceLookup lookup = new TraceLookup(response.getType(), (Map<?, ?>) trace);
        Optional<AgentRawTraceDetailMapper.FullTracePayload> payloadOpt =
                resolveFullPayload(userId, runId, traceId, admin, lookup);
        if (payloadOpt.isEmpty()) {
            return rawTraceMissingResponse(userId, runId, traceId, admin, lookup);
        }
        AgentRawTraceDetailMapper.FullTracePayload payload = payloadOpt.get();
        if (payload.thresholdBytes().length <= INLINE_FULL_MAX_BYTES) {
            response.setFullDetail(payload.fullDetail());
        } else {
            response.setFullDetailParts(tracePartsService.describe(runId, traceId, payload, maxPartSize));
        }
        return ResponseWrapper.success(response);
    }

    private Optional<AgentRawTraceDetailMapper.FullTracePayload> resolveFullPayload(String userId,
                                                                                   String runId,
                                                                                   String traceId,
                                                                                   boolean admin,
                                                                                   TraceLookup lookup) {
        GetAgentCallDetailResponse resp = loadCallDetail(userId, runId, traceId, lookup.type(), admin, true);
        if (AgentStructuredRpc.failed(resp.getSuccess(), resp.getErrorCode())) {
            return Optional.empty();
        }
        if ("llm".equals(lookup.type())) {
            Optional<String> raw = blankToEmpty(resp.getRawContentJson());
            if (raw.isEmpty()) {
                return Optional.empty();
            }
            Map<String, Object> meta = blankToEmpty(resp.getRawMetaJson())
                    .map(json -> AgentRawTraceDetailMapper.parseMeta(objectMapper, json))
                    .orElseGet(LinkedHashMap::new);
            return Optional.of(AgentRawTraceDetailMapper.buildLlmPayload(objectMapper, runId, traceId, raw.get(), meta));
        }
        if ("tool".equals(lookup.type())) {
            Optional<String> detail = blankToEmpty(firstNonBlank(resp.getRawContentJson(), resp.getDetailJson()));
            return detail.map(json -> AgentRawTraceDetailMapper.buildToolPayload(objectMapper, runId, traceId, json));
        }
        return Optional.empty();
    }

    private <T> ResponseWrapper<T> rawTraceMissingResponse(String userId,
                                                          String runId,
                                                          String traceId,
                                                          boolean admin,
                                                          TraceLookup lookup) {
        if (rawTraceExpired(userId, runId, traceId, admin, lookup)) {
            return ResponseWrapper.error(ResponseCode.DATA_EXPIRED, "RAW_TRACE_EXPIRED");
        }
        return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "RAW_TRACE_NOT_FOUND");
    }

    private boolean rawTraceExpired(String userId,
                                   String runId,
                                   String traceId,
                                   boolean admin,
                                   TraceLookup lookup) {
        if ("llm".equals(lookup.type())) {
            GetAgentCallDetailResponse resp = loadCallDetail(userId, runId, traceId, "llm", admin, true);
            Optional<String> metaJson = blankToEmpty(resp.getRawMetaJson());
            if (metaJson.isEmpty()) {
                return false;
            }
            Map<String, Object> meta = AgentRawTraceDetailMapper.parseMeta(objectMapper, metaJson.get());
            Long expiresAt = nullableLong(meta.get("expiresAtMillis"));
            return expiresAt != null && System.currentTimeMillis() > expiresAt;
        }
        return boolVal(lookup.trace().get("detailBlobStored"));
    }

    private GetAgentCallDetailResponse loadCallDetail(String userId,
                                                     String runId,
                                                     String callId,
                                                     String type,
                                                     boolean admin,
                                                     boolean includeRaw) {
        return resolveService().getCallDetail(
                GetAgentCallDetailRequest.newBuilder()
                        .setUserId(nvl(userId))
                        .setRunId(nvl(runId))
                        .setCallId(nvl(callId))
                        .setType(nvl(type))
                        .setIsAdmin(admin)
                        .setIncludeRaw(includeRaw)
                        .build());
    }

    @SuppressWarnings("unchecked")
    private Optional<Map<String, Object>> parseTraceJson(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            Map<String, Object> trace = objectMapper.readValue(json, Map.class);
            return Optional.of(trace);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static Optional<String> blankToEmpty(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(value);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second;
    }

    private Optional<TraceLookup> findTrace(String obsJson, String traceId) {
        if (obsJson == null || obsJson.isBlank()) {
            return Optional.empty();
        }
        try {
            Map<String, Object> obs = objectMapper.readValue(obsJson, Map.class);
            Map<String, Object> diagnostics = obs.get("diagnostics") instanceof Map
                    ? (Map<String, Object>) obs.get("diagnostics") : Map.of();
            Object llmTracesObj = diagnostics.get("llmTraces");
            if (llmTracesObj instanceof List<?> llmTraces) {
                for (Object item : llmTraces) {
                    if (item instanceof Map<?, ?> m && traceId.equals(strVal(m.get("traceId")))) {
                        return Optional.of(new TraceLookup("llm", m));
                    }
                }
            }
            Object toolTracesObj = diagnostics.get("toolTraces");
            if (toolTracesObj instanceof List<?> toolTraces) {
                for (Object item : toolTraces) {
                    if (item instanceof Map<?, ?> m && traceId.equals(strVal(m.get("traceId")))) {
                        return Optional.of(new TraceLookup("tool", m));
                    }
                }
            }
        } catch (Exception ignore) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private ResponseEntity<byte[]> traceFullPartError(int status, String code) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentLength(0);
        headers.set("X-Trace-Full-Error", code);
        return ResponseEntity.status(status).headers(headers).body(new byte[0]);
    }

    private record TraceLookup(String type, Map<?, ?> trace) {
    }

    public ResponseWrapper<List<AgentArtifactResponse>> artifacts(Authentication authentication,
                                                                  @PathVariable("runId") String runId) {
        return artifacts(authentication, runId, false);
    }

    public ResponseWrapper<List<AgentArtifactResponse>> artifacts(Authentication authentication,
                                                                  String runId,
                                                                  boolean skipLazyRegistration) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            return ResponseWrapper.success(loadArtifactResponses(
                    userId, runId, caller.admin(), skipLazyRegistration));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 artifacts");
        } catch (Exception e) {
            return handleError(e, "查询 artifacts");
        }
    }

    public ResponseWrapper<AgentArtifactPartsMetaResponse> artifactParts(Authentication authentication,
                                                                        @PathVariable("runId") String runId,
                                                                        @PathVariable("artifactId") String artifactId,
                                                                        @RequestParam(value = "maxPartSize", required = false, defaultValue = "0") int maxPartSize) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            AgentArtifactPartsMetaMessage meta = resolveService().getArtifactPartsMeta(
                    GetAgentArtifactPartsRequest.newBuilder()
                            .setUserId(userId)
                            .setArtifactId(artifactId)
                            .setMaxPartSize(maxPartSize)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            if (AgentStructuredRpc.failed(meta.getSuccess(), meta.getErrorCode())) {
                return ResponseWrapper.error(
                        AgentStructuredRpc.responseCode(meta.getErrorCode()),
                        meta.getMessage());
            }
            return ResponseWrapper.success(toArtifactPartsMetaResponse(meta));
        } catch (RpcException e) {
            return handleRpcError(e, "查询 artifact parts");
        } catch (Exception e) {
            return handleError(e, "查询 artifact parts");
        }
    }

    public ResponseEntity<byte[]> artifactPart(Authentication authentication,
                                               @PathVariable("runId") String runId,
                                               @PathVariable("artifactId") String artifactId,
                                               @PathVariable("partIndex") int partIndex,
                                               @RequestParam(value = "maxPartSize", required = false, defaultValue = "0") int maxPartSize) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return artifactPartError(401, "UNAUTHORIZED");
        }
        if (runId == null || runId.isBlank()) {
            return artifactPartError(400, "BAD_REQUEST");
        }
        try {
            AgentArtifactPartMessage part = resolveService().getArtifactPart(
                    GetAgentArtifactPartRequest.newBuilder()
                            .setUserId(userId)
                            .setArtifactId(artifactId)
                            .setPartIndex(partIndex)
                            .setMaxPartSize(maxPartSize)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            if (AgentStructuredRpc.failed(part.getSuccess(), part.getErrorCode())) {
                return artifactPartError(
                        AgentStructuredRpc.httpStatus(part.getErrorCode()),
                        part.getErrorCode());
            }
            byte[] content = part.getContent().toByteArray();
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentLength(content.length);
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
            headers.set("X-Artifact-Id", nvl(part.getArtifactId()));
            ArtifactDownloadHeaders.setFilenameHeader(headers, part.getFilename());
            headers.set("X-Artifact-Content-Type", nvl(part.getContentType()));
            headers.set("X-Artifact-Compression", nvl(part.getCompression()));
            headers.set("X-Artifact-Part-Index", String.valueOf(part.getPartIndex()));
            headers.set("X-Artifact-Part-Size", String.valueOf(part.getPartSize()));
            headers.set("X-Artifact-Total-Parts", String.valueOf(part.getTotalParts()));
            return ResponseEntity.ok().headers(headers).body(content);
        } catch (RpcException e) {
            log.error("查询 artifact part 失败: runId={}, artifactId={}, err={}", runId, artifactId, e.getMessage());
            return artifactPartError(502, "RPC_ERROR");
        } catch (Exception e) {
            log.error("查询 artifact part 失败: runId={}, artifactId={}", runId, artifactId, e);
            return artifactPartError(500, "ERROR");
        }
    }

    public ResponseEntity<byte[]> downloadArtifact(Authentication authentication,
                                                   @PathVariable("runId") String runId,
                                                   @PathVariable("artifactId") String artifactId) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseEntity.status(401).build();
        }
        if (runId == null || runId.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        try {
            DownloadAgentArtifactResponse resp = resolveService().downloadArtifact(
                    DownloadAgentArtifactRequest.newBuilder()
                            .setUserId(userId)
                            .setArtifactId(artifactId)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            if (AgentStructuredRpc.failed(resp.getSuccess(), resp.getErrorCode())) {
                return ResponseEntity.status(AgentStructuredRpc.httpStatus(resp.getErrorCode())).build();
            }
            HttpHeaders headers = new HttpHeaders();
            MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
            try {
                if (resp.getContentType() != null && !resp.getContentType().isBlank()) {
                    mediaType = MediaType.parseMediaType(resp.getContentType());
                }
            } catch (Exception ignore) {
                mediaType = MediaType.APPLICATION_OCTET_STREAM;
            }
            headers.setContentType(mediaType);
            headers.setContentLength(resp.getContent().size());
            ArtifactDownloadHeaders.setAttachment(headers, resp.getFilename());
            return ResponseEntity.ok().headers(headers).body(resp.getContent().toByteArray());
        } catch (RpcException e) {
            log.error("下载 artifact 失败: runId={}, artifactId={}, err={}", runId, artifactId, e.getMessage());
            return ResponseEntity.status(502).build();
        } catch (Exception e) {
            log.error("下载 artifact 失败: runId={}, artifactId={}", runId, artifactId, e);
            return ResponseEntity.status(500).build();
        }
    }

    @PostMapping(AGENT_RUNS + "/{runId}/feedback")
    public ResponseWrapper<String> feedback(Authentication authentication,
                                           @PathVariable("runId") String runId,
                                           @RequestBody(required = false) AgentFeedbackRequest request) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            int rating = request == null || request.rating() == null ? 0 : request.rating();
            String tagsJson = request == null ? "" : objectMapper.writeValueAsString(request.tags());
            String payloadJson = request == null ? "" : objectMapper.writeValueAsString(request.payload());
            resolveService().submitFeedback(
                    SubmitAgentFeedbackRequest.newBuilder()
                            .setUserId(userId)
                            .setId(runId)
                            .setRating(rating)
                            .setComment(nvl(request == null ? null : request.comment()))
                            .setTagsJson(tagsJson == null ? "" : tagsJson)
                            .setPayloadJson(payloadJson == null ? "" : payloadJson)
                            .build()
            );
            return ResponseWrapper.success("ok");
        } catch (RpcException e) {
            return handleRpcError(e, "提交 feedback");
        } catch (Exception e) {
            return handleError(e, "提交 feedback");
        }
    }

    @PostMapping(AGENT_RUNS + "/{runId}:export")
    public ResponseWrapper<AgentExportResponse> export(Authentication authentication,
                                                      @PathVariable("runId") String runId,
                                                      @RequestBody(required = false) AgentExportRequest request) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        String format = request == null || request.format() == null ? "" : request.format().trim();
        try {
            ExportAgentRunResponse resp = resolveService().exportRun(
                    ExportAgentRunRequest.newBuilder().setUserId(userId).setId(runId).setFormat(nvl(format)).build()
            );
            String auditError = recordAgentAudit(
                    caller.user(),
                    AdminOperationActions.EXPORT_DATA,
                    AdminOperationActions.TARGET_EXPORT,
                    resp.getExportId(),
                    AdminOperationActions.RESULT_SUCCESS);
            if (auditError != null) {
                return ResponseWrapper.systemError(auditError);
            }
            return ResponseWrapper.success(new AgentExportResponse(
                    resp.getExportId(),
                    resp.getStatus(),
                    emptyToNull(resp.getUrl()),
                    emptyToNull(resp.getMessage())
            ));
        } catch (RpcException e) {
            recordAgentAudit(caller.user(), AdminOperationActions.EXPORT_DATA,
                    AdminOperationActions.TARGET_EXPORT, runId, AdminOperationActions.RESULT_FAILED);
            return handleRpcError(e, "导出 agent run");
        } catch (Exception e) {
            recordAgentAudit(caller.user(), AdminOperationActions.EXPORT_DATA,
                    AdminOperationActions.TARGET_EXPORT, runId, AdminOperationActions.RESULT_FAILED);
            return handleError(e, "导出 agent run");
        }
    }

    /**
     * 发送追问消息。
     * <p>
     * 仅支持 COMPLETED 状态的 Run 进行追问。
     *
     * @param authentication 当前用户认证信息
     * @param runId          Run ID
     * @param request        发送消息请求
     * @return 发送结果
     */
    public ResponseWrapper<AgentMessageSendResponse> sendMessage(Authentication authentication,
                                                                 @PathVariable("runId") String runId,
                                                                 @RequestBody AgentMessageSendRequest request) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (request == null || request.content() == null || request.content().isBlank()) {
            return ResponseWrapper.paramError("content 不能为空");
        }

        // 架构调试参数只在创建运行的请求中有效：在权限判断之前检查 context_override，
        // 键存在即算出现（值即使为 null 也算），不论账号是否有调试权限一律以参数错误拒绝。
        if (request.contextOverride() != null && !request.contextOverride().isBlank()) {
            if (FormDebugParams.containsAnyKey(parseDebugOverrideQuietly(request.contextOverride()))) {
                return ResponseWrapper.paramError(FormDebugParams.FOLLOW_UP_REJECT_MESSAGE);
            }
        }

        Map<String, Object> topLevel = new LinkedHashMap<>();
        putIfPresent(topLevel, "debugMode", request.debugMode());
        putIfPresent(topLevel, "contextOverride", request.contextOverride());
        assertDebugParamsAllowed(caller.user(), topLevel, Map.of());

        // 处理 contextOverride：仅 admin + debugMode 可用
        String contextOverride = null;
        if (request.contextOverride() != null && !request.contextOverride().isBlank()) {
            boolean admin = caller.admin();
            boolean debugMode = Boolean.TRUE.equals(request.debugMode());
            if (admin && debugMode) {
                contextOverride = request.contextOverride();
            } else {
                log.warn("Non-admin or non-debug user attempted to use contextOverride, userId={}", userId);
            }
        }

        try {
            SendAgentMessageResponse resp = resolveService().sendMessage(
                    SendAgentMessageRequest.newBuilder()
                            .setUserId(userId)
                            .setRunId(runId)
                            .setContent(request.content())
                            .setContextOverride(nvl(contextOverride))
                            .setStream(Boolean.TRUE.equals(request.stream()))
                            .setDebugMode(Boolean.TRUE.equals(request.debugMode()))
                            .build()
            );
            if ("accepted".equalsIgnoreCase(resp.getStatus())) {
                // 追问已受理并重新启动运行：立即清掉该运行的上一轮结果缓存，避免 30 秒内读到旧回答。
                runResultCacheService.invalidateRunResult(userId, runId);
            }
            return ResponseWrapper.success(new AgentMessageSendResponse(
                    resp.getMessageId(),
                    resp.getSeq(),
                    resp.getStatus(),
                    emptyToNull(resp.getRunStatus()),
                    emptyToNull(resp.getRejectReason())
            ));
        } catch (AgentPermissionDeniedException e) {
            throw e;
        } catch (RpcException e) {
            return handleRpcError(e, "发送消息");
        } catch (Exception e) {
            return handleError(e, "发送消息");
        }
    }

    /**
     * 获取 Run 的消息历史。
     *
     * @param authentication   当前用户认证信息
     * @param runId            Run ID
     * @param limit            每页数量（默认 50，最大 200）
     * @param offset           分页偏移
     * @param includeInitial   是否包含初始问题（默认 true）
     * @return 消息历史列表
     */
    public ResponseWrapper<AgentMessageListResponse> listMessages(Authentication authentication,
                                                                  @PathVariable("runId") String runId,
                                                                  @RequestParam(value = "limit", required = false, defaultValue = "50") int limit,
                                                                  @RequestParam(value = "offset", required = false, defaultValue = "0") int offset,
                                                                  @RequestParam(value = "include_initial", required = false, defaultValue = "true") boolean includeInitial) {
        AgentAuthSupport.AgentAuthContext caller = authSupport.resolve(authentication);
        String userId = caller.userId();
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListAgentMessagesResponse resp = resolveService().listMessages(
                    ListAgentMessagesRequest.newBuilder()
                            .setUserId(userId)
                            .setRunId(runId)
                            .setLimit(Math.min(Math.max(1, limit), 200))
                            .setOffset(Math.max(0, offset))
                            .setIncludeInitial(includeInitial)
                            .setIsAdmin(caller.admin())
                            .build()
            );
            List<AgentMessageItemResponse> items = new ArrayList<>();
            for (var item : resp.getItemsList()) {
                items.add(new AgentMessageItemResponse(
                        item.getId(),
                        item.getSeq(),
                        item.getRole(),
                        item.getContent(),
                        item.getMsgType(),
                        emptyToNull(item.getMetaJson()),
                        emptyToNull(item.getCreatedAt())
                ));
            }
            return ResponseWrapper.success(new AgentMessageListResponse(
                    items,
                    resp.getTotal(),
                    resp.getHasMore()
            ));
        } catch (RpcException e) {
            return handleRpcError(e, "查询消息历史");
        } catch (Exception e) {
            return handleError(e, "查询消息历史");
        }
    }

    private int resolveLimit(Integer limit, Integer size, Integer max) {
        if (limit != null && limit > 0) {
            return limit;
        }
        if (max != null && max > 0) {
            return max;
        }
        if (size != null && size > 0) {
            return size;
        }
        return 20;
    }

    private int resolveOffset(Integer offset, Integer page, int limit) {
        if (offset != null && offset >= 0) {
            return offset;
        }
        if (page != null && page > 0 && limit > 0) {
            long candidate = (long) page * (long) limit;
            return candidate > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) candidate;
        }
        return 0;
    }

    private AgentRunResponse toRunResponse(AgentRunMessage run, boolean isAdmin) {
        return toRunResponse(run, isAdmin ? ObservabilityTier.ADMIN : ObservabilityTier.BASIC);
    }

    private AgentRunResponse toRunResponse(AgentRunMessage run, ObservabilityTier tier) {
        return new AgentRunResponse(
                run.getId(),
                run.getStatus(),
                run.getCurrentStep(),
                run.getMaxSteps(),
                parseOutboundJson(run.getPlanJson(),
                        AgentExternalObservabilityMapper.viewFor(tier, AgentExternalObservabilityMapper.View.PLAN),
                        tier),
                parseOutboundJson(run.getSnapshotJson(),
                        AgentExternalObservabilityMapper.viewFor(tier, AgentExternalObservabilityMapper.View.RUN_SNAPSHOT),
                        tier),
                emptyToNull(AgentExternalObservabilityMapper.safePreview(run.getLastError(), 10_000)),
                emptyToNull(run.getTtlExpiresAt()),
                emptyToNull(run.getStartedAt()),
                emptyToNull(run.getUpdatedAt()),
                emptyToNull(run.getCompletedAt()),
                emptyToNull(AgentExternalObservabilityMapper.parseToJson(
                        objectMapper,
                        run.getExt(),
                        AgentExternalObservabilityMapper.viewFor(tier, AgentExternalObservabilityMapper.View.STATUS),
                        tier)),
                streamUrl(run.getId())
        );
    }

    private String streamUrl(String runId) {
        if (runId == null || runId.isBlank()) {
            return null;
        }
        return AGENT_RUNS + "/" + runId + "/stream";
    }

    private AgentSnapshotPartsMetaResponse toSnapshotPartsMetaResponse(AgentSnapshotPartsMetaMessage meta) {
        return new AgentSnapshotPartsMetaResponse(
                meta.getRunId(),
                meta.getPartSize(),
                meta.getTotalParts(),
                meta.getUncompressedSize(),
                meta.getCompressedSize(),
                emptyToNull(meta.getCompression()),
                emptyToNull(meta.getChecksum())
        );
    }

    private AgentArtifactPartsMetaResponse toArtifactPartsMetaResponse(AgentArtifactPartsMetaMessage meta) {
        return new AgentArtifactPartsMetaResponse(
                meta.getArtifactId(),
                emptyToNull(meta.getFilename()),
                emptyToNull(meta.getContentType()),
                meta.getPartSize(),
                meta.getTotalParts(),
                meta.getUncompressedSize(),
                meta.getCompressedSize(),
                emptyToNull(meta.getCompression()),
                emptyToNull(meta.getChecksum())
        );
    }

    private List<AgentArtifactResponse> loadArtifactResponses(String userId,
                                                              String runId,
                                                              boolean isAdmin,
                                                              boolean skipLazyRegistration) {
        ListAgentArtifactsResponse resp = resolveService().listArtifacts(
                ListAgentArtifactsRequest.newBuilder()
                        .setUserId(userId)
                        .setId(runId)
                        .setIsAdmin(isAdmin)
                        .setSkipLazyRegistration(skipLazyRegistration)
                        .build()
        );
        List<AgentArtifactResponse> items = new ArrayList<>();
        for (var a : resp.getItemsList()) {
            String metaJson = AgentExternalObservabilityMapper.parseToJson(
                    objectMapper,
                    a.getMetaJson(),
                    isAdmin
                            ? AgentExternalObservabilityMapper.View.ADMIN
                            : AgentExternalObservabilityMapper.View.STRUCTURED);
            items.add(new AgentArtifactResponse(
                    a.getArtifactId(),
                    a.getType(),
                    a.getName(),
                    a.getContentType(),
                    a.getUrl(),
                    emptyToNull(metaJson),
                    emptyToNull(a.getCreatedAt()),
                    a.getExpiresAtMillis() <= 0 ? null : a.getExpiresAtMillis(),
                    a.hasSizeBytes() ? a.getSizeBytes() : null
            ));
        }
        return items;
    }

    @SuppressWarnings("unchecked")
    private Object attachArtifactsToObservability(Object observability,
                                                  String runId,
                                                  List<AgentArtifactResponse> artifacts) {
        Map<String, Object> result;
        if (observability instanceof Map<?, ?> map) {
            result = new LinkedHashMap<>((Map<String, Object>) map);
        } else {
            result = new LinkedHashMap<>();
            result.put("observability", observability);
        }
        List<Map<String, Object>> artifactMaps = new ArrayList<>();
        List<Map<String, Object>> datasetArtifactMaps = new ArrayList<>();
        for (AgentArtifactResponse artifact : artifacts) {
            Map<String, Object> item = toArtifactMap(runId, artifact);
            artifactMaps.add(item);
            if (artifact.type() != null && artifact.type().startsWith("dataset_")) {
                datasetArtifactMaps.add(item);
            }
        }
        result.put("artifacts", artifactMaps);
        result.put("dataset_artifacts", datasetArtifactMaps);
        return result;
    }

    private Map<String, Object> toArtifactMap(String runId, AgentArtifactResponse artifact) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("artifact_id", artifact.artifactId());
        item.put("type", artifact.type());
        item.put("name", artifact.name());
        item.put("content_type", artifact.contentType());
        item.put("download_url", artifact.url());
        item.put("parts_url", AGENT_RUNS + "/" + runId + "/artifacts/" + artifact.artifactId() + "/parts");
        item.put("created_at", artifact.createdAt());
        item.put("expires_at_millis", artifact.expiresAtMillis());
        if (artifact.sizeBytes() != null) {
            item.put("size_bytes", artifact.sizeBytes());
        }
        Object meta = parseOutboundJson(artifact.metaJson(), AgentExternalObservabilityMapper.View.ADMIN);
        item.put("meta", meta == null ? Map.of() : meta);
        return item;
    }

    private <T> ResponseEntity<ResponseWrapper<T>> toDeleteHttpEntity(ResponseWrapper<T> body) {
        if (body == null || body.getCode() == null) {
            return ResponseEntity.ok(body);
        }
        if (body.getCode() == ResponseCode.UNAUTHORIZED.getCode()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
        }
        if (body.getCode() == ResponseCode.DATA_NOT_FOUND.getCode()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
        }
        if (body.getCode() == ResponseCode.DATA_EXIST.getCode()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
        return ResponseEntity.ok(body);
    }

    private ResponseEntity<byte[]> snapshotPartError(int status, String code) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentLength(0);
        headers.set("X-Snapshot-Error", code);
        return ResponseEntity.status(status).headers(headers).body(new byte[0]);
    }

    private ResponseEntity<byte[]> artifactPartError(int status, String code) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentLength(0);
        headers.set("X-Artifact-Error", code);
        return ResponseEntity.status(status).headers(headers).body(new byte[0]);
    }

    private <T> ResponseWrapper<T> handleRpcError(RpcException e, String action) {
        log.error("{}失败: {}", action, e.getMessage());
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        if (msg.contains("run not found")) {
            return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "run 不存在");
        }
        if (msg.contains("run is running")) {
            return ResponseWrapper.error(ResponseCode.DATA_EXIST, "run 运行中，请先停止后删除");
        }
        if (msg.contains("run_delete_archive_unsettled")) {
            return ResponseWrapper.error(ResponseCode.DATA_EXIST, "工作区归档仍在收尾，请稍后再删除");
        }
        if (msg.contains("run_delete_unsettled")) {
            return ResponseWrapper.error(ResponseCode.DATA_EXIST,
                    extractChineseReason(e.getMessage(), "子代理或外部任务仍在收尾，请稍后再删除"));
        }
        if (msg.contains("run expired")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "run 已过期，不能断点续跑，请新建 run");
        }
        if (msg.contains("retired_scheduler_version") || msg.contains("历史版本运行不再支持")) {
            // 历史调度器版本的 Run 已经没有任何执行层接手；这是稳定的业务拒绝，不是服务故障。
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "历史版本运行不再支持该操作");
        }
        if (msg.contains("pause_anchor_disposition_failed")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "暂停未生效：该 run 的工具任务状态刚发生变化，请刷新后重试");
        }
        if (msg.contains("still in flight")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "run 等待的长工具还在运行中，等它结束后（几秒到几分钟）再恢复；想立即停下请用取消");
        }
        if (msg.contains("cleanup is still in progress")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "长工具已结束，结果收尾还在进行，请几秒后重试恢复");
        }
        if (msg.contains("resume_anchor_clear_failed")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "恢复未生效：该 run 状态刚发生变化，请刷新后重试");
        }
        if (msg.contains("snapshot_version_incompatible")) {
            return ResponseWrapper.error(
                    ResponseCode.BUSINESS_ERROR,
                    "断点版本不兼容，建议新建 run。详情: " + (e.getMessage() == null ? "" : e.getMessage())
            );
        }
        if (msg.contains("invalid status filter")) {
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "status 参数非法");
        }
        if (msg.contains("agent_source_invalid")
                || msg.contains("agentsourceinvalidexception")
                || msg.contains("来源不存在")
                || msg.contains("来源暂不可用")
                || msg.contains("来源列表不能为空")
                || msg.contains("没有可用的网页搜索来源")
                || msg.contains("没有可用的知识库检索来源")) {
            return ResponseWrapper.<T>builder()
                    .code(ResponseCode.PARAM_ERROR.getCode())
                    .errorCode(AgentSourceInvalidException.ERROR_CODE)
                    .message(extractSourceInvalidMessage(e.getMessage()))
                    .timestamp(System.currentTimeMillis())
                    .build();
        }
        if (msg.contains("agent_permission_denied")
                || msg.contains("agentpermissiondeniedexception")
                || msg.contains("无权使用调试")
                || msg.contains("当前角色无权使用")
                || msg.contains("尚未开放知识库检索")) {
            return ResponseWrapper.permissionDenied(
                    e.getMessage() == null || e.getMessage().isBlank()
                            ? "当前业务角色无权使用调试与阶段模型覆盖参数"
                            : e.getMessage(),
                    null);
        }
        ResponseWrapper<T> backtestError = mapBacktestError(e.getMessage());
        if (backtestError != null) {
            return backtestError;
        }
        ResponseWrapper<T> restoreError = mapWorkspaceRestoreError(e.getMessage());
        if (restoreError != null) {
            return restoreError;
        }
        return ResponseWrapper.error(ResponseCode.EXTERNAL_SERVICE_ERROR, action + "失败");
    }

    /**
     * 从 RPC 异常信息中提取中文说明作为来源校验失败提示；提取不到时返回默认文案。
     */
    private String extractSourceInvalidMessage(String rawMessage) {
        return extractChineseReason(rawMessage, "来源选择不合法");
    }

    private String extractChineseReason(String rawMessage, String fallback) {
        if (rawMessage == null || rawMessage.isBlank()) {
            return fallback;
        }
        String firstLine = rawMessage.split("\\r?\\n")[0];
        String candidate = firstLine.trim();
        int firstChinese = -1;
        for (int i = 0; i < candidate.length(); i++) {
            if (Character.UnicodeScript.of(candidate.charAt(i)) == Character.UnicodeScript.HAN) {
                firstChinese = i;
                break;
            }
        }
        if (firstChinese < 0) {
            return fallback;
        }
        String extracted = candidate.substring(firstChinese).trim();
        while (extracted.startsWith(":") || extracted.startsWith("：")) {
            extracted = extracted.substring(1).trim();
        }
        return extracted.isBlank() ? fallback : extracted;
    }

    private <T> ResponseWrapper<T> handleError(Exception e, String action) {
        if (e instanceof AgentPermissionDeniedException denied) {
            throw denied;
        }
        log.error("{}失败", action, e);
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        if (msg.contains("run not found")) {
            return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, "run 不存在");
        }
        if (msg.contains("run is running")) {
            return ResponseWrapper.error(ResponseCode.DATA_EXIST, "run 运行中，请先停止后删除");
        }
        if (msg.contains("run_delete_archive_unsettled")) {
            return ResponseWrapper.error(ResponseCode.DATA_EXIST, "工作区归档仍在收尾，请稍后再删除");
        }
        if (msg.contains("run_delete_unsettled")) {
            return ResponseWrapper.error(ResponseCode.DATA_EXIST,
                    extractChineseReason(e.getMessage(), "子代理或外部任务仍在收尾，请稍后再删除"));
        }
        if (msg.contains("run expired")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "run 已过期，不能断点续跑，请新建 run");
        }
        if (msg.contains("retired_scheduler_version") || msg.contains("历史版本运行不再支持")) {
            // 历史调度器版本的 Run 已经没有任何执行层接手；这是稳定的业务拒绝，不是服务故障。
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "历史版本运行不再支持该操作");
        }
        if (msg.contains("pause_anchor_disposition_failed")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "暂停未生效：该 run 的工具任务状态刚发生变化，请刷新后重试");
        }
        if (msg.contains("still in flight")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "run 等待的长工具还在运行中，等它结束后（几秒到几分钟）再恢复；想立即停下请用取消");
        }
        if (msg.contains("cleanup is still in progress")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "长工具已结束，结果收尾还在进行，请几秒后重试恢复");
        }
        if (msg.contains("resume_anchor_clear_failed")) {
            return ResponseWrapper.error(ResponseCode.BUSINESS_ERROR, "恢复未生效：该 run 状态刚发生变化，请刷新后重试");
        }
        if (msg.contains("snapshot_version_incompatible")) {
            return ResponseWrapper.error(
                    ResponseCode.BUSINESS_ERROR,
                    "断点版本不兼容，建议新建 run。详情: " + (e.getMessage() == null ? "" : e.getMessage())
            );
        }
        if (msg.contains("invalid status filter")) {
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "status 参数非法");
        }
        ResponseWrapper<T> backtestError = mapBacktestError(e.getMessage());
        if (backtestError != null) {
            return backtestError;
        }
        ResponseWrapper<T> restoreError = mapWorkspaceRestoreError(e.getMessage());
        if (restoreError != null) {
            return restoreError;
        }
        return ResponseWrapper.error(ResponseCode.SYSTEM_ERROR, action + "失败");
    }

    private <T> ResponseWrapper<T> mapBacktestError(String rawMessage) {
        String msg = rawMessage == null ? "" : rawMessage.toLowerCase();
        if (msg.contains("backtest_span_exceeds_ten_years")) {
            return ResponseWrapper.<T>builder()
                    .code(ResponseCode.PARAM_ERROR.getCode())
                    .errorCode(BacktestHttpStatusAdvice.SPAN_EXCEEDS_TEN_YEARS)
                    .message(extractChineseReason(rawMessage, "回测区间不能超过十年"))
                    .timestamp(System.currentTimeMillis())
                    .build();
        }
        if (msg.contains("backtest_invalid_dates")) {
            return ResponseWrapper.<T>builder()
                    .code(ResponseCode.PARAM_ERROR.getCode())
                    .errorCode(BacktestHttpStatusAdvice.INVALID_DATES)
                    .message(extractChineseReason(rawMessage, "回测必须提供开始日期和结束日期"))
                    .timestamp(System.currentTimeMillis())
                    .build();
        }
        if (msg.contains("backtest_invalid_commission_rate")) {
            return ResponseWrapper.<T>builder()
                    .code(ResponseCode.PARAM_ERROR.getCode())
                    .errorCode(BacktestHttpStatusAdvice.INVALID_COMMISSION_RATE)
                    .message(extractChineseReason(rawMessage, "佣金比例必须在 0 到 0.05 之间"))
                    .timestamp(System.currentTimeMillis())
                    .build();
        }
        if (msg.contains("portfolio_access_denied")) {
            return ResponseWrapper.<T>builder()
                    .code(ResponseCode.FORBIDDEN.getCode())
                    .errorCode(BacktestHttpStatusAdvice.PORTFOLIO_ACCESS_DENIED)
                    .message(extractChineseReason(rawMessage, "无权访问该组合"))
                    .timestamp(System.currentTimeMillis())
                    .build();
        }
        if (msg.contains("portfolio_downstream_unavailable")) {
            return ResponseWrapper.<T>builder()
                    .code(ResponseCode.EXTERNAL_SERVICE_ERROR.getCode())
                    .errorCode(BacktestHttpStatusAdvice.PORTFOLIO_DOWNSTREAM_UNAVAILABLE)
                    .message(extractChineseReason(rawMessage, "组合服务暂时不可用"))
                    .timestamp(System.currentTimeMillis())
                    .build();
        }
        return null;
    }

    private <T> ResponseWrapper<T> mapWorkspaceRestoreError(String rawMessage) {
        String msg = rawMessage == null ? "" : rawMessage.toLowerCase();
        if (msg.contains("禁止跨账号") || msg.contains("跨账号恢复")) {
            return ResponseWrapper.error(ResponseCode.FORBIDDEN, extractChineseReason(rawMessage, "禁止跨账号恢复工作区归档"));
        }
        if (msg.contains("找不到可恢复的工作区归档版本")) {
            return ResponseWrapper.error(ResponseCode.DATA_NOT_FOUND, extractChineseReason(rawMessage, "找不到可恢复的工作区归档版本"));
        }
        if (msg.contains("不是合法 uuid")
                || msg.contains("不属于指定的逻辑工作区")
                || msg.contains("当前不可恢复")) {
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, extractChineseReason(rawMessage, "工作区归档恢复参数不合法"));
        }
        return null;
    }

    private AgentRunResultMessage loadRunResult(String userId, String runId, boolean isAdmin) {
        return runResultCacheService.getRunResult(userId, runId, isAdmin);
    }

    private AgentRunCostResponse toCostResponse(AgentRunCostMessage cost) {
        return new AgentRunCostResponse(
                cost.getId(),
                cost.getHasTotalCost() ? cost.getTotalCost() : null,
                cost.getHasUpstreamInferenceCost() ? cost.getUpstreamInferenceCost() : null,
                cost.getHasCacheDiscount() ? cost.getCacheDiscount() : null,
                cost.getCostedCallCount(),
                cost.getTotalCallCount(),
                cost.getComplete(),
                emptyToNull(cost.getCurrency()),
                emptyToNull(cost.getSource()),
                emptyToNull(cost.getUpdatedAt()),
                cost.getPersisted(),
                cost.getCallsList().stream()
                        .map(call -> new AgentRunCostResponse.CallCost(
                                emptyToNull(call.getTraceId()),
                                emptyToNull(call.getGenerationId()),
                                emptyToNull(call.getPhase()),
                                emptyToNull(call.getTodoId()),
                                emptyToNull(call.getEndpoint()),
                                emptyToNull(call.getModel()),
                                call.getHasActualCost() ? call.getActualCost() : null,
                                call.getHasUpstreamInferenceCost() ? call.getUpstreamInferenceCost() : null,
                                call.getHasCacheDiscount() ? call.getCacheDiscount() : null,
                                call.getHasIsByok() ? call.getIsByok() : null,
                                call.getStartedAtMs() > 0 ? call.getStartedAtMs() : null,
                                call.getCompletedAtMs() > 0 ? call.getCompletedAtMs() : null,
                                emptyToNull(call.getSource())))
                        .toList()
        );
    }

    private AgentRunCreditsResponse toRunCreditsResponse(GetAgentRunCreditsResponse resp, ObservabilityTier tier) {
        ObservabilityTier effectiveTier = AgentExternalObservabilityMapper.tierOrDefault(tier);
        AgentRunCreditsResponse.SettlementSummary summary = null;
        if (resp.hasSummary()) {
            var s = resp.getSummary();
            if (effectiveTier.atLeast(ObservabilityTier.STANDARD)) {
                summary = new AgentRunCreditsResponse.SettlementSummary(
                        s.getImmediateCount(),
                        s.getDelayedCount(),
                        s.getPendingCount(),
                        s.getMissingCount(),
                        s.getTotalCallCount(),
                        emptyToNull(s.getCurrency()),
                        emptyToNull(s.getTotalCredits()),
                        emptyToNull(s.getLastSettlementAt())
                );
            } else {
                summary = new AgentRunCreditsResponse.SettlementSummary(
                        null,
                        null,
                        s.getPendingCount(),
                        null,
                        null,
                        null,
                        emptyToNull(s.getTotalCredits()),
                        null
                );
            }
        }
        List<AgentRunCreditsResponse.CallRecord> records = List.of();
        if (effectiveTier.atLeast(ObservabilityTier.STANDARD)) {
            boolean includeCost = effectiveTier.atLeast(ObservabilityTier.EXTENDED);
            boolean includeReason = effectiveTier.atLeast(ObservabilityTier.EXTENDED);
            records = resp.getRecordsList().stream()
                    .map(rec -> new AgentRunCreditsResponse.CallRecord(
                            emptyToNull(rec.getCallId()),
                            emptyToNull(rec.getPhase()),
                            emptyToNull(rec.getTodoId()),
                            emptyToNull(rec.getEndpoint()),
                            emptyToNull(rec.getModel()),
                            emptyToNull(rec.getCostSource()),
                            emptyToNull(rec.getCurrency()),
                            includeCost ? emptyToNull(rec.getCostAmount()) : null,
                            emptyToNull(rec.getCreditDelta()),
                            rec.getSettlementAttempt() > 0 ? rec.getSettlementAttempt() : null,
                            emptyToNull(rec.getSettlementStatus()),
                            includeReason ? emptyToNull(rec.getReason()) : null,
                            emptyToNull(rec.getCreatedAt())))
                    .toList();
        }
        return new AgentRunCreditsResponse(
                emptyToNull(resp.getRunId()),
                emptyToNull(resp.getOwnerUserId()),
                emptyToNull(resp.getTotalCredits()),
                emptyToNull(resp.getCurrency()),
                records,
                summary,
                emptyToNull(resp.getUpdatedAt())
        );
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }

    private Object parseOutboundJson(String json, AgentExternalObservabilityMapper.View view) {
        return AgentExternalObservabilityMapper.parse(objectMapper, json, view);
    }

    private Object parseOutboundJson(String json, AgentExternalObservabilityMapper.View view, ObservabilityTier tier) {
        return AgentExternalObservabilityMapper.parse(objectMapper, json, view, tier);
    }

    private void appendTraceTimelineItems(String userId,
                                          String runId,
                                          boolean isAdmin,
                                          List<TimelineResponse.TimelineItem> items,
                                          String minEventTime,
                                          String maxEventTime,
                                          int maxAdditionalItems,
                                          ObservabilityTier tier) {
        try {
            AgentRunResultMessage result = loadRunResult(userId, runId, isAdmin);
            timelineMergeService.mergeTraceItems(result.getObservabilityJson(), items,
                    minEventTime, maxEventTime, maxAdditionalItems, tier);
        } catch (Exception e) {
            log.debug("合并 timeline trace 失败: runId={}, error={}", runId, e.getMessage());
        }
    }

    /** 工具中文短名与单行摘要脱敏后限制在 256 个 UTF-16 编码单元内，不作为原始正文对外。 */
    private String safeDisplayField(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        if (text.isBlank()) {
            return null;
        }
        String scrubbed = CredentialRedactor.scrub(text);
        if (scrubbed == null || scrubbed.isBlank()) {
            return null;
        }
        String bounded = world.willfrog.agent.platform.display.DisplayTextTruncator.boundUtf16(
                scrubbed, world.willfrog.agent.platform.display.DisplayTextTruncator.SUMMARY_MAX_UTF16_UNITS);
        return emptyToNull(bounded);
    }

    private void applyTraceSpanTier(TraceSpanItem span, ObservabilityTier tier) {
        ObservabilityTier effectiveTier = AgentExternalObservabilityMapper.tierOrDefault(tier);
        if (!effectiveTier.atLeast(ObservabilityTier.STANDARD)) {
            span.setDurationMs(null);
            span.setModel(null);
            span.setInputTokens(null);
            span.setOutputTokens(null);
        }
        if (!effectiveTier.atLeast(ObservabilityTier.ADMIN)) {
            span.setHasInputMessages(null);
            span.setHasReasoning(null);
        }
    }

    private String strVal(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private String safeTimelineString(Object value, int maxChars) {
        String safe = AgentExternalObservabilityMapper.safePreview(value, maxChars);
        return safe == null ? "" : safe;
    }

    private String timelineTitle(String eventType, Object payload) {
        String type = nvl(eventType);
        if (payload instanceof Map<?, ?> map) {
            Object todo = map.get("todo_id");
            Object tool = map.get("tool");
            Object summary = map.get("summary");
            if (todo != null && !String.valueOf(todo).isBlank()) {
                return type + " " + todo;
            }
            if (tool != null && !String.valueOf(tool).isBlank()) {
                return type + " " + tool;
            }
            if (summary != null && !String.valueOf(summary).isBlank()) {
                return truncate(type + " " + summary, 120);
            }
        }
        return type;
    }

    private long longVal(Object value) {
        if (value instanceof Number n) return n.longValue();
        return 0L;
    }

    private Long nullableLong(Object value) {
        if (value instanceof Number n) return n.longValue();
        return null;
    }

    private boolean boolVal(Object value) {
        if (value instanceof Boolean b) return b;
        return false;
    }

    private String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) return value;
        return value.substring(0, maxLen) + "...";
    }

    private JsonNode parseDebugOverrideQuietly(String contextOverride) {
        try {
            return objectMapper.readTree(contextOverride);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void assertDebugParamsAllowed(User user, Map<String, Object> topLevel, Map<String, Object> context) {
        UserCapabilities capabilities = userCapabilityResolver.resolve(user);
        List<String> denied = DebugParamInspector.deniedFields(capabilities, topLevel, context);
        if (!denied.isEmpty()) {
            throw new AgentPermissionDeniedException(
                    "当前业务角色无权使用调试与阶段模型覆盖参数",
                    denied,
                    capabilities.roleKey());
        }
    }

    /**
     * 拉取指定渠道大类的实时渠道目录。远程调用失败时记录日志并返回空目录，
     * 由来源选择校验器按 fail-closed（出问题就拒绝继续）规则处理开启来源的请求。
     */
    private List<DynamicChannelDescriptor> loadChannelCatalog(String channelFamily) {
        ExternalInfoDubboService service = externalInfoDubboService;
        if (service == null) {
            log.warn("外部资讯渠道目录服务未注入，来源校验按空目录处理: family={}", channelFamily);
            return List.of();
        }
        try {
            ListExternalChannelsResponse response = service.listExternalChannels(
                    ListExternalChannelsRequest.newBuilder()
                            .setChannelFamily(channelFamily)
                            .build());
            if (response == null) {
                log.warn("外部资讯渠道目录返回为空，来源校验按空目录处理: family={}", channelFamily);
                return List.of();
            }
            return SourceSelectionValidator.fromProtoDescriptors(response.getChannelsList());
        } catch (RpcException e) {
            log.error("查询外部资讯渠道目录失败，来源校验按空目录处理: family={}, error={}",
                    channelFamily, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.error("查询外部资讯渠道目录失败，来源校验按空目录处理: family={}", channelFamily, e);
            return List.of();
        }
    }

    /** 从顶层创建配置读取来源选择；未出现的开关按关闭处理。 */
    private static SourceSelectionValidator.RawSelection rawSelectionFromConfig(AgentRunCreateConfig config) {
        boolean webSearchEnabled = config.webSearch() != null
                && Boolean.TRUE.equals(config.webSearch().enabled());
        List<String> webSearchSources = config.webSearch() == null ? null : config.webSearch().sources();
        boolean smartRetrievalEnabled = config.smartRetrieval() != null
                && Boolean.TRUE.equals(config.smartRetrieval().enabled());
        List<String> smartRetrievalSources = config.smartRetrieval() == null
                ? null
                : config.smartRetrieval().sources();
        return new SourceSelectionValidator.RawSelection(
                webSearchEnabled, webSearchSources, smartRetrievalEnabled, smartRetrievalSources);
    }

    /**
     * 顶层 config 为空时，从 context.config 解析来源选择用于第一层校验。
     * 兼容 camelCase 与 snake_case 分区名；类型不符合预期时按未开启处理，避免类型转换异常。
     */
    private static SourceSelectionValidator.RawSelection rawSelectionFromContext(Map<String, Object> context) {
        Object configRaw = context == null ? null : context.get("config");
        if (!(configRaw instanceof Map<?, ?> configMap)) {
            return new SourceSelectionValidator.RawSelection(false, null, false, null);
        }
        Map<?, ?> webSearch = firstContextSection(configMap, "webSearch", "web_search");
        Map<?, ?> smartRetrieval = firstContextSection(configMap, "smartRetrieval", "smart_retrieval");
        return new SourceSelectionValidator.RawSelection(
                readContextEnabled(webSearch),
                readContextSources(webSearch),
                readContextEnabled(smartRetrieval),
                readContextSources(smartRetrieval));
    }

    private static Map<?, ?> firstContextSection(Map<?, ?> config, String camelKey, String snakeKey) {
        Object camel = config.get(camelKey);
        if (camel instanceof Map<?, ?> camelMap) {
            return camelMap;
        }
        Object snake = config.get(snakeKey);
        if (snake instanceof Map<?, ?> snakeMap) {
            return snakeMap;
        }
        return null;
    }

    private static boolean readContextEnabled(Map<?, ?> section) {
        if (section == null) {
            return false;
        }
        Object enabled = section.get("enabled");
        if (enabled instanceof Boolean boolValue) {
            return boolValue;
        }
        if (enabled instanceof String text) {
            return Boolean.parseBoolean(text.trim());
        }
        return false;
    }

    /** 缺失或 null 返回 null（走自动补齐）；显式空数组返回空列表（由校验器拒绝）。 */
    private static List<String> readContextSources(Map<?, ?> section) {
        if (section == null || !section.containsKey("sources")) {
            return null;
        }
        Object raw = section.get("sources");
        if (raw == null) {
            return null;
        }
        List<String> result = new ArrayList<>();
        if (raw instanceof List<?> values) {
            for (Object value : values) {
                if (value == null) {
                    continue;
                }
                result.add(contextScalarText(value));
            }
            return result;
        }
        result.add(contextScalarText(raw));
        return result;
    }

    private static String contextScalarText(Object value) {
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Boolean || value instanceof Number) {
            return String.valueOf(value);
        }
        return "";
    }

    /**
     * 把校验器规范化后的来源写回创建任务的配置对象：保持模型与代码解释器配置不变，
     * 原请求未出现的开关保持为 null（视为关闭）。
     */
    private AgentRunCreateConfig normalizeSourceSelection(
            AgentRunCreateConfig original,
            SourceSelectionValidator.NormalizedSelection normalized) {
        if (original == null) {
            return null;
        }
        AgentRunCreateConfig.WebSearch webSearch = original.webSearch() == null
                ? null
                : new AgentRunCreateConfig.WebSearch(
                        normalized.webSearchEnabled(),
                        normalized.webSearchSources() == null ? List.of() : normalized.webSearchSources());
        AgentRunCreateConfig.SmartRetrieval smartRetrieval = original.smartRetrieval() == null
                ? null
                : new AgentRunCreateConfig.SmartRetrieval(
                        normalized.smartRetrievalEnabled(),
                        normalized.smartRetrievalSources() == null ? List.of() : normalized.smartRetrievalSources());
        return new AgentRunCreateConfig(
                original.model(),
                webSearch,
                original.codeInterpreter(),
                smartRetrieval);
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private boolean toBoolean(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean boolValue) {
            return boolValue;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private ParsedModelSelection parseModelSelection(String compositeModelId) {
        String normalized = nvl(compositeModelId).trim();
        if (normalized.isBlank()) {
            return new ParsedModelSelection("", "");
        }
        int idx = normalized.lastIndexOf('@');
        if (idx <= 0 || idx >= normalized.length() - 1) {
            return new ParsedModelSelection(normalized, "");
        }
        String modelName = normalized.substring(0, idx).trim();
        String endpointName = normalized.substring(idx + 1).trim();
        return new ParsedModelSelection(modelName, endpointName);
    }

    private record ParsedModelSelection(String modelName, String endpointName) {
    }

    private String emptyToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }

    /**
     * 编排侧调用结束后写人工操作审计。业务已成功但插入失败时返回给调用方的提示文案；
     * 其他结果的写入失败只记日志，不改变已经返回的业务错误。
     */
    private String recordAgentAudit(User user, String action, String targetType, String targetId, String result) {
        if (adminOperationAuditService == null) {
            return null;
        }
        try {
            adminOperationAuditService.recordAgentAction(user, action, targetType, targetId, result, Map.of());
            return null;
        } catch (Exception e) {
            log.error("写入人工操作审计失败 action={} targetId={} result={}", action, targetId, result, e);
            if (AdminOperationActions.RESULT_SUCCESS.equals(result)) {
                return AdminOperationAuditService.AUDIT_WRITE_FAILED_AFTER_SUCCESS;
            }
            return null;
        }
    }
}

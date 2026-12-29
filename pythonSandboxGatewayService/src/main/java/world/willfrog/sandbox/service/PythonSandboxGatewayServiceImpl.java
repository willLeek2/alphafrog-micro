package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.Message;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.rpc.RpcContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import world.willfrog.agent.platform.debug.DebugObservabilityJsonlAppender;
import world.willfrog.agent.platform.debug.DebugObservabilityRpcKeys;
import world.willfrog.alphafrogmicro.sandbox.idl.*;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@DubboService
@Slf4j
public class PythonSandboxGatewayServiceImpl extends DubboPythonSandboxServiceTriple.PythonSandboxServiceImplBase {

    // 260809-26Q3-stage1-w3 D13: RestTemplate beans with explicit timeouts.
    // 三个客户端，每个都绑定共享的池化连接管理器：
    // Long-path serves createTask + getTaskResult (downstream may run max task duration).
    // Short-query serves getTaskStatus, getTaskByOperationId, cancelTask, sealWorkspace,
    // queryWorkspace and listWorkspaceExpiryCandidates.
    // Workspace serves acquireWorkspace + deleteWorkspace（不再占用长客户端的
    // 35 分钟连接）。
    // Every call site MUST bind the correct bean via @Qualifier proof.
    private final RestTemplate longHttpClient;
    private final RestTemplate shortHttpClient;
    private final RestTemplate workspaceHttpClient;
    private final RestTemplate archiveHttpClient;
    private final ObjectMapper objectMapper;

    @Value("${sandbox.service.url}")
    private String sandboxUrl;

    // 260809-26Q3-stage1-w3 D13 MUST-FIX 3 (Cindy 91490076 #3 + 6a6e6158): platform max
    // task timeout. Gateway rejects createTask requests whose effective timeout exceeds
    // this value as local INVALID_ARGUMENT. MUST stay lock-step with Python-side
    // max_task_timeout_seconds (ccqwen 5c543fea).
    // Initializer mirrors @Value default so unit tests (which bypass Spring's @Value
    // resolution via ReflectionTestUtils) start from a valid 30min/5min floor; Spring
    // overwrites this when the context loads the resolved externalized value.
    @Value("${sandbox.service.max-task-timeout-millis:1800000}")
    private long maxTaskTimeoutMillis = 1800000L;

    @Value("${sandbox.service.queue-prepare-margin-millis:300000}")
    private long queuePrepareMarginMillis = 300000L;

    /**
     * D14 (Q-14)：生产创建必须带非空操作号（幂等键）。默认 false = 出问题就关死。
     * 只对显式标注的非生产夹具打开（无幂等、无崩溃恢复）。带操作号的创建还要求
     * requestFingerprint 匹配严格格式（sha256: + 64 位小写十六进制）；规范字段
     * 的绑定与比对核验只保留在 Python 沙箱的存储包里。
     */
    @Value("${sandbox.gateway.allow-create-without-operation-id:false}")
    private boolean allowCreateWithoutOperationId = false;

    /**
     * 创建请求里五个始终输出的键：即使为空数组或空字符串也要出现在线上 JSON 里。
     * 其中 code 是沙箱侧必填字段；paths_dataset_csv 与 path_manifest_csv 需要把
     * 空串传给沙箱，dataset_ids 与 libraries 一并保持与既有创建协议形态一致。
     * 其余可选键在未设置时由共享编解码器整键省略。
     */
    private static final Set<String> CREATE_ALWAYS_EMIT_KEYS =
            Set.of("datasetIds", "code", "libraries", "pathsDatasetCsv", "pathManifestCsv");

    public PythonSandboxGatewayServiceImpl(
            @Qualifier("sandboxLongHttpClient") RestTemplate longHttpClient,
            @Qualifier("sandboxShortHttpClient") RestTemplate shortHttpClient,
            @Qualifier("sandboxWorkspaceHttpClient") RestTemplate workspaceHttpClient,
            ObjectMapper objectMapper
    ) {
        this(longHttpClient, shortHttpClient, workspaceHttpClient, workspaceHttpClient, objectMapper);
    }

    @Autowired
    public PythonSandboxGatewayServiceImpl(
            @Qualifier("sandboxLongHttpClient") RestTemplate longHttpClient,
            @Qualifier("sandboxShortHttpClient") RestTemplate shortHttpClient,
            @Qualifier("sandboxWorkspaceHttpClient") RestTemplate workspaceHttpClient,
            @Qualifier("sandboxArchiveHttpClient") RestTemplate archiveHttpClient,
            ObjectMapper objectMapper
    ) {
        this.longHttpClient = longHttpClient;
        this.shortHttpClient = shortHttpClient;
        this.workspaceHttpClient = workspaceHttpClient;
        this.archiveHttpClient = archiveHttpClient;
        this.objectMapper = objectMapper;
    }

    @Override
    public ExecuteResponse createTask(ExecuteRequest request) {
        long startMs = System.currentTimeMillis();
        // 260809-26Q3-stage1-w3 D13 MUST-FIX 3 + round-2 #2（Cindy 91490076 #3 +
        // 6a6e6158 + 1b29792d #2 + codex 3d78edba/aa8987d1）：本地超时校验必须发生在
        // 任何下游 HTTP 之前。超时只看 timeoutSeconds（毫秒字段
        // 已整体从协议删除）。两条拒绝分支都是本地 INVALID_ARGUMENT，不带
        // downstream_http_status：
        //   - computeEffectiveTimeoutMillis 返回 -1：timeoutSeconds 是 NaN/无穷/负数
        //     （既不能被静默当成"未设置"，也不能被静默丢弃）
        //   - 有效毫秒 > max：任务超时超过平台上限
        // 队列预留余量（margin）不在这里叠加——业务任务上限只与 max 比较
        // （Cindy 6a6e6158：阈值是 `effective > max`，不是 `> max + margin`）。
        long effectiveTimeoutMillis = computeEffectiveTimeoutMillis(request);
        if (effectiveTimeoutMillis < 0) {
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT)
                    .build();
            String text = "createTask rejected: timeoutSeconds is NaN/Infinity/negative"
                    + " (seconds=" + request.getTimeoutSeconds() + ")";
            log.warn("sandbox.createTask.localRejectTimeoutInvalid: taskId=*, seconds={}, totalDurationMs={}",
                    request.getTimeoutSeconds(),
                    System.currentTimeMillis() - startMs);
            return ExecuteResponse.newBuilder()
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        }
        if (effectiveTimeoutMillis > maxTaskTimeoutMillis) {
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT)
                    .build();
            String text = "createTask rejected: effective timeout " + effectiveTimeoutMillis
                    + "ms exceeds platform max " + maxTaskTimeoutMillis + "ms";
            log.warn("sandbox.createTask.localRejectTimeoutOverMax: taskId=*, effectiveMs={}, maxMs={}, totalDurationMs={}",
                    effectiveTimeoutMillis, maxTaskTimeoutMillis, System.currentTimeMillis() - startMs);
            return ExecuteResponse.newBuilder()
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        }
        // 260605-2 §3: gateway-side observability — log entry + RestTemplate duration.
        // We log code length (not content) and counts to keep INFO lines bounded and avoid PII/code leakage.
        int codeLen = request.getCode() == null ? 0 : request.getCode().length();
        // 260623-harness-optimization-02: pathsDatasetCsv / pathManifestCsv 由 Java 端 AgentRunDatasetRegistry
        // 生成（含 /__AF_INPUT__/ placeholder + NONE marker），透传到 sandbox runner 做 placeholder 替换 + NONE 物化。
        int pathsCsvLen = request.getPathsDatasetCsv() == null ? 0 : request.getPathsDatasetCsv().length();
        int manifestCsvLen = request.getPathManifestCsv() == null ? 0 : request.getPathManifestCsv().length();
        log.info("sandbox.createTask: datasetIds={}, timeoutSeconds={}, "
                        + "librariesCount={}, codeLen={}, pathsCsvLen={}, manifestCsvLen={}",
                request.getDatasetIdsList(),
                request.getTimeoutSeconds(),
                request.getLibrariesCount(), codeLen, pathsCsvLen, manifestCsvLen);
        try {
            // 下发请求体直接由规范化后的 ExecuteRequest proto 消息经共享编解码器
            // 序列化：字段清单的唯一真实来源是 pythonSandbox.proto，网关不再手写
            // 镜像类与逐字段搬运代码。
            ExecuteRequest.Builder outbound = ExecuteRequest.newBuilder()
                    .addAllDatasetIds(request.getDatasetIdsList())
                    .setCode(request.getCode())
                    .addAllLibraries(request.getLibrariesList());
            if (request.getTimeoutSeconds() > 0) {
                outbound.setTimeoutSeconds(request.getTimeoutSeconds());
            }
            // CSV 透传：可能为空字符串（agent run 没有 manifest 时 pathManifestCsv 为空），
            // Python 端必须能区分 "未传" 和 "传了空字符串"，所以这里始终写入 proto 字段
            // （缺省值 "" 即可），并由恒在键清单保证空串也出现在线上 JSON 里。
            outbound.setPathsDatasetCsv(request.getPathsDatasetCsv());
            outbound.setPathManifestCsv(request.getPathManifestCsv());
            /*
             * 幂等键 = 操作号（operationId，trim 后非空才算带键）；requestFingerprint
             * （请求指纹，"sha256:" + 64 位小写十六进制）是幂等键的内容校验分量，
             * 两者同有同无。
             *
             * 请求精简时删除了对"规范字段"的全部本地校验（资源档位名、
             * 容量单位数、内存上限、毫秒超时、规范版本、运行环境版本、五个 sha256 摘要
             * ——这些字段已整体从协议里删除）。这些输入的核验只在 Python 沙箱的存储包里
             * 保留一层：按操作号取出已存指纹并比对。网关对带键创建只做一件事：
             * 指纹必须匹配严格格式（isValidRequestFingerprint），否则本地拒绝、不发 HTTP；
             * 网关不发明默认值、也不重算指纹。
             *
             * D14 (Q-14)：不带操作号的创建在生产被本地拒绝；只有显式打开
             * sandbox.gateway.allow-create-without-operation-id 的非生产夹具才放行
             * （无幂等、无崩溃恢复）。放行时也绝不替调用方造键。
             *
             * proto3 标量没有 presence（缺省值与"没设置"不可区分），所以
             * memory_limit_bytes 只在大于 0 时下发——发 0 会被沙箱按"必须大于 0"拒绝，
             * 缺键时沙箱按自己的档位默认值补；资源档位名只在非空白时下发。
             */
            String operationId = request.getOperationId() == null
                    ? ""
                    : request.getOperationId().trim();
            boolean keyedCreate = !operationId.isEmpty();
            if (!keyedCreate && !allowCreateWithoutOperationId) {
                SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT)
                        .build();
                // Stable caller-facing text: no config-key inventory.
                String text = "createTask rejected: operationId is required "
                        + "(D14 production refuse create without idempotency key; "
                        + "resourceClass-only transitional clients are non-production only)";
                log.warn("sandbox.createTask.localRejectMissingOperationId: resourceClass={}, "
                                + "totalDurationMs={}, nonProductionSwitch=sandbox.gateway."
                                + "allow-create-without-operation-id",
                        request.getResourceClass(),
                        System.currentTimeMillis() - startMs);
                return ExecuteResponse.newBuilder()
                        .setError(text)
                        .setErrorDetail(detail)
                        .build();
            }
            if (!keyedCreate) {
                log.warn("sandbox.createTask.allowWithoutOperationId: "
                        + "allow-create-without-operation-id=true "
                        + "(NON-PRODUCTION: no idempotent recovery; must also enable "
                        + "the companion Python switch AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID)");
            }
            if (keyedCreate) {
                // 幂等键指纹的格式门：创建路径与取消路径共用同一条严格正则。
                String fingerprint = request.getRequestFingerprint() == null
                        ? ""
                        : request.getRequestFingerprint().trim();
                if (!isValidRequestFingerprint(fingerprint)) {
                    SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT)
                            .build();
                    String text = "createTask rejected: keyed create requires requestFingerprint "
                            + "in sha256:<64 lowercase hex> form";
                    log.warn("sandbox.createTask.localRejectInvalidRequestFingerprint: "
                                    + "operationId={}, totalDurationMs={}",
                            operationId, System.currentTimeMillis() - startMs);
                    return ExecuteResponse.newBuilder()
                            .setError(text)
                            .setErrorDetail(detail)
                            .build();
                }
                outbound.setOperationId(operationId);
                outbound.setRequestFingerprint(fingerprint);
            }
            if (request.getResourceClass() != null && !request.getResourceClass().isBlank()) {
                // 档位名透传（带键/无键创建口径一致）；档位名与内存上限的合法性由沙箱核验。
                outbound.setResourceClass(request.getResourceClass());
            }
            if (request.getMemoryLimitBytes() > 0) {
                outbound.setMemoryLimitBytes(request.getMemoryLimitBytes());
            }
            // Persistent-workspace identity group: all three fields or none.
            // A partial group is a caller defect — rejected locally with
            // INVALID_ARGUMENT before any HTTP round trip (the sandbox
            // enforces the same rule; failing earlier keeps the request
            // from consuming downstream capacity). proto3 scalars have no
            // presence, so blank-ness is the unset proxy.
            String runId = request.getRunId() == null ? "" : request.getRunId().trim();
            String workspaceId = request.getWorkspaceId() == null ? "" : request.getWorkspaceId().trim();
            String workspaceGeneration =
                    request.getWorkspaceGeneration() == null ? "" : request.getWorkspaceGeneration().trim();
            boolean anyIdentity = !runId.isEmpty() || !workspaceId.isEmpty() || !workspaceGeneration.isEmpty();
            boolean allIdentity = !runId.isEmpty() && !workspaceId.isEmpty() && !workspaceGeneration.isEmpty();
            if (anyIdentity && !allIdentity) {
                SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT)
                        .build();
                String text = "createTask rejected: runId, workspaceId and workspaceGeneration"
                        + " must be provided together or all absent";
                log.warn("sandbox.createTask.localRejectPartialWorkspaceIdentity: totalDurationMs={}",
                        System.currentTimeMillis() - startMs);
                return ExecuteResponse.newBuilder()
                        .setError(text)
                        .setErrorDetail(detail)
                        .build();
            }
            if (allIdentity) {
                outbound.setRunId(runId);
                outbound.setWorkspaceId(workspaceId);
                outbound.setWorkspaceGeneration(workspaceGeneration);
            }
            // 014-new-03: 任务产物收割标志只在 true 时下发（proto3 布尔无 presence，
            // 缺省 false 不写键，旧 Python 端行为不变）；单文件上限随开关一起传，
            // 上限 <=0 视为未携带，由 Python 侧配置兜底。
            if (request.getCollectArtifacts()) {
                outbound.setCollectArtifacts(true);
                if (request.getCollectArtifactMaxBytes() > 0) {
                    outbound.setCollectArtifactMaxBytes(request.getCollectArtifactMaxBytes());
                }
            }

            String endpoint = sandboxUrl + "/tasks";
            long httpStart = System.currentTimeMillis();
            ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(outbound.build(), objectMapper,
                    CREATE_ALWAYS_EMIT_KEYS);
            ResponseEntity<JsonNode> response = longHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int downstreamStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - httpStart;
            log.info("sandbox.http: endpoint=POST {}, httpStatus={}, durationMs={}",
                    endpoint, downstreamStatus, durationMs);
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 5 (Cindy 91490076 #5): final telemetry
            // AFTER body shape classification, not before.

            JsonNode payload = response.getBody();
            if (payload != null && payload.isObject()) {
                String taskIdRaw = SandboxProtoJsonCodec.textField(payload, "task_id");
                String statusRaw = SandboxProtoJsonCodec.textField(payload, "status");
                log.info("sandbox.createTask.result: taskId={}, status={}, totalDurationMs={}",
                        taskIdRaw, statusRaw, System.currentTimeMillis() - startMs);
                String workspaceResultRaw = SandboxProtoJsonCodec.textField(payload, "workspace_result");
                boolean hasWorkspaceResultRaw = workspaceResultRaw != null
                        && !workspaceResultRaw.isBlank();
                WorkspaceResult workspaceResult = parseWorkspaceResult(workspaceResultRaw);
                boolean hasTaskId = taskIdRaw != null && !taskIdRaw.isBlank();
                // Exactly ONE business form is legal on a 200 body: either a
                // task reference (taskId present, verdict absent) or a pure
                // workspace refusal (verdict present, taskId absent). An
                // unknown verdict value, both forms at once, or neither form
                // is a corrupted downstream protocol and must fail closed —
                // never read as success and never surfaced as "task created
                // AND refused".
                String malformedReason = null;
                if (hasWorkspaceResultRaw && workspaceResult == null) {
                    malformedReason = "unknown workspaceResult value: " + workspaceResultRaw;
                } else if (hasTaskId && workspaceResult != null) {
                    malformedReason = "both a task reference and a workspace refusal present";
                } else if (!hasTaskId && !hasWorkspaceResultRaw) {
                    malformedReason = "no task reference and no workspace verdict";
                }
                if (malformedReason != null) {
                    log.warn("sandbox.createTask.malformedResponse: reason={}, taskId={}, httpStatus={}",
                            malformedReason, taskIdRaw, downstreamStatus);
                    SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .setDownstreamHttpStatus(downstreamStatus)
                            .build();
                    emitSandboxHttp("POST", endpoint, downstreamStatus, durationMs, "ERROR",
                            "CREATE_TASK_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                    return ExecuteResponse.newBuilder()
                            .setError("Malformed create response from sandbox (" + malformedReason + ")")
                            .setErrorDetail(detail)
                            .build();
                }
                ExecuteResponse.Builder builder = ExecuteResponse.newBuilder()
                        .setTaskId(taskIdRaw == null ? "" : taskIdRaw)
                        .setStatus(statusRaw == null ? "" : statusRaw);
                Boolean existing = SandboxProtoJsonCodec.booleanField(payload, "existing");
                if (existing != null) {
                    builder.setExisting(existing);
                }
                String fingerprintRaw = SandboxProtoJsonCodec.textField(payload, "request_fingerprint");
                if (fingerprintRaw != null) {
                    builder.setRequestFingerprint(fingerprintRaw);
                }
                if (workspaceResult != null) {
                    builder.setWorkspaceResult(workspaceResult);
                }
                emitSandboxHttp("POST", endpoint, downstreamStatus, durationMs, "OK", null);
                return builder.build();
            } else {
                log.warn("sandbox.createTask.emptyBody: totalDurationMs={}, httpStatus={}",
                        System.currentTimeMillis() - startMs, downstreamStatus);
                // Empty body received from downstream (HTTP success but no payload).
                // D13 §4.2 + Cindy 91490076 #4: not a categorizable downstream rejection —
                // UNSPECIFIED with the ACTUAL downstream status (could be 200/201/202/204).
                // Parent `error` non-blank per D13 red line 4/5.
                SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                        .setDownstreamHttpStatus(downstreamStatus)
                        .build();
                emitSandboxHttp("POST", endpoint, downstreamStatus, durationMs, "ERROR",
                        "CREATE_TASK_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                return ExecuteResponse.newBuilder()
                        .setError("Empty response from sandbox")
                        .setErrorDetail(detail)
                        .build();
            }
        } catch (HttpClientErrorException.Conflict e) {
            return buildCreateTaskHttpFailureResponse(e, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT,
                    "sandbox.createTask.conflict", startMs);
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return buildCreateTaskHttpFailureResponse(e, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    "sandbox.createTask.invalidArgument", startMs);
        } catch (HttpClientErrorException.TooManyRequests e) {
            return buildCreateTaskHttpFailureResponse(e, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                    "sandbox.createTask.overloaded", startMs);
        } catch (HttpClientErrorException e) {
            // 401/403/other 4xx not explicitly mapped above: do NOT default to INVALID_ARGUMENT
            // per Cindy 4b89c2d6 #4 (avoid over-categorizing auth/permission errors). Fall back
            // to UNSPECIFIED with actual downstream status preserved.
            return buildCreateTaskHttpFailureResponse(e, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                    "sandbox.createTask.httpClientError", startMs);
        } catch (HttpServerErrorException e) {
            // 5xx received from downstream (proxy returned response body). Includes 504 — note
            // 504 is DOWNSTREAM_FAILURE not GATEWAY_TIMEOUT per Cindy 4b89c2d6 #4 (downstream
            // did respond). 503 specifically maps to OVERLOADED_OR_UNAVAILABLE.
            SandboxHttpErrorCategory category = e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE;
            return buildCreateTaskHttpFailureResponse(e, category, "sandbox.createTask.serverError", startMs);
        } catch (ResourceAccessException e) {
            // Transport-layer failure: timeout vs DNS/conn-refused/TLS/IO split per Cindy 313d871e #3.
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            String text = nonBlankOr(e, "createTask transport failure");
            log.warn("sandbox.createTask.transportFailure: totalDurationMs={}, category={}, error={}",
                    System.currentTimeMillis() - startMs,
                    detail.getCategory().getNumber(), text, e);
            emitSandboxHttp("POST", sandboxUrl + "/tasks", -1,
                    System.currentTimeMillis() - startMs, "ERROR", "CREATE_TASK_" + detail.getCategory());
            return ExecuteResponse.newBuilder()
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        } catch (Exception e) {
            log.error("sandbox.createTask.failed: totalDurationMs={}, error={}",
                    System.currentTimeMillis() - startMs, e.getMessage(), e);
            emitSandboxHttp("POST", sandboxUrl + "/tasks", -1,
                    System.currentTimeMillis() - startMs, "ERROR", "CREATE_TASK_FAILED");
            // Uncategorized exception (e.g., serialization bug). No downstream HTTP response
            // observed — downstream_http_status stays absent.
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                    .build();
            String text = nonBlankOr(e, "createTask failed");
            return ExecuteResponse.newBuilder()
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        }
    }

    /**
     * 260809-26Q3-stage1-w3 D13: helper for createTask downstream-HTTP-reject branches.
     * Writes both legacy `error` text (non-blank per D13 red line 4) and typed `error_detail`
     * (category + actual downstream status). The legacy text MUST stay non-blank so old
     * consumers reading only `error` retain fail-closed behavior.
     */
    private ExecuteResponse buildCreateTaskHttpFailureResponse(
            RuntimeException e, SandboxHttpErrorCategory category, String logKey, long startMs
    ) {
        int statusCode = extractDownstreamHttpStatus(e);
        String text = extractDownstreamErrorText(e, "createTask rejected by sandbox");
        log.warn("sandbox.{}: httpStatus={}, category={}, totalDurationMs={}, error={}",
                logKey, statusCode, category.name(),
                System.currentTimeMillis() - startMs, text, e);
        emitSandboxHttp("POST", sandboxUrl + "/tasks", statusCode,
                System.currentTimeMillis() - startMs, "ERROR", "CREATE_TASK_" + category.name());
        SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                .setCategory(category)
                .setDownstreamHttpStatus(statusCode)
                .build();
        return ExecuteResponse.newBuilder()
                .setError(text)
                .setErrorDetail(detail)
                .build();
    }

    /**
     * D13: classify a ResourceAccessException (Spring's wrapper for transport-layer faults)
     * into GATEWAY_TIMEOUT vs TRANSPORT_FAILURE per Cindy 313d871e #3:
     *   - 连接池租借等待超时→ OVERLOADED_OR_UNAVAILABLE：租不到池内
     *     连接说明是网关自身的连接池被占满（或租借等待上限太短），属于本服务过载，
     *     不是下游超时也不是传输故障；不带 downstream_http_status（根本没有发出
     *     HTTP 请求）。
     *   - ConnectTimeoutException / SocketTimeoutException → GATEWAY_TIMEOUT
     *   - UnknownHostException / ConnectException (refused) / SSLException / other IO → TRANSPORT_FAILURE
     * downstream_http_status is absent on all three (no HTTP response was received).
     */
    static SandboxErrorDetail buildTransportErrorDetail(ResourceAccessException e) {
        Throwable cause = unwrap(e);
        if (isConnectionLeaseTimeoutCause(cause)) {
            return SandboxErrorDetail.newBuilder()
                    .setCategory(
                            SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE)
                    .build();
        }
        if (isTimeoutCause(cause)) {
            return SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_GATEWAY_TIMEOUT)
                    .build();
        }
        return SandboxErrorDetail.newBuilder()
                .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_TRANSPORT_FAILURE)
                .build();
    }

    /**
     * 识别 httpclient5 连接池的租借超时。httpclient5 5.2/5.3（类路径实解析
     * 版本）里租借链路是：池满等待超时由 LeaseRequest.get 抛
     * java.util.concurrent.TimeoutException，InternalExecRuntime 把它转成
     * org.apache.hc.core5.http.ConnectionRequestTimeoutException（在 httpcore5 包，
     * 父类 InterruptedIOException）抛出，Spring 把它包装成 ResourceAccessException。
     * 该异常不是 java.net.SocketTimeoutException，消息也不含 read/connect timed
     * out，所以必须单独识别且先于 isTimeoutCause；j.u.c.TimeoutException 的
     * instanceof 判断是形态兜底（防包名/包装层次变化），httpclient4 时代的
     * ConnectionPoolTimeoutException 一并兜底。
     */
    private static boolean isConnectionLeaseTimeoutCause(Throwable cause) {
        if (cause == null) {
            return false;
        }
        String name = cause.getClass().getName();
        return "org.apache.hc.core5.http.ConnectionRequestTimeoutException".equals(name)
                || cause instanceof java.util.concurrent.TimeoutException
                || "org.apache.http.conn.ConnectionPoolTimeoutException".equals(name);
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (cur.getCause() == null || cur.getCause() == cur) break;
            cur = cur.getCause();
        }
        return cur != null ? cur : t;
    }

    private static boolean isTimeoutCause(Throwable cause) {
        if (cause == null) return false;
        String name = cause.getClass().getName();
        // Spring wraps JDK connect/read timeouts; both expose as SocketTimeoutException at
        // root, or as org.springframework.web.client.ResourceAccessException message hints.
        if (cause instanceof java.net.SocketTimeoutException) return true;
        // ConnectTimeoutException is a Spring internal class (package varies); match by name.
        if (name.endsWith("ConnectTimeoutException")) return true;
        // Fall back to message text for RestTemplate read/connect timeout wrappers.
        String msg = cause.getMessage();
        if (msg != null) {
            String lower = msg.toLowerCase();
            if (lower.contains("read timed out") || lower.contains("connect timed out")) return true;
        }
        return false;
    }

    private static int extractDownstreamHttpStatus(Throwable e) {
        if (e instanceof HttpClientErrorException http4xx) {
            return http4xx.getStatusCode().value();
        }
        if (e instanceof HttpServerErrorException http5xx) {
            return http5xx.getStatusCode().value();
        }
        return 0; // absence signaled via proto3 optional; caller still writes detail.category
    }

    private static String extractDownstreamErrorText(Throwable e, String fallback) {
        if (e == null) return fallback;
        if (e.getMessage() != null && !e.getMessage().isBlank()) return e.getMessage();
        return fallback;
    }

    /**
     * requestFingerprint（请求指纹）的唯一合法格式："sha256:" 前缀 + 恰好 64 位
     * 小写十六进制。创建路径（带操作号时）与取消路径
     * （byOperation 取消目标）共用同一条严格规则，不再接受省略前缀或大写
     * 十六进制的旧宽松形态。网关只做这一层格式检查，不重算指纹、不做内容
     * 比对——指纹与操作号的绑定核验只保留在 Python 沙箱的存储包里（按操作号
     * 取回已存指纹并比对）。
     */
    private static final java.util.regex.Pattern REQUEST_FINGERPRINT_PATTERN =
            java.util.regex.Pattern.compile("^sha256:[0-9a-f]{64}$");

    /** 用统一严格正则判断一个字符串是否是合法请求指纹（调用方先 trim）。 */
    static boolean isValidRequestFingerprint(String value) {
        return value != null && REQUEST_FINGERPRINT_PATTERN.matcher(value).matches();
    }

    /**
     * 260809-26Q3-stage1-w3 D13 MUST-FIX 2c (Cindy 91490076 #2): null-OR-blank fallback
     * helper. Frozen contract: every failure path MUST keep parent `error` non-blank;
     * a blank exception message must NOT be propagated as the error text.
     */
    static String nonBlankOr(Throwable e, String fallback) {
        if (e == null) return fallback;
        return nonBlankOr(e.getMessage(), fallback);
    }

    static String nonBlankOr(String text, String fallback) {
        if (text == null || text.isBlank()) return fallback;
        return text;
    }

    /**
     * 本地超时校验的归一化（260809-26Q3-stage1-w3 D13 MUST-FIX 3 的延续）。
     * 只看 timeoutSeconds（秒）：毫秒字段已从协议删除，
     * 不再参与"取最大值"。
     *
     * 返回约定：
     *   -1           ：timeoutSeconds 是 NaN/无穷/负数——调用方必须本地拒绝
     *                  （INVALID_ARGUMENT，不带 downstream_http_status）。
     *                  NaN/无穷不可被静默当成"有效未设置"；负值不可被静默丢弃。
     *    0           ：未设置（proto3 缺省 0 = 未携带），不本地拒绝；
     *                  下游兜底校验由 Python 沙箱负责。
     *    正 long     ：timeoutSeconds * 1000 的保守上界，调用方与
     *                  maxTaskTimeoutMillis 比较，超过即拒绝。
     *
     * 精度：用 Math.ceil 保守向上取整，1800.0009 秒（实际 1800000.9 毫秒）算成
     * 1800001 毫秒并触发拒绝，而不是被截断成 1800000 毫秒漏过去。
     * 溢出：seconds * 1000.0 >= Long.MAX_VALUE 时直接钳到 Long.MAX_VALUE，
     * 让请求被拒绝，而不是算出绕回的负数。
     */
    static long computeEffectiveTimeoutMillis(ExecuteRequest request) {
        double seconds = request.getTimeoutSeconds();

        if (!Double.isFinite(seconds) || seconds < 0) {
            return -1L;
        }
        if (seconds <= 0) {
            return 0L;
        }
        double secondsToMillis = seconds * 1000.0;
        if (secondsToMillis >= Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return (long) Math.ceil(secondsToMillis);
    }

    @Override
    public GetTaskByOperationIdResponse getTaskByOperationId(GetTaskByOperationIdRequest request) {
        long startMs = System.currentTimeMillis();
        String operationId = request.getOperationId();
        if (operationId == null || operationId.isBlank()) {
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 2a (Cindy 91490076 #2): Gateway-local
            // input reject MUST dual-write typed detail. category=INVALID_ARGUMENT,
            // downstream_http_status absent (no downstream call made).
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT)
                    .build();
            return GetTaskByOperationIdResponse.newBuilder()
                    .setFound(false)
                    .setError("operationId is required")
                    .setErrorDetail(detail)
                    .build();
        }
        try {
            /*
             * operationId 是 createTask 不确定结果恢复的唯一幂等索引。该查询必须桥接到
             * Python `/operations/{operation_id}`；若 Gateway 省略本 RPC，Java 在 create
             * 超时后既无法确认“已创建”也无法安全释放 PREPARING reservation。
             */
            // operationId 是单个 path segment；统一编码，避免斜杠、空格或 Unicode 改变路由含义。
            URI endpointUri = UriComponentsBuilder.fromHttpUrl(sandboxUrl)
                    .pathSegment("operations", operationId)
                    .build()
                    .encode()
                    .toUri();
            String endpoint = endpointUri.toASCIIString();
            long httpStart = System.currentTimeMillis();
            ResponseEntity<JsonNode> response = shortHttpClient.getForEntity(endpointUri, JsonNode.class);
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 5 (Cindy 91490076 #5): do NOT emit OK
            // telemetry before body validation; final emit happens after body shape is
            // classified (success / authoritative absence / typed failure).
            int downstreamStatus = response.getStatusCode().value();
            JsonNode payload = response.getBody();
            if (payload == null || !payload.isObject()) {
                // HTTP success but empty body. Not authoritative absence (sandbox did not
                // return a business negative; payload was malformed). D13 fail-closed red
                // line 6 + Cindy 91490076 #4: use ACTUAL downstream status (could be
                // 200/201/202/204), not hardcoded 200.
                long durationMs = System.currentTimeMillis() - httpStart;
                SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                        .setDownstreamHttpStatus(downstreamStatus)
                        .build();
                emitSandboxHttp("GET", endpoint, downstreamStatus, durationMs, "ERROR",
                        "OPERATION_LOOKUP_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                return GetTaskByOperationIdResponse.newBuilder()
                        .setFound(false)
                        .setError("Empty response from sandbox")
                        .setErrorDetail(detail)
                        .build();
            }
            // error_detail 只由网关按本端分类合成，绝不读沙箱回传的同类键（防伪造）。
            GetTaskByOperationIdResponse.Builder builder = GetTaskByOperationIdResponse.newBuilder();
            try {
                SandboxProtoJsonCodec.mergeFromJson(payload, builder, Set.of("errorDetail"));
            } catch (IllegalArgumentException malformed) {
                long durationMs = System.currentTimeMillis() - httpStart;
                log.warn("sandbox.getTaskByOperationId.malformedBody: operationId={}, httpStatus={}, totalDurationMs={}, error={}",
                        operationId, downstreamStatus,
                        System.currentTimeMillis() - startMs, malformed.getMessage());
                SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                        .setDownstreamHttpStatus(downstreamStatus)
                        .build();
                emitSandboxHttp("GET", endpoint, downstreamStatus, durationMs, "ERROR",
                        "OPERATION_LOOKUP_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                return GetTaskByOperationIdResponse.newBuilder()
                        .setFound(false)
                        .setError(nonBlankOr(malformed, "Malformed operation lookup response from sandbox"))
                        .setErrorDetail(detail)
                        .build();
            }
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 2b + 4 (Cindy 91490076 #2/#4):
            // - If body has non-blank error (whether found=true OR found=false), that is a
            //   sandbox-side signal that the lookup encountered an issue. Surface it as
            //   present error_detail so consumer fail-closed (D13 §4.4 row 4: any non-blank
            //   body error ≠ authoritative absent, even when found=true).
            // - downstream_http_status uses ACTUAL response status, not hardcoded 200.
            // - Authoritative absence = found=false + error blank + error_detail absent
            //   (the only path that MAY release PREPARING).
            boolean bodyErrorPresent = !builder.getError().isBlank();
            if (bodyErrorPresent) {
                builder.setErrorDetail(SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                        .setDownstreamHttpStatus(downstreamStatus)
                        .build());
            }
            long durationMs = System.currentTimeMillis() - httpStart;
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 5 (Cindy 91490076 #5): final telemetry
            // after body classification. Authoritative absence + found=true both emit OK;
            // body error emits ERROR + UNSPECIFIED category.
            String telemetryStatus = bodyErrorPresent ? "ERROR" : "OK";
            String telemetryCategory = bodyErrorPresent
                    ? "OPERATION_LOOKUP_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED" : null;
            emitSandboxHttp("GET", endpoint, downstreamStatus, durationMs, telemetryStatus, telemetryCategory);
            log.info("sandbox.getTaskByOperationId.result: operationId={}, found={}, taskId={}, "
                            + "totalDurationMs={}",
                    operationId, builder.getFound(), builder.getTaskId(),
                    System.currentTimeMillis() - startMs);
            return builder.build();
        } catch (HttpClientErrorException.Conflict e) {
            return buildOperationLookupFailureResponse(e, operationId,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT,
                    "operationLookup.conflict", startMs);
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return buildOperationLookupFailureResponse(e, operationId,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    "operationLookup.invalidArgument", startMs);
        } catch (HttpClientErrorException.TooManyRequests e) {
            return buildOperationLookupFailureResponse(e, operationId,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                    "operationLookup.overloaded", startMs);
        } catch (HttpClientErrorException e) {
            // 401/403/other 4xx: UNSPECIFIED, not INVALID_ARGUMENT (Cindy 4b89c2d6 #4).
            // 404 here is NOT authoritative absence — getTaskByOperationId 404 only proves
            // the sandbox has no record for this operationId; per D13 v2 修订 3, ANY present
            // error_detail (including NOT_FOUND) is failure, fail-closed preserve PREPARING.
            SandboxHttpErrorCategory category = e.getStatusCode().value() == 404
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED;
            return buildOperationLookupFailureResponse(e, operationId, category,
                    "operationLookup.httpClientError", startMs);
        } catch (HttpServerErrorException e) {
            SandboxHttpErrorCategory category = e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE;
            return buildOperationLookupFailureResponse(e, operationId, category,
                    "operationLookup.serverError", startMs);
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            String text = nonBlankOr(e, "operation lookup transport failure");
            log.warn("sandbox.operationLookup.transportFailure: operationId={}, category={}, totalDurationMs={}, error={}",
                    operationId, detail.getCategory().name(),
                    System.currentTimeMillis() - startMs, text, e);
            emitSandboxHttp("GET", sandboxUrl + "/operations/" + operationId, -1,
                    System.currentTimeMillis() - startMs, "ERROR",
                    "OPERATION_LOOKUP_" + detail.getCategory());
            return GetTaskByOperationIdResponse.newBuilder()
                    .setFound(false)
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        } catch (Exception e) {
            log.error("sandbox.getTaskByOperationId.failed: operationId={}, totalDurationMs={}, error={}",
                    operationId, System.currentTimeMillis() - startMs, e.getMessage(), e);
            String text = nonBlankOr(e, "operation lookup failed");
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                    .build();
            return GetTaskByOperationIdResponse.newBuilder()
                    .setFound(false)
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        }
    }

    private GetTaskByOperationIdResponse buildOperationLookupFailureResponse(
            RuntimeException e, String operationId, SandboxHttpErrorCategory category,
            String logKey, long startMs
    ) {
        int statusCode = extractDownstreamHttpStatus(e);
        String text = extractDownstreamErrorText(e, "operation lookup rejected by sandbox");
        log.warn("sandbox.{}: operationId={}, httpStatus={}, category={}, totalDurationMs={}, error={}",
                logKey, operationId, statusCode, category.name(),
                System.currentTimeMillis() - startMs, text, e);
        emitSandboxHttp("GET", sandboxUrl + "/operations/" + operationId, statusCode,
                System.currentTimeMillis() - startMs, "ERROR",
                "OPERATION_LOOKUP_" + category.name());
        SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                .setCategory(category)
                .setDownstreamHttpStatus(statusCode)
                .build();
        // found=false stays; per D13 v2 修订 3, present error_detail = failure (NOT authoritative
        // absence), so consumer MUST fail-closed regardless of found=false value.
        return GetTaskByOperationIdResponse.newBuilder()
                .setFound(false)
                .setError(text)
                .setErrorDetail(detail)
                .build();
    }

    private static WorkspaceResult parseWorkspaceResult(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return WorkspaceResult.valueOf(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 取得或创建工作区。不再做 Run 持久资源资格
     * 回查（原先经 Dubbo 调 agentLangchain 的 checkEligibility 资格服务，仅
     * ALLOWED 才下发 Python，明确拒绝返回 WORKSPACE_RUN_INELIGIBLE）。删除理由：
     * (a) Java 调用方（PythonSandboxTools）在调 acquireWorkspace 之前已经检查了
     *     工作区开关（ext.python_workspace_enabled）、删除是否已开始
     *     （isDeletionStarted）与工作区生命周期状态（CLEANING/EXPIRED）；
     * (b) 资格查询与 Python 侧创建之间的并发删除，本来就该由沙箱侧 SEALED
     *     封口行在同一状态锁内仲裁（网关做第二重判断既不权威也重复）；
     * (c) 资格接口里未被调用方重新检查的两项——「泳道一致」与「Run 处于
     *     执行态」——由工具层本身运行在该 Run 所属泳道的执行过程中天然保证。
     *     残余风险已接受。proto 枚举 WORKSPACE_RUN_INELIGIBLE 保留但网关不再产生。
     * 业务结果（取得成功/身份冲突/部署错配）经 workspace 与 workspaceResult
     * 字段原样保留；请求缺陷与传输/系统故障经 error + errorDetail 分类返回，
     * 绝不借开关布尔值绕过或退回临时盘。
     */
    public AcquireWorkspaceResponse acquireWorkspace(AcquireWorkspaceRequest request) {
        String endpoint = sandboxUrl + "/workspaces/acquire";
        String defect = acquireRequestDefect(request);
        if (defect != null) {
            // Local rejection: no downstream request was made, so no record.
            return workspaceOpFailure("acquireWorkspace rejected: " + defect,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    null, endpoint, 0, false)
                    .toAcquireResponse();
        }
        // 下发请求体由规范化后的 AcquireWorkspaceRequest proto 经共享编解码器序列化。
        AcquireWorkspaceRequest.Builder outbound = AcquireWorkspaceRequest.newBuilder()
                .setRunId(request.getRunId().trim());
        if (request.hasKnownWorkspaceId()) {
            outbound.setKnownWorkspaceId(request.getKnownWorkspaceId().trim());
            outbound.setKnownWorkspaceGeneration(request.getKnownWorkspaceGeneration().trim());
        }
        ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(outbound.build(), objectMapper);
        long startMs = System.currentTimeMillis();
        try {
            ResponseEntity<JsonNode> response = workspaceHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int httpStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - startMs;
            JsonNode payload = response.getBody();
            if (httpStatus != 200 || payload == null || !payload.isObject()) {
                // workspaceOpFailure is the single telemetry emission site for
                // workspace-op failures that made a real HTTP call; emitting
                // here as well would write two error records per request.
                return workspaceOpFailure("Invalid acquire response from sandbox",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                        httpStatus, endpoint, durationMs, true)
                        .toAcquireResponse();
            }
            // error 与 error_detail 由网关按本端分类合成，绝不读沙箱回传的同类键（防伪造）。
            AcquireWorkspaceResponse.Builder result = AcquireWorkspaceResponse.newBuilder();
            SandboxProtoJsonCodec.mergeFromJson(payload, result, Set.of("error", "errorDetail"));
            String workspaceResultRaw = SandboxProtoJsonCodec.textField(payload, "workspace_result");
            boolean hasVerdictRaw = workspaceResultRaw != null && !workspaceResultRaw.isBlank();
            // 编解码器对未知枚举值不写入，verdict 为空即"值不在合法枚举内"，交由
            // 下面的互斥校验失败关闭。
            WorkspaceResult verdict = result.hasWorkspaceResult() ? result.getWorkspaceResult() : null;
            boolean hasWorkspace = result.hasWorkspace();
            // Exactly ONE business form is legal on a 200 body: a workspace
            // (any durable status, the honest truth) XOR a machine refusal.
            // Both at once, an unknown verdict value, or neither form is a
            // corrupted downstream protocol: fail closed with a system
            // failure instead of silently dropping one side of the body.
            String malformedReason = null;
            if (hasVerdictRaw && verdict == null) {
                malformedReason = "unknown workspaceResult value: " + workspaceResultRaw;
            } else if (hasWorkspace && verdict != null) {
                malformedReason = "both workspace and workspaceResult present";
            } else if (!hasWorkspace && !hasVerdictRaw) {
                malformedReason = "no workspace and no workspaceResult";
            }
            if (malformedReason != null) {
                log.warn("sandbox.acquireWorkspace.malformedResponse: reason={}, httpStatus={}",
                        malformedReason, httpStatus);
                // Same single-emission contract: workspaceOpFailure writes the
                // one ERROR record for this request.
                return workspaceOpFailure("Malformed acquire response from sandbox (" + malformedReason + ")",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                        httpStatus, endpoint, durationMs, true)
                        .toAcquireResponse();
            }
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "OK", null);
            log.info("sandbox.acquireWorkspace: runId={}, workspaceId={}, result={}",
                    request.getRunId(),
                    result.hasWorkspace() ? result.getWorkspace().getWorkspaceId() : null,
                    verdict == null ? "ACQUIRED" : verdict);
            // workspace 与 workspaceResult 由解码器按应答体写入，此处直接以解码
            // 结果返回；互斥校验已保证两者不会同时出现。
            return result.build();
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return workspaceOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT, "acquireWorkspace")
                    .toAcquireResponse();
        } catch (HttpClientErrorException.Conflict e) {
            return workspaceOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT, "acquireWorkspace")
                    .toAcquireResponse();
        } catch (HttpClientErrorException e) {
            return workspaceOpHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 404
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED, "acquireWorkspace")
                    .toAcquireResponse();
        } catch (HttpServerErrorException e) {
            return workspaceOpHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE, "acquireWorkspace")
                    .toAcquireResponse();
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "ACQUIRE_" + detail.getCategory());
            return acquireFailure(nonBlankOr(e, "acquireWorkspace transport failure"), detail);
        } catch (Exception e) {
            log.error("sandbox.acquireWorkspace.failed: error={}", e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "ACQUIRE_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
            return acquireFailure(nonBlankOr(e, "acquireWorkspace failed"),
                    SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .build());
        }
    }

    /**
     * 显式删除（测试/运维入口）：两阶段转发。deleted=true 仅在
     * 删盘确认与不可复活审计落库后；失败保留 retryableFailure=true 的可
     * 重试语义。删除中的并发取得竞争由沙箱侧状态锁仲裁，网关不重试。
     */
    public DeleteWorkspaceResponse deleteWorkspace(DeleteWorkspaceRequest request) {
        String endpoint = sandboxUrl + "/workspaces/delete";
        if (request == null || request.getWorkspaceId() == null || request.getWorkspaceId().isBlank()
                || request.getIdempotencyKey() == null || request.getIdempotencyKey().isBlank()) {
            return workspaceOpFailure("deleteWorkspace rejected: workspaceId and idempotencyKey are required",
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    null, endpoint, 0, false)
                    .toDeleteResponse();
        }
        // 下发请求体由规范化后的 DeleteWorkspaceRequest proto 经共享编解码器序列化。
        DeleteWorkspaceRequest.Builder outbound = DeleteWorkspaceRequest.newBuilder()
                .setWorkspaceId(request.getWorkspaceId().trim())
                .setIdempotencyKey(request.getIdempotencyKey().trim());
        if (request.hasExpectedLastActiveAt()) {
            outbound.setExpectedLastActiveAt(request.getExpectedLastActiveAt().trim());
        }
        ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(outbound.build(), objectMapper);
        long startMs = System.currentTimeMillis();
        try {
            ResponseEntity<JsonNode> response = workspaceHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int httpStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - startMs;
            JsonNode payload = response.getBody();
            if (httpStatus != 200 || payload == null || !payload.isObject()) {
                emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "ERROR",
                        "DELETE_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                return deleteFailure("Invalid delete response from sandbox",
                        SandboxErrorDetail.newBuilder()
                                .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                                .setDownstreamHttpStatus(httpStatus)
                                .build());
            }
            // error 与 error_detail 由网关按本端分类合成，绝不读沙箱回传的同类键（防伪造）。
            DeleteWorkspaceResponse.Builder result = DeleteWorkspaceResponse.newBuilder();
            SandboxProtoJsonCodec.mergeFromJson(payload, result, Set.of("error", "errorDetail"));
            boolean deleted = result.getDeleted();
            boolean retryable = result.getRetryableFailure();
            // 核验顺序：outcome 有值时先按机器三分类核验——
            // REVOKED_NEW_ACTIVITY 对应 deleted=false + retryableFailure=
            // false，是合法形态，不得落入旧互斥布尔校验；两布尔还必须与
            // 分类的对应关系一致。缺 outcome（旧部署）才回落互斥布尔校验：
            // 两布尔相等即判响应损坏，失败关闭。
            // 编解码器对未知枚举值不写入，原始文本非空而枚举未写入即未知值。
            String outcomeRaw = SandboxProtoJsonCodec.textField(payload, "outcome");
            WorkspaceDeleteOutcome outcome = null;
            String malformedReason = null;
            if (outcomeRaw != null && !outcomeRaw.isBlank()) {
                if (!result.hasOutcome()) {
                    malformedReason = "unknown outcome value: " + outcomeRaw;
                } else {
                    outcome = result.getOutcome();
                    if (outcome == WorkspaceDeleteOutcome.WORKSPACE_DELETE_OUTCOME_UNSPECIFIED) {
                        malformedReason = "unspecified outcome value";
                    }
                }
                if (malformedReason == null) {
                    boolean expectDeleted =
                            outcome == WorkspaceDeleteOutcome.WORKSPACE_DELETE_DELETED;
                    boolean expectRetryable =
                            outcome == WorkspaceDeleteOutcome.WORKSPACE_DELETE_TEMPORARILY_UNAVAILABLE;
                    if (deleted != expectDeleted || retryable != expectRetryable) {
                        malformedReason = "outcome " + outcomeRaw
                                + " inconsistent with deleted=" + deleted
                                + ", retryableFailure=" + retryable;
                    }
                }
            } else if (deleted == retryable) {
                malformedReason = "deleted and retryableFailure must differ";
            }
            if (malformedReason != null) {
                log.warn("sandbox.deleteWorkspace.malformedResponse: reason={}, httpStatus={}",
                        malformedReason, httpStatus);
                emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "ERROR",
                        "DELETE_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                return deleteFailure("Malformed delete response from sandbox (" + malformedReason + ")",
                        SandboxErrorDetail.newBuilder()
                                .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                                .setDownstreamHttpStatus(httpStatus)
                                .build());
            }
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "OK", null);
            log.info("sandbox.deleteWorkspace: workspaceId={}, deleted={}, retryableFailure={}, outcome={}",
                    request.getWorkspaceId(), deleted, retryable, outcome);
            // deleted/retryableFailure/outcome 由解码器按应答体写入，此处直接以解码
            // 结果返回；核验已保证合法形态才会走到这里。
            return result.build();
        } catch (HttpClientErrorException.NotFound e) {
            // Business not-found from the sandbox (unknown workspace id).
            return deleteFailure("workspace not found",
                    SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND)
                            .setDownstreamHttpStatus(404)
                            .build());
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return workspaceOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT, "deleteWorkspace")
                    .toDeleteResponse();
        } catch (HttpClientErrorException.Conflict e) {
            return workspaceOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT, "deleteWorkspace")
                    .toDeleteResponse();
        } catch (HttpClientErrorException e) {
            return workspaceOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED, "deleteWorkspace")
                    .toDeleteResponse();
        } catch (HttpServerErrorException e) {
            return workspaceOpHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE, "deleteWorkspace")
                    .toDeleteResponse();
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "DELETE_" + detail.getCategory());
            return deleteFailure(nonBlankOr(e, "deleteWorkspace transport failure"), detail);
        } catch (Exception e) {
            log.error("sandbox.deleteWorkspace.failed: error={}", e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "DELETE_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
            return deleteFailure(nonBlankOr(e, "deleteWorkspace failed"),
                    SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .build());
        }
    }

    /**
     * 幂等封口：清理协调器在删除前先把清理意图落盘。200 应答的合法形态
     * 只有一种：sealed=true（workspace 按 Run 是否有盘可选携带）；其余
     * 一律按损坏应答失败关闭。
     */
    @Override
    public SealWorkspaceResponse sealWorkspace(SealWorkspaceRequest request) {
        String endpoint = sandboxUrl + "/workspaces/seal";
        if (request == null || request.getRunId() == null || request.getRunId().isBlank()
                || request.getIdempotencyKey() == null || request.getIdempotencyKey().isBlank()) {
            return expiryOpFailure("sealWorkspace rejected: runId and idempotencyKey are required",
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    null, endpoint, 0, false)
                    .toSealResponse();
        }
        // 下发请求体由规范化后的 SealWorkspaceRequest proto 经共享编解码器序列化。
        SealWorkspaceRequest.Builder outbound = SealWorkspaceRequest.newBuilder()
                .setRunId(request.getRunId().trim())
                .setIdempotencyKey(request.getIdempotencyKey().trim());
        ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(outbound.build(), objectMapper);
        long startMs = System.currentTimeMillis();
        try {
            ResponseEntity<JsonNode> response = shortHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int httpStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - startMs;
            JsonNode payload = response.getBody();
            if (httpStatus != 200 || payload == null || !payload.isObject()) {
                return expiryOpFailure("Invalid seal response from sandbox",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                        httpStatus, endpoint, durationMs, true)
                        .toSealResponse();
            }
            // error 与 error_detail 由网关按本端分类合成，绝不读沙箱回传的同类键（防伪造）。
            SealWorkspaceResponse.Builder result = SealWorkspaceResponse.newBuilder();
            SandboxProtoJsonCodec.mergeFromJson(payload, result, Set.of("error", "errorDetail"));
            if (!result.getSealed()) {
                log.warn("sandbox.sealWorkspace.malformedResponse: sealed={}, httpStatus={}",
                        result.getSealed(), httpStatus);
                return expiryOpFailure("Malformed seal response from sandbox (sealed must be true)",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                        httpStatus, endpoint, durationMs, true)
                        .toSealResponse();
            }
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "OK", null);
            log.info("sandbox.sealWorkspace: runId={}, workspaceId={}",
                    request.getRunId(),
                    result.hasWorkspace() ? result.getWorkspace().getWorkspaceId() : null);
            // sealed 与 workspace（可选携带）由解码器按应答体写入，此处直接以解码
            // 结果返回。
            return result.build();
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return expiryOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT, "sealWorkspace")
                    .toSealResponse();
        } catch (HttpClientErrorException e) {
            return expiryOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED, "sealWorkspace")
                    .toSealResponse();
        } catch (HttpServerErrorException e) {
            return expiryOpHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE, "sealWorkspace")
                    .toSealResponse();
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "SEAL_" + detail.getCategory());
            return SealWorkspaceResponse.newBuilder()
                    .setError(nonBlankOr(e, "sealWorkspace transport failure"))
                    .setErrorDetail(detail)
                    .build();
        } catch (Exception e) {
            log.error("sandbox.sealWorkspace.failed: error={}", e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "SEAL_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
            return SealWorkspaceResponse.newBuilder()
                    .setError(nonBlankOr(e, "sealWorkspace failed"))
                    .setErrorDetail(SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .build())
                    .build();
        }
    }

    /**
     * 按 Run 只读查盘的三态转发。合法形态：outcome 必须是
     * NOT_FOUND/FOUND/FOUND_DELETED 之一；NOT_FOUND 不得携带 workspace；
     * FOUND_DELETED 必带 workspace（旧身份核对）；FOUND 可带可不带
     * （无盘封口即不带）。其余一律失败关闭，绝不让调用方把损坏应答读成
     * 「查无此盘」。
     */
    @Override
    public QueryWorkspaceResponse queryWorkspace(QueryWorkspaceRequest request) {
        String endpoint = sandboxUrl + "/workspaces/query";
        if (request == null || request.getRunId() == null || request.getRunId().isBlank()) {
            return expiryOpFailure("queryWorkspace rejected: runId is required",
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    null, endpoint, 0, false)
                    .toQueryResponse();
        }
        // 下发请求体由规范化后的 QueryWorkspaceRequest proto 经共享编解码器序列化。
        QueryWorkspaceRequest.Builder outbound = QueryWorkspaceRequest.newBuilder()
                .setRunId(request.getRunId().trim());
        ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(outbound.build(), objectMapper);
        long startMs = System.currentTimeMillis();
        try {
            ResponseEntity<JsonNode> response = shortHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int httpStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - startMs;
            JsonNode payload = response.getBody();
            if (httpStatus != 200 || payload == null || !payload.isObject()) {
                return expiryOpFailure("Invalid query response from sandbox",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                        httpStatus, endpoint, durationMs, true)
                        .toQueryResponse();
            }
            // error 与 error_detail 由网关按本端分类合成，绝不读沙箱回传的同类键（防伪造）。
            QueryWorkspaceResponse.Builder result = QueryWorkspaceResponse.newBuilder();
            SandboxProtoJsonCodec.mergeFromJson(payload, result, Set.of("error", "errorDetail"));
            String outcomeRaw = SandboxProtoJsonCodec.textField(payload, "outcome");
            WorkspaceQueryOutcome outcome = result.getOutcome();
            String malformedReason = null;
            if (outcomeRaw == null || outcomeRaw.isBlank()) {
                malformedReason = "missing outcome";
            } else {
                // 编解码器对未知枚举值不写入，此时 outcome 保持缺省值；显式回传
                // 缺省值同样按损坏应答处理。
                if (outcome == WorkspaceQueryOutcome.WORKSPACE_QUERY_OUTCOME_UNSPECIFIED) {
                    malformedReason = "unknown outcome value: " + outcomeRaw;
                }
            }
            boolean hasWorkspace = result.hasWorkspace();
            if (malformedReason == null) {
                if (outcome == WorkspaceQueryOutcome.WORKSPACE_QUERY_NOT_FOUND && hasWorkspace) {
                    malformedReason = "NOT_FOUND must not carry workspace";
                } else if (outcome == WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND_DELETED
                        && !hasWorkspace) {
                    malformedReason = "FOUND_DELETED must carry workspace";
                }
            }
            if (malformedReason != null) {
                log.warn("sandbox.queryWorkspace.malformedResponse: reason={}, httpStatus={}",
                        malformedReason, httpStatus);
                return expiryOpFailure("Malformed query response from sandbox (" + malformedReason + ")",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                        httpStatus, endpoint, durationMs, true)
                        .toQueryResponse();
            }
            // 可选时刻字段只在非空白文本时对外暴露（与既有转发口径一致）。
            if (result.getLastActiveAt().isBlank()) {
                result.clearLastActiveAt();
            }
            if (result.getDeletedAt().isBlank()) {
                result.clearDeletedAt();
            }
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "OK", null);
            log.info("sandbox.queryWorkspace: runId={}, outcome={}, hasWorkspace={}",
                    request.getRunId(), outcome, hasWorkspace);
            return result.build();
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return expiryOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT, "queryWorkspace")
                    .toQueryResponse();
        } catch (HttpClientErrorException e) {
            return expiryOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED, "queryWorkspace")
                    .toQueryResponse();
        } catch (HttpServerErrorException e) {
            return expiryOpHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE, "queryWorkspace")
                    .toQueryResponse();
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "QUERY_" + detail.getCategory());
            return QueryWorkspaceResponse.newBuilder()
                    .setError(nonBlankOr(e, "queryWorkspace transport failure"))
                    .setErrorDetail(detail)
                    .build();
        } catch (Exception e) {
            log.error("sandbox.queryWorkspace.failed: error={}", e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "QUERY_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
            return QueryWorkspaceResponse.newBuilder()
                    .setError(nonBlankOr(e, "queryWorkspace failed"))
                    .setErrorDetail(SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .build())
                    .build();
        }
    }

    /**
     * 到期候选分页转发：本地先校验 pageSize>0（服务端只承诺封顶，不替
     * 调用方修正非正值）；页内行与继续令牌原样透传。
     */
    @Override
    public ListWorkspaceExpiryCandidatesResponse listWorkspaceExpiryCandidates(
            ListWorkspaceExpiryCandidatesRequest request) {
        String endpoint = sandboxUrl + "/workspaces/expiry-candidates";
        if (request == null || request.getPageSize() <= 0) {
            return expiryOpFailure("listWorkspaceExpiryCandidates rejected: pageSize must be positive",
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    null, endpoint, 0, false)
                    .toCandidatesResponse();
        }
        // 下发请求体由规范化后的 ListWorkspaceExpiryCandidatesRequest proto 经共享
        // 编解码器序列化：页大小恒写（本地已校验 >0），空继续令牌按缺省值整键省略。
        ListWorkspaceExpiryCandidatesRequest.Builder outbound =
                ListWorkspaceExpiryCandidatesRequest.newBuilder()
                        .setPageSize(request.getPageSize())
                        .setPageToken(request.getPageToken() == null ? "" : request.getPageToken());
        ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(outbound.build(), objectMapper);
        long startMs = System.currentTimeMillis();
        try {
            ResponseEntity<JsonNode> response = shortHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int httpStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - startMs;
            JsonNode payload = response.getBody();
            if (httpStatus != 200 || payload == null || !payload.isObject()) {
                return expiryOpFailure("Invalid expiry-candidates response from sandbox",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                        httpStatus, endpoint, durationMs, true)
                        .toCandidatesResponse();
            }
            // error 与 error_detail 由网关按本端分类合成，绝不读沙箱回传的同类键（防伪造）。
            ListWorkspaceExpiryCandidatesResponse.Builder result =
                    ListWorkspaceExpiryCandidatesResponse.newBuilder();
            SandboxProtoJsonCodec.mergeFromJson(payload, result, Set.of("error", "errorDetail"));
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "OK", null);
            log.info("sandbox.listWorkspaceExpiryCandidates: pageSize={}, rows={}, hasNext={}",
                    request.getPageSize(),
                    result.getCandidatesCount(),
                    !result.getNextPageToken().isBlank());
            return result.build();
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return expiryOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    "listWorkspaceExpiryCandidates")
                    .toCandidatesResponse();
        } catch (HttpClientErrorException e) {
            return expiryOpHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                    "listWorkspaceExpiryCandidates")
                    .toCandidatesResponse();
        } catch (HttpServerErrorException e) {
            return expiryOpHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                    "listWorkspaceExpiryCandidates")
                    .toCandidatesResponse();
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "EXPIRY_CANDIDATES_" + detail.getCategory());
            return ListWorkspaceExpiryCandidatesResponse.newBuilder()
                    .setError(nonBlankOr(e, "listWorkspaceExpiryCandidates transport failure"))
                    .setErrorDetail(detail)
                    .build();
        } catch (Exception e) {
            log.error("sandbox.listWorkspaceExpiryCandidates.failed: error={}", e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "EXPIRY_CANDIDATES_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
            return ListWorkspaceExpiryCandidatesResponse.newBuilder()
                    .setError(nonBlankOr(e, "listWorkspaceExpiryCandidates failed"))
                    .setErrorDetail(SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .build())
                    .build();
        }
    }

    @Override
    public PersistWorkspaceVersionResponse persistWorkspaceVersion(PersistWorkspaceVersionRequest request) {
        String endpoint = sandboxUrl + "/workspaces/versions/persist";
        if (request == null
                || isBlank(request.getRunId())
                || isBlank(request.getWorkspaceId())
                || isBlank(request.getIdempotencyKey())
                || isBlank(request.getUploadUrl())
                || isBlank(request.getObjectKey())
                || isBlank(request.getCompletedAt())) {
            return PersistWorkspaceVersionResponse.newBuilder()
                    .setResult("REJECTED")
                    .setError("persistWorkspaceVersion rejected: required fields are blank")
                    .setErrorDetail(invalidArchiveArgument())
                    .build();
        }
        ArchiveHttpCall call = postArchiveJson(endpoint, SandboxProtoJsonCodec.toJson(request, objectMapper));
        if (call.detail() != null) {
            return PersistWorkspaceVersionResponse.newBuilder()
                    .setError(call.error())
                    .setErrorDetail(call.detail())
                    .build();
        }
        PersistWorkspaceVersionResponse.Builder result = PersistWorkspaceVersionResponse.newBuilder();
        SandboxProtoJsonCodec.mergeFromJson(call.payload(), result);
        return result.build();
    }

    @Override
    public RestoreWorkspaceVersionResponse restoreWorkspaceVersion(RestoreWorkspaceVersionRequest request) {
        String endpoint = sandboxUrl + "/workspaces/versions/restore";
        if (request == null
                || isBlank(request.getRunId())
                || isBlank(request.getWorkspaceId())
                || isBlank(request.getVersionId())
                || isBlank(request.getDownloadUrl())
                || isBlank(request.getIdempotencyKey())) {
            return RestoreWorkspaceVersionResponse.newBuilder()
                    .setResult("REJECTED")
                    .setError("restoreWorkspaceVersion rejected: required fields are blank")
                    .setErrorDetail(invalidArchiveArgument())
                    .build();
        }
        ArchiveHttpCall call = postArchiveJson(endpoint, SandboxProtoJsonCodec.toJson(request, objectMapper));
        if (call.detail() != null) {
            return RestoreWorkspaceVersionResponse.newBuilder()
                    .setError(call.error())
                    .setErrorDetail(call.detail())
                    .build();
        }
        RestoreWorkspaceVersionResponse.Builder result = RestoreWorkspaceVersionResponse.newBuilder();
        SandboxProtoJsonCodec.mergeFromJson(call.payload(), result);
        return result.build();
    }

    @Override
    public ListWorkspaceVersionsResponse listWorkspaceVersions(ListWorkspaceVersionsRequest request) {
        String endpoint = sandboxUrl + "/workspaces/versions/list";
        if (request == null || isBlank(request.getWorkspaceId()) || request.getPageSize() <= 0) {
            return ListWorkspaceVersionsResponse.newBuilder()
                    .setError("listWorkspaceVersions rejected: workspaceId and positive pageSize are required")
                    .setErrorDetail(invalidArchiveArgument())
                    .build();
        }
        ArchiveHttpCall call = postArchiveJson(endpoint, SandboxProtoJsonCodec.toJson(request, objectMapper));
        if (call.detail() != null) {
            return ListWorkspaceVersionsResponse.newBuilder()
                    .setError(call.error())
                    .setErrorDetail(call.detail())
                    .build();
        }
        ListWorkspaceVersionsResponse.Builder result = ListWorkspaceVersionsResponse.newBuilder();
        SandboxProtoJsonCodec.mergeFromJson(call.payload(), result);
        return result.build();
    }

    @Override
    public ListWorkspaceVersionsResponse listExpiredWorkspaceVersions(
            ListExpiredWorkspaceVersionsRequest request) {
        String endpoint = sandboxUrl + "/workspaces/versions/expired";
        if (request == null || request.getPageSize() <= 0) {
            return ListWorkspaceVersionsResponse.newBuilder()
                    .setError("listExpiredWorkspaceVersions rejected: positive pageSize is required")
                    .setErrorDetail(invalidArchiveArgument())
                    .build();
        }
        ArchiveHttpCall call = postArchiveJson(endpoint, SandboxProtoJsonCodec.toJson(request, objectMapper));
        if (call.detail() != null) {
            return ListWorkspaceVersionsResponse.newBuilder()
                    .setError(call.error())
                    .setErrorDetail(call.detail())
                    .build();
        }
        ListWorkspaceVersionsResponse.Builder result = ListWorkspaceVersionsResponse.newBuilder();
        SandboxProtoJsonCodec.mergeFromJson(call.payload(), result);
        return result.build();
    }

    @Override
    public PruneWorkspaceVersionsResponse pruneWorkspaceVersions(PruneWorkspaceVersionsRequest request) {
        String endpoint = sandboxUrl + "/workspaces/versions/prune";
        if (request == null
                || isBlank(request.getWorkspaceId())
                || isBlank(request.getVersionId())
                || isBlank(request.getDeleteUrl())
                || isBlank(request.getIdempotencyKey())) {
            return PruneWorkspaceVersionsResponse.newBuilder()
                    .setOutcome("REJECTED")
                    .setError("pruneWorkspaceVersions rejected: required fields are blank")
                    .setErrorDetail(invalidArchiveArgument())
                    .build();
        }
        ArchiveHttpCall call = postArchiveJson(endpoint, SandboxProtoJsonCodec.toJson(request, objectMapper));
        if (call.detail() != null) {
            return PruneWorkspaceVersionsResponse.newBuilder()
                    .setError(call.error())
                    .setErrorDetail(call.detail())
                    .build();
        }
        PruneWorkspaceVersionsResponse.Builder result = PruneWorkspaceVersionsResponse.newBuilder();
        SandboxProtoJsonCodec.mergeFromJson(call.payload(), result);
        return result.build();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static SandboxErrorDetail invalidArchiveArgument() {
        return SandboxErrorDetail.newBuilder()
                .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT)
                .build();
    }

    private record ArchiveHttpCall(JsonNode payload, String error, SandboxErrorDetail detail) {
    }

    private ArchiveHttpCall postArchiveJson(String endpoint, ObjectNode outboundJson) {
        long startMs = System.currentTimeMillis();
        try {
            ResponseEntity<JsonNode> response = archiveHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int httpStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - startMs;
            JsonNode payload = response.getBody();
            if (httpStatus != 200 || payload == null || !payload.isObject()) {
                emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "ERROR", "ARCHIVE_UNSPECIFIED");
                return new ArchiveHttpCall(null, "Invalid archive response from sandbox",
                        SandboxErrorDetail.newBuilder()
                                .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                                .setDownstreamHttpStatus(httpStatus)
                                .build());
            }
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "OK", null);
            return new ArchiveHttpCall(payload, null, null);
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return archiveCallFailure(endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT, e);
        } catch (HttpClientErrorException e) {
            return archiveCallFailure(endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED, e);
        } catch (HttpServerErrorException e) {
            return archiveCallFailure(endpoint, startMs,
                    e.getStatusCode().value() == 503
                            ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                            : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                    e);
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "ARCHIVE_" + detail.getCategory());
            return new ArchiveHttpCall(null, nonBlankOr(e, "archive transport failure"), detail);
        } catch (Exception e) {
            log.error("sandbox.archive.failed: endpoint={} error={}", endpoint, e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "ARCHIVE_UNSPECIFIED");
            return new ArchiveHttpCall(null, nonBlankOr(e, "archive failed"),
                    SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .build());
        }
    }

    private ArchiveHttpCall archiveCallFailure(String endpoint, long startMs,
                                               SandboxHttpErrorCategory category, Exception error) {
        int status = extractDownstreamHttpStatus(error);
        emitSandboxHttp("POST", endpoint, status, System.currentTimeMillis() - startMs,
                "ERROR", "ARCHIVE_" + category);
        SandboxErrorDetail.Builder detail = SandboxErrorDetail.newBuilder().setCategory(category);
        if (status > 0) {
            detail.setDownstreamHttpStatus(status);
        }
        return new ArchiveHttpCall(null, nonBlankOr(error, "archive failed"), detail.build());
    }

    /** Shared failure carrier for the seal/query/expiry-candidates RPCs. */
    private static final class ExpiryOpFailure {
        final String error;
        final SandboxErrorDetail detail;

        ExpiryOpFailure(String error, SandboxErrorDetail detail) {
            this.error = error;
            this.detail = detail;
        }

        SealWorkspaceResponse toSealResponse() {
            return SealWorkspaceResponse.newBuilder().setError(error).setErrorDetail(detail).build();
        }

        QueryWorkspaceResponse toQueryResponse() {
            return QueryWorkspaceResponse.newBuilder().setError(error).setErrorDetail(detail).build();
        }

        ListWorkspaceExpiryCandidatesResponse toCandidatesResponse() {
            return ListWorkspaceExpiryCandidatesResponse.newBuilder()
                    .setError(error).setErrorDetail(detail).build();
        }
    }

    /**
     * Failure builder and the single telemetry emission site for the
     * seal/query/expiry-candidates RPCs; same one-record contract as
     * workspaceOpFailure (local rejections pass httpAttempted = false).
     */
    private ExpiryOpFailure expiryOpFailure(
            String error, SandboxHttpErrorCategory category, Integer downstreamStatus,
            String endpoint, long durationMs, boolean httpAttempted) {
        if (httpAttempted) {
            emitSandboxHttp("POST", endpoint, downstreamStatus == null ? -1 : downstreamStatus,
                    durationMs, "ERROR", "WORKSPACE_EXPIRY_" + category);
        }
        SandboxErrorDetail.Builder detail = SandboxErrorDetail.newBuilder().setCategory(category);
        if (downstreamStatus != null) {
            detail.setDownstreamHttpStatus(downstreamStatus);
        }
        return new ExpiryOpFailure(error, detail.build());
    }

    private ExpiryOpFailure expiryOpHttpFailure(
            RuntimeException e, String endpoint, long startMs,
            SandboxHttpErrorCategory category, String opName) {
        int status = extractDownstreamHttpStatus(e);
        emitSandboxHttp("POST", endpoint, status, System.currentTimeMillis() - startMs,
                "ERROR", opName.toUpperCase() + "_" + category);
        return new ExpiryOpFailure(nonBlankOr(e, opName + " failed"),
                SandboxErrorDetail.newBuilder().setCategory(category)
                        .setDownstreamHttpStatus(status).build());
    }

    private static String acquireRequestDefect(AcquireWorkspaceRequest request) {
        if (request == null || request.getRunId() == null || request.getRunId().isBlank()) {
            return "runId is required";
        }
        boolean hasId = request.hasKnownWorkspaceId();
        boolean hasGeneration = request.hasKnownWorkspaceGeneration();
        if (hasId != hasGeneration) {
            return "knownWorkspaceId and knownWorkspaceGeneration must be provided together or all absent";
        }
        return null;
    }

    /** Shared failure carrier for the two workspace RPCs (acquire/delete shapes). */
    private static final class WorkspaceOpFailure {
        final String error;
        final SandboxErrorDetail detail;

        WorkspaceOpFailure(String error, SandboxErrorDetail detail) {
            this.error = error;
            this.detail = detail;
        }

        AcquireWorkspaceResponse toAcquireResponse() {
            return AcquireWorkspaceResponse.newBuilder().setError(error).setErrorDetail(detail).build();
        }

        DeleteWorkspaceResponse toDeleteResponse() {
            return DeleteWorkspaceResponse.newBuilder().setError(error).setErrorDetail(detail).build();
        }
    }

    private AcquireWorkspaceResponse acquireFailure(String error, SandboxErrorDetail detail) {
        return AcquireWorkspaceResponse.newBuilder().setError(error).setErrorDetail(detail).build();
    }

    private DeleteWorkspaceResponse deleteFailure(String error, SandboxErrorDetail detail) {
        return DeleteWorkspaceResponse.newBuilder().setError(error).setErrorDetail(detail).build();
    }

    /**
     * Shared failure carrier builder and the single telemetry emission site
     * for the two workspace RPCs. The one-record decision rests on whether a
     * downstream HTTP request was actually attempted, never on the measured
     * duration: a real exchange can complete inside one millisecond tick, so
     * gating on {@code durationMs > 0} would silently drop the one record a
     * fast failed call still owes. Local rejections pass
     * {@code httpAttempted = false} and write no record.
     */
    WorkspaceOpFailure workspaceOpFailure(
            String error, SandboxHttpErrorCategory category, Integer downstreamStatus,
            String endpoint, long durationMs, boolean httpAttempted) {
        if (httpAttempted) {
            emitSandboxHttp("POST", endpoint, downstreamStatus == null ? -1 : downstreamStatus,
                    durationMs, "ERROR", "WORKSPACE_" + category);
        }
        SandboxErrorDetail.Builder detail = SandboxErrorDetail.newBuilder().setCategory(category);
        if (downstreamStatus != null) {
            detail.setDownstreamHttpStatus(downstreamStatus);
        }
        return new WorkspaceOpFailure(error, detail.build());
    }

    private WorkspaceOpFailure workspaceOpHttpFailure(
            RuntimeException e, String endpoint, long startMs,
            SandboxHttpErrorCategory category, String opName) {
        int status = extractDownstreamHttpStatus(e);
        emitSandboxHttp("POST", endpoint, status, System.currentTimeMillis() - startMs,
                "ERROR", opName.toUpperCase() + "_" + category);
        return new WorkspaceOpFailure(nonBlankOr(e, opName + " failed"),
                SandboxErrorDetail.newBuilder().setCategory(category)
                        .setDownstreamHttpStatus(status).build());
    }

    @Override
    public CancelTaskResponse cancelTask(CancelTaskRequest request) {
        String endpoint = sandboxUrl + "/tasks/cancel";
        String defect = cancelRequestDefect(request);
        if (defect != null) {
            return cancelFailure(defect,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT, null);
        }
        // 下发请求体由规范化后的 CancelTaskRequest proto 经共享编解码器序列化；
        // oneof 互斥目标按 hasByTaskId() 二选一写入，reason 为空时按缺省值整键省略。
        CancelTaskRequest.Builder outbound = CancelTaskRequest.newBuilder()
                .setCancelRequestId(request.getCancelRequestId().trim())
                .setReason(request.getReason());
        if (request.hasByTaskId()) {
            outbound.setByTaskId(TaskIdCancelTarget.newBuilder()
                    .setTaskId(request.getByTaskId().getTaskId().trim()));
        } else {
            outbound.setByOperation(OperationCancelTarget.newBuilder()
                    .setOperationId(request.getByOperation().getOperationId().trim())
                    .setRequestFingerprint(request.getByOperation().getRequestFingerprint().trim()));
        }
        ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(outbound.build(), objectMapper);

        long startMs = System.currentTimeMillis();
        try {
            ResponseEntity<JsonNode> response = shortHttpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            int httpStatus = response.getStatusCode().value();
            JsonNode payload = response.getBody();
            // error_detail 由网关按本端分类合成，绝不读沙箱回传的同类键（防伪造）。
            CancelTaskResponse.Builder result = CancelTaskResponse.newBuilder();
            if (payload != null && payload.isObject()) {
                SandboxProtoJsonCodec.mergeFromJson(payload, result, Set.of("errorDetail"));
            }
            // 编解码器对未知枚举值不写入，outcome 保持缺省值时按损坏应答失败关闭。
            CancelOutcome outcome = result.getOutcome();
            if (httpStatus != 200 || payload == null || !payload.isObject()
                    || !result.getError().isBlank()
                    || !validCancelResult(outcome, result.getTaskId(), result.getStatus())) {
                emitSandboxHttp("POST", endpoint, httpStatus, System.currentTimeMillis() - startMs,
                        "ERROR", "CANCEL_TASK_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                return cancelFailure("Invalid cancel response from sandbox",
                        SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED, httpStatus);
            }
            emitSandboxHttp("POST", endpoint, httpStatus, System.currentTimeMillis() - startMs,
                    "OK", null);
            // outcome/taskId/status 由解码器按应答体写入，此处直接以解码结果返回。
            return result.build();
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return cancelHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT);
        } catch (HttpClientErrorException.Conflict e) {
            return cancelHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT);
        } catch (HttpClientErrorException.TooManyRequests e) {
            return cancelHttpFailure(e, endpoint, startMs,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE);
        } catch (HttpClientErrorException e) {
            return cancelHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 404
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED);
        } catch (HttpServerErrorException e) {
            return cancelHttpFailure(e, endpoint, startMs, e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE);
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "CANCEL_TASK_" + detail.getCategory());
            return CancelTaskResponse.newBuilder().setOutcome(CancelOutcome.CANCEL_OUTCOME_UNSPECIFIED)
                    .setError(nonBlankOr(e, "cancelTask transport failure"))
                    .setErrorDetail(detail).build();
        } catch (Exception e) {
            log.error("sandbox.cancelTask.failed: reason={}", e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", "CANCEL_TASK_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
            return cancelFailure(nonBlankOr(e, "cancelTask failed"),
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED, null);
        }
    }

    private static String cancelRequestDefect(CancelTaskRequest request) {
        if (request == null || request.getCancelRequestId().isBlank()) return "cancelRequestId is required";
        if (request.hasByTaskId()) {
            return request.getByTaskId().getTaskId().isBlank() ? "taskId is required" : null;
        }
        if (request.hasByOperation()) {
            String operationId = request.getByOperation().getOperationId().trim();
            String fingerprint = request.getByOperation().getRequestFingerprint().trim();
            if (!operationId.matches("[^:\\s]+:[^:\\s]+:[1-9][0-9]*"))
                return "operationId must identify one attempt";
            // 与创建路径共用同一条严格指纹正则（REQUEST_FINGERPRINT_PATTERN）。
            if (!isValidRequestFingerprint(fingerprint))
                return "requestFingerprint must be lowercase sha256";
            return null;
        }
        return "cancel target is required";
    }

    /**
     * 校验取消应答的业务形态：outcome 必须是合法非缺省分类，且与 taskId/status
     * 的组合一致（业务不存在时不得携带身份；其余分类必须携带稳定 taskId，且
     * status 与分类匹配）。编解码器已把未知枚举值留成缺省值，这里统一按损坏
     * 应答失败关闭。
     */
    private static boolean validCancelResult(CancelOutcome outcome, String taskId, String status) {
        if (outcome == null || outcome == CancelOutcome.CANCEL_OUTCOME_UNSPECIFIED) return false;
        boolean taskIdBlank = taskId == null || taskId.isBlank();
        boolean statusBlank = status == null || status.isBlank();
        if (outcome == CancelOutcome.NOT_FOUND) {
            return taskIdBlank && statusBlank;
        }
        if (taskIdBlank) return false;
        return switch (outcome) {
            // The cancel request keeps its first outcome on replay while current task status advances.
            case CANCEL_INTENT_RECORDED -> "QUEUED".equals(status) || "RUNNING".equals(status)
                    || "SUCCEEDED".equals(status) || "FAILED".equals(status)
                    || "CANCELED".equals(status);
            case CANCELED -> "CANCELED".equals(status);
            case ALREADY_TERMINAL -> "SUCCEEDED".equals(status) || "FAILED".equals(status)
                    || "CANCELED".equals(status);
            default -> false;
        };
    }

    private CancelTaskResponse cancelHttpFailure(RuntimeException e, String endpoint, long startMs,
                                                 SandboxHttpErrorCategory category) {
        int httpStatus = extractDownstreamHttpStatus(e);
        emitSandboxHttp("POST", endpoint, httpStatus, System.currentTimeMillis() - startMs,
                "ERROR", "CANCEL_TASK_" + category.name());
        return cancelFailure(extractDownstreamErrorText(e, "cancelTask rejected by sandbox"),
                category, httpStatus);
    }

    private static CancelTaskResponse cancelFailure(String error, SandboxHttpErrorCategory category,
                                                    Integer httpStatus) {
        SandboxErrorDetail.Builder detail = SandboxErrorDetail.newBuilder().setCategory(category);
        if (httpStatus != null) detail.setDownstreamHttpStatus(httpStatus);
        return CancelTaskResponse.newBuilder().setOutcome(CancelOutcome.CANCEL_OUTCOME_UNSPECIFIED)
                .setError(nonBlankOr(error, "cancelTask failed"))
                .setErrorDetail(detail.build()).build();
    }

    /**
     * 260809-26Q3-stage1-w3 D15 §4.3.1: encode taskId as a single path segment.
     * Mirrors the getTaskByOperationId URL construction pattern (lines ~432-436)
     * to prevent route injection / misrouting when taskId contains '/', '%',
     * spaces, or non-ASCII characters. Returns URI for direct use with
     * RestTemplate#getForEntity(URI, Class).
     *
     * Red line D15 §6.5: status AND result AND telemetry endpoints all use
     * path-segment encoding — bare `sandboxUrl + "/tasks/" + taskId` is forbidden.
     */
    private URI buildTaskStatusEndpoint(String taskId) {
        return UriComponentsBuilder.fromHttpUrl(sandboxUrl)
                .pathSegment("tasks", taskId)
                .build()
                .encode()
                .toUri();
    }

    @Override
    public TaskStatusResponse getTaskStatus(GetTaskStatusRequest request) {
        long startMs = System.currentTimeMillis();
        log.info("sandbox.getTaskStatus: taskId={}", request.getTaskId());
        // 260809-26Q3-stage1-w3 D15 §4.3.1: encode taskId as single path segment.
        // Declared before try so catch blocks can reference the same encoded form
        // for telemetry (D15 red line 6: status AND telemetry一致 encoded).
        URI endpointUri = buildTaskStatusEndpoint(request.getTaskId());
        String endpoint = endpointUri.toASCIIString();
        try {
            long httpStart = System.currentTimeMillis();
            ResponseEntity<JsonNode> response = shortHttpClient.getForEntity(endpointUri, JsonNode.class);
            log.info("sandbox.http: endpoint=GET {}, httpStatus={}, durationMs={}",
                    endpoint, response.getStatusCode().value(), System.currentTimeMillis() - httpStart);
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 5 (Cindy 91490076 #5): do NOT emit OK
            // telemetry before body validation; final emit happens after body shape is
            // classified (success / typed failure).
            int downstreamStatus = response.getStatusCode().value();
            long durationMs = System.currentTimeMillis() - httpStart;

            JsonNode payload = response.getBody();
            if (payload != null && payload.isObject()) {
                // 任务体整体经共享编解码器解码；error_detail 由网关按本端分类合成，
                // 绝不读沙箱回传的同类键（防伪造）。任务体缺 task_id 时回退为调用方
                // 传入的 taskId；但缺少或空白 status 属于损坏响应，必须在发 OK 遥测
                // 之前失败关闭（返回 UNKNOWN + UNSPECIFIED + 实际下游状态码）。
                TaskStatusResponse.Builder result = TaskStatusResponse.newBuilder();
                try {
                    SandboxProtoJsonCodec.mergeFromJson(payload, result, Set.of("errorDetail"));
                } catch (IllegalArgumentException malformed) {
                    log.warn("sandbox.getTaskStatus.malformedBody: taskId={}, httpStatus={}, totalDurationMs={}, error={}",
                            request.getTaskId(), downstreamStatus,
                            System.currentTimeMillis() - startMs, malformed.getMessage());
                    SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .setDownstreamHttpStatus(downstreamStatus)
                            .build();
                    emitSandboxHttp("GET", endpoint, downstreamStatus, durationMs, "ERROR",
                            "GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                    return TaskStatusResponse.newBuilder()
                            .setTaskId(request.getTaskId())
                            .setStatus("UNKNOWN")
                            .setError(nonBlankOr(malformed, "Malformed task status response from sandbox"))
                            .setErrorDetail(detail)
                            .build();
                }
                if (result.getTaskId().isBlank()) {
                    result.setTaskId(request.getTaskId());
                }
                if (result.getStatus().isBlank()) {
                    log.warn("sandbox.getTaskStatus.missingStatus: taskId={}, httpStatus={}, totalDurationMs={}",
                            result.getTaskId(), downstreamStatus, System.currentTimeMillis() - startMs);
                    SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                            .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                            .setDownstreamHttpStatus(downstreamStatus)
                            .build();
                    emitSandboxHttp("GET", endpoint, downstreamStatus, durationMs, "ERROR",
                            "GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                    return TaskStatusResponse.newBuilder()
                            .setTaskId(result.getTaskId())
                            .setStatus("UNKNOWN")
                            .setError("Malformed task status response from sandbox (missing status)")
                            .setErrorDetail(detail)
                            .build();
                }
                emitSandboxHttp("GET", endpoint, downstreamStatus, durationMs, "OK", null);
                log.info("sandbox.getTaskStatus.result: taskId={}, status={}, totalDurationMs={}",
                        result.getTaskId(), result.getStatus(), System.currentTimeMillis() - startMs);
                return result.build();
            } else {
                log.warn("sandbox.getTaskStatus.emptyBody: taskId={}, httpStatus={}, totalDurationMs={}",
                        request.getTaskId(), downstreamStatus, System.currentTimeMillis() - startMs);
                // 260809-26Q3-stage1-w3 D13 MUST-FIX 4 (Cindy 91490076 #4): HTTP success but
                // empty body — malformed response. Use ACTUAL downstream status (could be
                // 200/201/202/204), not hardcoded 200.
                SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                        .setDownstreamHttpStatus(downstreamStatus)
                        .build();
                emitSandboxHttp("GET", endpoint, downstreamStatus, durationMs, "ERROR",
                        "GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                return TaskStatusResponse.newBuilder()
                        .setStatus("UNKNOWN")
                        .setError("Task not available (empty body)")
                        .setErrorDetail(detail)
                        .build();
            }
        } catch (HttpClientErrorException.NotFound e) {
            // 404 special-case preserved for backward compat with TaskStatusResponse.status="UNKNOWN".
            // D13 v2 修订 3: this is NOT authoritative absence for an operationId — only
            // getTaskByOperationId (with found=false + blank error + absent detail) can express
            // that. Here we surface NOT_FOUND + downstream_http_status=404 so downstream can
            // machine-recognize the difference between "task resource doesn't exist" and
            // "sandbox was unreachable".
            log.info("sandbox.getTaskStatus.notFound: taskId={}, totalDurationMs={}",
                    request.getTaskId(), System.currentTimeMillis() - startMs);
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 5 (Cindy 91490076 #5): 404 is a typed
            // failure (task resource doesn't exist) — emit ERROR + frozen category, not OK.
            emitSandboxHttp("GET", endpoint, 404,
                    System.currentTimeMillis() - startMs, "ERROR",
                    "GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND");
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND)
                    .setDownstreamHttpStatus(404)
                    .build();
            return TaskStatusResponse.newBuilder()
                    .setStatus("UNKNOWN")
                    .setError("Task not found")
                    .setErrorDetail(detail)
                    .build();
        } catch (HttpClientErrorException.TooManyRequests e) {
            return buildStatusFailureResponse(e, request.getTaskId(),
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                    "getTaskStatus.overloaded", startMs);
        } catch (HttpClientErrorException e) {
            // 401/403/other 4xx: UNSPECIFIED, not INVALID_ARGUMENT (Cindy 4b89c2d6 #4).
            // BadRequest/UnprocessableEntity would normally be INVALID_ARGUMENT, but task
            // status lookups are GET-by-id; a 400 from this endpoint typically means malformed
            // taskId rather than invalid request body — still surface as INVALID_ARGUMENT
            // since that's the closest semantic match for the caller.
            SandboxHttpErrorCategory category = (e instanceof HttpClientErrorException.BadRequest
                    || e instanceof HttpClientErrorException.UnprocessableEntity)
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED;
            return buildStatusFailureResponse(e, request.getTaskId(), category,
                    "getTaskStatus.httpClientError", startMs);
        } catch (HttpServerErrorException e) {
            SandboxHttpErrorCategory category = e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE;
            return buildStatusFailureResponse(e, request.getTaskId(), category,
                    "getTaskStatus.serverError", startMs);
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            String text = nonBlankOr(e, "getTaskStatus transport failure");
            log.warn("sandbox.getTaskStatus.transportFailure: taskId={}, category={}, totalDurationMs={}, error={}",
                    request.getTaskId(), detail.getCategory().name(),
                    System.currentTimeMillis() - startMs, text, e);
            emitSandboxHttp("GET", endpoint, -1,
                    System.currentTimeMillis() - startMs, "ERROR",
                    "GET_STATUS_" + detail.getCategory());
            return TaskStatusResponse.newBuilder()
                    .setStatus("UNKNOWN")
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        } catch (Exception e) {
            log.error("sandbox.getTaskStatus.failed: taskId={}, totalDurationMs={}, error={}",
                    request.getTaskId(), System.currentTimeMillis() - startMs, e.getMessage(), e);
            emitSandboxHttp("GET", endpoint, -1,
                    System.currentTimeMillis() - startMs, "ERROR", "GET_STATUS_FAILED");
            String text = nonBlankOr(e, "getTaskStatus failed");
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                    .build();
            return TaskStatusResponse.newBuilder()
                    .setStatus("UNKNOWN")
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        }
    }

    private TaskStatusResponse buildStatusFailureResponse(
            RuntimeException e, String taskId, SandboxHttpErrorCategory category,
            String logKey, long startMs
    ) {
        int statusCode = extractDownstreamHttpStatus(e);
        String text = extractDownstreamErrorText(e, "getTaskStatus rejected by sandbox");
        log.warn("sandbox.{}: taskId={}, httpStatus={}, category={}, totalDurationMs={}, error={}",
                logKey, taskId, statusCode, category.name(),
                System.currentTimeMillis() - startMs, text, e);
        // 260809-26Q3-stage1-w3 D15 §4.3.1: helper-side URL also encoded.
        emitSandboxHttp("GET", buildTaskStatusEndpoint(taskId).toASCIIString(), statusCode,
                System.currentTimeMillis() - startMs, "ERROR",
                "GET_STATUS_" + category.name());
        SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                .setCategory(category)
                .setDownstreamHttpStatus(statusCode)
                .build();
        return TaskStatusResponse.newBuilder()
                .setStatus("UNKNOWN")
                .setError(text)
                .setErrorDetail(detail)
                .build();
    }

    /**
     * 取结果只发一次 GET /tasks/{id}（长客户端）。
     * 该端点返回完整 Task（含 status、error、result），所以不需要"短客户端
     * 前置状态查询 + 长客户端取结果"的双重往返；Java 调用方
     * （PythonSandboxJobPort.queryByTaskId / PythonSandboxJobRunnerAdapter.fetchResult）
     * 本来就各自先查过一次状态，网关内的前置查询与它们重复。分支语义：
     *   - 404：任务资源不存在 → NOT_FOUND + 404，status="UNKNOWN"、taskId 保留。
     *   - 非终态（QUEUED/RUNNING 等）：status 原样、error="Result not available
     *     (Task <status>)"、无 errorDetail、不取结果。
     *   - 终态且任务体带 result：result 子对象一次解码进 TaskResultResponse
     *     （task_id/status/error/error_detail 四个字段由外层任务体或网关合成，
     *     不读 result 内的同名键）。
     *   - 终态但任务体没有 result：沙箱侧持久化结果丢失或内部故障。对外改报
     *     status="UNKNOWN"（与空应答体、HTTP 失败分支的形态一致），error 保留
     *     任务体诊断文本（空白时补固定说明），errorDetail=DOWNSTREAM_FAILURE 且
     *     不带 downstream_http_status（沙箱已 200 应答，没有可归类的下游状态码）。
     *     绝不能把原始终态（如 FAILED）原样回传——调用方按终态+失败文本会把它
     *     当成普通脚本失败，掩盖内部结果丢失故障。
     *   - 2xx 但体为空：损坏应答 → UNSPECIFIED + 实际状态码。
     */
    @Override
    public TaskResultResponse getTaskResult(GetTaskResultRequest request) {
        long startMs = System.currentTimeMillis();
        log.info("sandbox.getTaskResult: taskId={}", request.getTaskId());
        // 260809-26Q3-stage1-w3 D15 §4.3.1: encode taskId as a single path segment.
        // Declared before try so all catch blocks reference the same encoded form for
        // telemetry (D15 red line 6: status AND telemetry一致 encoded).
        URI endpointUri = buildTaskStatusEndpoint(request.getTaskId());
        String endpoint = endpointUri.toASCIIString();
        try {
            long httpStart = System.currentTimeMillis();
            ResponseEntity<JsonNode> response = longHttpClient.getForEntity(endpointUri, JsonNode.class);
            int downstreamStatus = response.getStatusCode().value();
            long resultDurationMs = System.currentTimeMillis() - httpStart;
            log.info("sandbox.http: endpoint=GET {}, httpStatus={}, durationMs={}",
                    endpoint, downstreamStatus, resultDurationMs);
            // 260809-26Q3-stage1-w3 D13 MUST-FIX 5 (Cindy 91490076 #5): final telemetry
            // AFTER body shape classification, not before.
            if (response.getBody() == null || !response.getBody().isObject()) {
                // HTTP success but empty body — malformed response (cannot even read the
                // status). UNSPECIFIED with the ACTUAL downstream status (could be
                // 200/201/202/204), fail closed with non-blank error.
                SandboxErrorDetail emptyDetail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                        .setDownstreamHttpStatus(downstreamStatus)
                        .build();
                emitSandboxHttp("GET", endpoint, downstreamStatus, resultDurationMs, "ERROR",
                        "GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED");
                log.warn("sandbox.getTaskResult.emptyBody: taskId={}, httpStatus={}, totalDurationMs={}",
                        request.getTaskId(), downstreamStatus, System.currentTimeMillis() - startMs);
                return TaskResultResponse.newBuilder()
                        .setTaskId(request.getTaskId())
                        .setStatus("UNKNOWN")
                        .setError("Result body empty (downstream returned "
                                + downstreamStatus + " for task)")
                        .setErrorDetail(emptyDetail)
                        .build();
            }
            JsonNode task = response.getBody();
            String status = nonBlankOr(SandboxProtoJsonCodec.textField(task, "status"), "");
            String taskError = SandboxProtoJsonCodec.textField(task, "error");
            if (!isResultBearingTerminal(status)) {
                // 非终态：结果尚未产生。status 原样回传，error 提示未就绪，不取结果
                // （无 errorDetail——这不是故障）。
                log.info("sandbox.getTaskResult.notReady: taskId={}, status={}, totalDurationMs={}",
                        request.getTaskId(), status, System.currentTimeMillis() - startMs);
                emitSandboxHttp("GET", endpoint, downstreamStatus, resultDurationMs, "OK", null);
                return TaskResultResponse.newBuilder()
                        .setTaskId(request.getTaskId())
                        .setStatus(status)
                        .setError("Result not available (Task " + status + ")")
                        .build();
            }
            JsonNode resultNode = task.get("result");
            if (resultNode == null || resultNode.isNull() || !resultNode.isObject()) {
                // 终态但任务体没有持久化结果（结果丢失或沙箱内部故障）。对外改报
                // status="UNKNOWN"，让调用方的终态校验按"结果丢失"失败关闭，而不是
                // 把本响应误判成普通的脚本终态失败；error 保留任务体诊断文本，
                // DOWNSTREAM_FAILURE 且不带 downstream_http_status（沙箱已经 200 应答，
                // 没有可归类的下游状态码）。
                SandboxErrorDetail missingDetail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE)
                        .build();
                emitSandboxHttp("GET", endpoint, downstreamStatus, resultDurationMs, "ERROR",
                        "GET_RESULT_" + missingDetail.getCategory());
                log.warn("sandbox.getTaskResult.terminalWithoutResult: taskId={}, status={}, totalDurationMs={}",
                        request.getTaskId(), status, System.currentTimeMillis() - startMs);
                String errorText = nonBlankOr(taskError,
                        "Task " + status + " without persisted result");
                return TaskResultResponse.newBuilder()
                        .setTaskId(request.getTaskId())
                        .setStatus("UNKNOWN")
                        .setError(errorText)
                        .setErrorDetail(missingDetail)
                        .build();
            }
            TaskResultResponse.Builder builder = TaskResultResponse.newBuilder()
                    .setTaskId(request.getTaskId())
                    .setStatus(status);
            // 先解码并校验 result 子对象，再记录终态日志与 OK 遥测：task_id/status/
            // error/error_detail 由外层任务体或网关合成，不读 result 内的同名键；
            // 若数值字段非法或超出目标整型范围，编解码器抛出异常，此处直接按损坏响应
            // 返回 UNKNOWN + UNSPECIFIED + 实际下游状态码，绝不把坏数据补成有效终态。
            try {
                SandboxProtoJsonCodec.mergeFromJson(resultNode, builder,
                        Set.of("taskId", "status", "error", "errorDetail"));
            } catch (IllegalArgumentException malformed) {
                SandboxErrorDetail malformedDetail = SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                        .setDownstreamHttpStatus(downstreamStatus)
                        .build();
                emitSandboxHttp("GET", endpoint, downstreamStatus, resultDurationMs, "ERROR",
                        "GET_RESULT_" + malformedDetail.getCategory());
                log.warn("sandbox.getTaskResult.malformedResult: taskId={}, status={}, httpStatus={}, totalDurationMs={}, error={}",
                        request.getTaskId(), status, downstreamStatus,
                        System.currentTimeMillis() - startMs, malformed.getMessage());
                return TaskResultResponse.newBuilder()
                        .setTaskId(request.getTaskId())
                        .setStatus("UNKNOWN")
                        .setError(nonBlankOr(malformed, "Malformed task result from sandbox"))
                        .setErrorDetail(malformedDetail)
                        .build();
            }
            if (taskError != null && !taskError.isBlank()) {
                builder.setError(taskError);
            }
            int stdoutLen = builder.getStdout().length();
            int stderrLen = builder.getStderr().length();
            Map<String, Object> timingFields = extractTimingFields(resultNode);
            log.info("sandbox.getTaskResult.terminal: taskId={}, status={}, exitCode={}, stdoutLen={}, stderrLen={}, "
                            + "envLoadMs={}, codeExecMs={}, artifactCollectMs={}, totalDurationMs={}",
                    request.getTaskId(), status, builder.getExitCode(), stdoutLen, stderrLen,
                    timingFields.getOrDefault("env_load_ms", "-"),
                    timingFields.getOrDefault("code_exec_ms", "-"),
                    timingFields.getOrDefault("artifact_collect_ms", "-"),
                    System.currentTimeMillis() - startMs);
            emitSandboxResultTiming(request.getTaskId(), resultNode, resultDurationMs);
            emitSandboxHttp("GET", endpoint, downstreamStatus, resultDurationMs, "OK", null);
            return builder.build();
        } catch (HttpClientErrorException.Conflict e) {
            return buildResultFailureResponse(e, request.getTaskId(),
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT,
                    "getTaskResult.conflict", startMs);
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return buildResultFailureResponse(e, request.getTaskId(),
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    "getTaskResult.invalidArgument", startMs);
        } catch (HttpClientErrorException.NotFound e) {
            return buildResultFailureResponse(e, request.getTaskId(),
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND,
                    "getTaskResult.notFound", startMs);
        } catch (HttpClientErrorException.TooManyRequests e) {
            return buildResultFailureResponse(e, request.getTaskId(),
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                    "getTaskResult.overloaded", startMs);
        } catch (HttpClientErrorException e) {
            // 401/403/other 4xx: UNSPECIFIED, not INVALID_ARGUMENT (Cindy 4b89c2d6 #4).
            return buildResultFailureResponse(e, request.getTaskId(),
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                    "getTaskResult.httpClientError", startMs);
        } catch (HttpServerErrorException e) {
            SandboxHttpErrorCategory category = e.getStatusCode().value() == 503
                    ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                    : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE;
            return buildResultFailureResponse(e, request.getTaskId(), category,
                    "getTaskResult.serverError", startMs);
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            String text = nonBlankOr(e, "getTaskResult transport failure");
            log.warn("sandbox.getTaskResult.transportFailure: taskId={}, category={}, totalDurationMs={}, error={}",
                    request.getTaskId(), detail.getCategory().name(),
                    System.currentTimeMillis() - startMs, text, e);
            emitSandboxHttp("GET", endpoint, -1,
                    System.currentTimeMillis() - startMs, "ERROR",
                    "GET_RESULT_" + detail.getCategory());
            return TaskResultResponse.newBuilder()
                    .setTaskId(request.getTaskId())
                    .setStatus("UNKNOWN")
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        } catch (Exception e) {
            log.error("sandbox.getTaskResult.failed: taskId={}, totalDurationMs={}, error={}",
                    request.getTaskId(), System.currentTimeMillis() - startMs, e.getMessage(), e);
            emitSandboxHttp("GET", endpoint, -1,
                    System.currentTimeMillis() - startMs, "ERROR", "GET_RESULT_FAILED");
            String text = nonBlankOr(e, "getTaskResult failed");
            SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                    .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED)
                    .build();
            return TaskResultResponse.newBuilder()
                    .setTaskId(request.getTaskId())
                    .setStatus("UNKNOWN")
                    .setError(text)
                    .setErrorDetail(detail)
                    .build();
        }
    }

    /**
     * 单次往返下，这条唯一调用的失败（HTTP 4xx/5xx）等同于旧链路里
     * "前置状态查询失败"的对外形态——taskId 保留、status="UNKNOWN"、error
     * 非空、typed detail 带实际下游状态码。调用方（SandboxTerminalResultValidator）
     * 按 status 与它已知终态不一致即按"结果丢失"失败关闭，行为不变。
     */
    private TaskResultResponse buildResultFailureResponse(
            RuntimeException e, String taskId, SandboxHttpErrorCategory category,
            String logKey, long startMs
    ) {
        int statusCode = extractDownstreamHttpStatus(e);
        String text = extractDownstreamErrorText(e, "getTaskResult rejected by sandbox");
        log.warn("sandbox.{}: taskId={}, httpStatus={}, category={}, totalDurationMs={}, error={}",
                logKey, taskId, statusCode, category.name(),
                System.currentTimeMillis() - startMs, text, e);
        // 260809-26Q3-stage1-w3 D15 §4.3.1: helper-side URL also encoded.
        emitSandboxHttp("GET", buildTaskStatusEndpoint(taskId).toASCIIString(), statusCode,
                System.currentTimeMillis() - startMs, "ERROR",
                "GET_RESULT_" + category.name());
        SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                .setCategory(category)
                .setDownstreamHttpStatus(statusCode)
                .build();
        return TaskResultResponse.newBuilder()
                .setTaskId(taskId)
                .setStatus("UNKNOWN")
                .setError(text)
                .setErrorDetail(detail)
                .build();
    }

    private static boolean isResultBearingTerminal(String status) {
        return "SUCCEEDED".equals(status) || "FAILED".equals(status) || "CANCELED".equals(status);
    }

    private void emitSandboxResultTiming(String taskId, JsonNode resultNode, long durationMs) {
        Map<String, Object> timingFields = extractTimingFields(resultNode);
        if (timingFields.isEmpty()) {
            return;
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("eventType", "sandbox_result_timing");
        fields.put("taskId", taskId);
        fields.put("durationMs", durationMs);
        fields.put("exitCode", resultNode == null ? -1 : resultNode.path("exit_code").asInt(0));
        fields.putAll(timingFields);
        emitSandboxDebug(fields);
    }

    /**
     * 从终态 result 子对象里提取沙箱运行阶段的耗时观测（artifacts.timings 自由
     * 映射字段，仅日志/诊断用途，不进 proto 应答）。数字按 JSON 原有精度保留
     * （整型保持整型），文本数字解析为数值，解析失败丢弃。
     */
    static Map<String, Object> extractTimingFields(JsonNode resultNode) {
        Map<String, Object> fields = new LinkedHashMap<>();
        if (resultNode == null || !resultNode.isObject()) {
            return fields;
        }
        JsonNode artifacts = resultNode.get("artifacts");
        if (artifacts == null || !artifacts.isObject()) {
            return fields;
        }
        JsonNode timings = artifacts.get("timings");
        if (timings == null || !timings.isObject()) {
            return fields;
        }

        putTimingAlias(fields, timings, "env_load_ms", "workspace_prepare_ms");
        putTimingAlias(fields, timings, "code_exec_ms", "script_run_ms");
        putTimingAlias(fields, timings, "artifact_collect_ms", "workspace_cleanup_ms");

        putTiming(fields, timings, "queue_wait_ms");
        putTiming(fields, timings, "container_create_ms");
        putTiming(fields, timings, "workspace_prepare_ms");
        putTiming(fields, timings, "script_run_ms");
        putTiming(fields, timings, "workspace_cleanup_ms");
        putTiming(fields, timings, "total_runner_ms");
        putTiming(fields, timings, "total_duration_ms");
        return fields;
    }

    private static void putTimingAlias(Map<String, Object> fields, JsonNode timings, String preferred, String fallback) {
        Object value = timingValue(timings, preferred);
        if (value == null) {
            value = timingValue(timings, fallback);
        }
        if (value != null) {
            fields.put(preferred, value);
        }
    }

    private static void putTiming(Map<String, Object> fields, JsonNode timings, String key) {
        Object value = timingValue(timings, key);
        if (value != null) {
            fields.put(key, value);
        }
    }

    private static Object timingValue(JsonNode timings, String key) {
        JsonNode value = timings.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            // 按 JSON 原有精度保留：整型节点保持整型，长整型保持长整型，其余按浮点。
            if (value.isInt()) {
                return value.intValue();
            }
            if (value.isLong()) {
                return value.longValue();
            }
            return value.doubleValue();
        }
        if (value.isTextual() && !value.asText().isBlank()) {
            try {
                return Long.parseLong(value.asText());
            } catch (NumberFormatException ignoredLong) {
                try {
                    return Double.parseDouble(value.asText());
                } catch (NumberFormatException ignoredDouble) {
                    return null;
                }
            }
        }
        return null;
    }

    private void emitSandboxHttp(String method,
                                 String endpoint,
                                 int httpStatus,
                                 long durationMs,
                                 String status,
                                 String errorCategory) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("eventType", "sandbox_http");
        fields.put("method", method);
        fields.put("endpoint", endpoint);
        fields.put("httpStatus", httpStatus);
        fields.put("durationMs", durationMs);
        fields.put("status", status);
        if (errorCategory != null && !errorCategory.isBlank()) {
            fields.put("errorCategory", errorCategory);
        }
        emitSandboxDebug(fields);
    }

    private void emitSandboxDebug(Map<String, Object> fields) {
        try {
            RpcContext context = RpcContext.getServiceContext();
            if (context == null) {
                return;
            }
            String sessionDir = context.getAttachment(DebugObservabilityRpcKeys.SESSION_DIR);
            if (sessionDir == null || sessionDir.isBlank()) {
                return;
            }
            DebugObservabilityJsonlAppender.append(
                    Path.of(sessionDir),
                    context.getAttachment(DebugObservabilityRpcKeys.RUN_ID),
                    context.getAttachment(DebugObservabilityRpcKeys.SESSION_ID),
                    "pythonSandboxGatewayService",
                    objectMapper,
                    fields
            );
        } catch (Exception ignored) {
            // debug path must not affect gateway RPC
        }
    }

    // ==================================================================
    // 平台 01 子项 A：受控单文件接口（列表/分块读/分块写/替换/删除/检索/技能摘要）
    //
    // 10 个 RPC 把请求经 SandboxProtoJsonCodec 转成 snake_case JSON，POST 到沙箱
    // 服务的 /workspace-files/* 路由，再把 HTTP 200 应答体（含业务错误 error 对象）
    // 合并回对应 proto 回复。HTTP 客户端按方案 4.3 固定分档，复用既有三档 bean：
    //   - short（10 秒）：listSandboxFiles / readSandboxFileChunk /
    //     writeSandboxFileChunk / abortSandboxFileWrite
    //   - workspace（120 秒）：beginSandboxFileWrite / finishSandboxFileWrite /
    //     replaceSandboxFileText / deleteSandboxFile
    //   - archive（600 秒）：searchSandboxFiles / getSkillCatalogDigest
    // 不使用无超时的默认客户端。
    //
    // 错误模型：沙箱业务拒绝以 HTTP 200 + {"error":{"code","message","retryable"}}
    // 返回，codec 直接写入回复的 error 字段（retryable 原样透传）；连接失败、超时、
    // 5xx 等传输/系统故障由网关按既有 SandboxErrorDetail 类别归类，再合成
    // reply.error（retryable=true，错误码 SANDBOX_UNAVAILABLE / SANDBOX_TIMEOUT /
    // SANDBOX_OVERLOADED / DOWNSTREAM_FAILURE），不伪装成沙箱业务错误码。
    // root / inputRoot 的取值与一致性只由沙箱服务校验，网关原样透传。
    // ==================================================================

    static final String FILE_ERROR_INVALID_ARGUMENT = "INVALID_ARGUMENT";
    static final String FILE_ERROR_CONFLICT = "CONFLICT";
    static final String FILE_ERROR_NOT_FOUND = "NOT_FOUND";
    static final String FILE_ERROR_DOWNSTREAM_FAILURE = "DOWNSTREAM_FAILURE";
    static final String FILE_ERROR_SANDBOX_UNAVAILABLE = "SANDBOX_UNAVAILABLE";
    static final String FILE_ERROR_SANDBOX_TIMEOUT = "SANDBOX_TIMEOUT";
    static final String FILE_ERROR_SANDBOX_OVERLOADED = "SANDBOX_OVERLOADED";

    @Override
    public ListSandboxFilesReply listSandboxFiles(ListSandboxFilesRequest request) {
        if (request == null) {
            return ListSandboxFilesReply.newBuilder()
                    .setError(fileLocalInvalidArgument("listSandboxFiles rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(shortHttpClient, "/workspace-files/list",
                "listSandboxFiles", "FILE_LIST", request,
                payload -> {
                    ListSandboxFilesReply.Builder builder = ListSandboxFilesReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> ListSandboxFilesReply.newBuilder().setError(error).build());
    }

    @Override
    public ReadSandboxFileChunkReply readSandboxFileChunk(ReadSandboxFileChunkRequest request) {
        if (request == null) {
            return ReadSandboxFileChunkReply.newBuilder()
                    .setError(fileLocalInvalidArgument("readSandboxFileChunk rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(shortHttpClient, "/workspace-files/read",
                "readSandboxFileChunk", "FILE_READ", request,
                payload -> {
                    ReadSandboxFileChunkReply.Builder builder = ReadSandboxFileChunkReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> ReadSandboxFileChunkReply.newBuilder().setError(error).build());
    }

    @Override
    public BeginSandboxFileWriteReply beginSandboxFileWrite(BeginSandboxFileWriteRequest request) {
        if (request == null) {
            return BeginSandboxFileWriteReply.newBuilder()
                    .setError(fileLocalInvalidArgument("beginSandboxFileWrite rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(workspaceHttpClient, "/workspace-files/write/begin",
                "beginSandboxFileWrite", "FILE_WRITE_BEGIN", request,
                payload -> {
                    BeginSandboxFileWriteReply.Builder builder = BeginSandboxFileWriteReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> BeginSandboxFileWriteReply.newBuilder().setError(error).build());
    }

    @Override
    public WriteSandboxFileChunkReply writeSandboxFileChunk(WriteSandboxFileChunkRequest request) {
        if (request == null) {
            return WriteSandboxFileChunkReply.newBuilder()
                    .setError(fileLocalInvalidArgument("writeSandboxFileChunk rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(shortHttpClient, "/workspace-files/write/chunk",
                "writeSandboxFileChunk", "FILE_WRITE_CHUNK", request,
                payload -> {
                    WriteSandboxFileChunkReply.Builder builder = WriteSandboxFileChunkReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> WriteSandboxFileChunkReply.newBuilder().setError(error).build());
    }

    @Override
    public FinishSandboxFileWriteReply finishSandboxFileWrite(FinishSandboxFileWriteRequest request) {
        if (request == null) {
            return FinishSandboxFileWriteReply.newBuilder()
                    .setError(fileLocalInvalidArgument("finishSandboxFileWrite rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(workspaceHttpClient, "/workspace-files/write/finish",
                "finishSandboxFileWrite", "FILE_WRITE_FINISH", request,
                payload -> {
                    FinishSandboxFileWriteReply.Builder builder = FinishSandboxFileWriteReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> FinishSandboxFileWriteReply.newBuilder().setError(error).build());
    }

    @Override
    public AbortSandboxFileWriteReply abortSandboxFileWrite(AbortSandboxFileWriteRequest request) {
        if (request == null) {
            return AbortSandboxFileWriteReply.newBuilder()
                    .setError(fileLocalInvalidArgument("abortSandboxFileWrite rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(shortHttpClient, "/workspace-files/write/abort",
                "abortSandboxFileWrite", "FILE_WRITE_ABORT", request,
                payload -> {
                    AbortSandboxFileWriteReply.Builder builder = AbortSandboxFileWriteReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> AbortSandboxFileWriteReply.newBuilder().setError(error).build());
    }

    @Override
    public ReplaceSandboxFileTextReply replaceSandboxFileText(ReplaceSandboxFileTextRequest request) {
        if (request == null) {
            return ReplaceSandboxFileTextReply.newBuilder()
                    .setError(fileLocalInvalidArgument("replaceSandboxFileText rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(workspaceHttpClient, "/workspace-files/replace",
                "replaceSandboxFileText", "FILE_REPLACE", request,
                payload -> {
                    ReplaceSandboxFileTextReply.Builder builder = ReplaceSandboxFileTextReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> ReplaceSandboxFileTextReply.newBuilder().setError(error).build());
    }

    @Override
    public DeleteSandboxFileReply deleteSandboxFile(DeleteSandboxFileRequest request) {
        if (request == null) {
            return DeleteSandboxFileReply.newBuilder()
                    .setError(fileLocalInvalidArgument("deleteSandboxFile rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(workspaceHttpClient, "/workspace-files/delete",
                "deleteSandboxFile", "FILE_DELETE", request,
                payload -> {
                    DeleteSandboxFileReply.Builder builder = DeleteSandboxFileReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> DeleteSandboxFileReply.newBuilder().setError(error).build());
    }

    @Override
    public SearchSandboxFilesReply searchSandboxFiles(SearchSandboxFilesRequest request) {
        if (request == null) {
            return SearchSandboxFilesReply.newBuilder()
                    .setError(fileLocalInvalidArgument("searchSandboxFiles rejected: request is required"))
                    .build();
        }
        return postSandboxFileJson(archiveHttpClient, "/workspace-files/search",
                "searchSandboxFiles", "FILE_SEARCH", request,
                payload -> {
                    SearchSandboxFilesReply.Builder builder = SearchSandboxFilesReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> SearchSandboxFilesReply.newBuilder().setError(error).build());
    }

    @Override
    public GetSkillCatalogDigestReply getSkillCatalogDigest(GetSkillCatalogDigestRequest request) {
        if (request == null) {
            request = GetSkillCatalogDigestRequest.getDefaultInstance();
        }
        return postSandboxFileJson(archiveHttpClient, "/workspace-files/skill-catalog-digest",
                "getSkillCatalogDigest", "FILE_SKILL_DIGEST", request,
                payload -> {
                    GetSkillCatalogDigestReply.Builder builder = GetSkillCatalogDigestReply.newBuilder();
                    SandboxProtoJsonCodec.mergeFromJson(payload, builder);
                    return builder.build();
                },
                error -> GetSkillCatalogDigestReply.newBuilder().setError(error).build());
    }

    private static SandboxFileError fileLocalInvalidArgument(String message) {
        return SandboxFileError.newBuilder()
                .setCode(FILE_ERROR_INVALID_ARGUMENT)
                .setMessage(message)
                .setRetryable(false)
                .build();
    }

    /**
     * 把传输/系统故障的既有 SandboxErrorDetail 类别翻译成 proto 回复的稳定错误码。
     * 所有传输类故障都带 retryable=true（与沙箱业务拒绝的 retryable 语义区分），
     * 错误码刻意不使用任何沙箱业务错误码（如 PATH_TRAVERSAL、WORKSPACE_BUSY）。
     */
    static SandboxFileError fileTransportError(SandboxHttpErrorCategory category, String message) {
        String code;
        if (category == SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_GATEWAY_TIMEOUT) {
            code = FILE_ERROR_SANDBOX_TIMEOUT;
        } else if (category
                == SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE) {
            code = FILE_ERROR_SANDBOX_OVERLOADED;
        } else if (category == SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_TRANSPORT_FAILURE) {
            code = FILE_ERROR_SANDBOX_UNAVAILABLE;
        } else {
            code = FILE_ERROR_DOWNSTREAM_FAILURE;
        }
        return SandboxFileError.newBuilder()
                .setCode(code)
                .setMessage(nonBlankOr(message, "sandbox transport failure"))
                .setRetryable(true)
                .build();
    }

    /**
     * 单文件接口的统一 HTTP 调用：按指定客户端 POST snake_case JSON，把成功应答
     * 交给 successDecoder（HTTP 200 且是 JSON 对象），把业务错误原样保留在
     * successDecoder 解码出的 reply.error 中；传输/HTTP 故障由 failureMapper
     * 合成 reply.error。只在这里发一次 telemetry 记录。
     */
    private <R> R postSandboxFileJson(
            RestTemplate httpClient,
            String route,
            String opName,
            String telemetryPrefix,
            Message request,
            Function<JsonNode, R> successDecoder,
            Function<SandboxFileError, R> failureMapper) {
        String endpoint = sandboxUrl + route;
        long startMs = System.currentTimeMillis();
        int httpStatus;
        long durationMs;
        JsonNode payload;
        try {
            ObjectNode outboundJson = SandboxProtoJsonCodec.toJson(request, objectMapper);
            ResponseEntity<JsonNode> response = httpClient.postForEntity(
                    endpoint, outboundJson, JsonNode.class);
            httpStatus = response.getStatusCode().value();
            durationMs = System.currentTimeMillis() - startMs;
            payload = response.getBody();
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.UnprocessableEntity e) {
            return fileHttpFailure(e, endpoint, startMs, telemetryPrefix, opName,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                    FILE_ERROR_INVALID_ARGUMENT, false, failureMapper);
        } catch (HttpClientErrorException.Conflict e) {
            return fileHttpFailure(e, endpoint, startMs, telemetryPrefix, opName,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT,
                    FILE_ERROR_CONFLICT, false, failureMapper);
        } catch (HttpClientErrorException.NotFound e) {
            return fileHttpFailure(e, endpoint, startMs, telemetryPrefix, opName,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND,
                    FILE_ERROR_NOT_FOUND, false, failureMapper);
        } catch (HttpClientErrorException e) {
            return fileHttpFailure(e, endpoint, startMs, telemetryPrefix, opName,
                    SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                    FILE_ERROR_DOWNSTREAM_FAILURE, false, failureMapper);
        } catch (HttpServerErrorException e) {
            boolean overloaded = e.getStatusCode().value() == 503;
            return fileHttpFailure(e, endpoint, startMs, telemetryPrefix, opName,
                    overloaded
                            ? SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE
                            : SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                    overloaded ? FILE_ERROR_SANDBOX_OVERLOADED : FILE_ERROR_DOWNSTREAM_FAILURE,
                    true, failureMapper);
        } catch (ResourceAccessException e) {
            SandboxErrorDetail detail = buildTransportErrorDetail(e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", telemetryPrefix + "_" + detail.getCategory());
            String message = nonBlankOr(e, opName + " transport failure");
            log.warn("sandbox.{}: transport failure, category={}, error={}",
                    opName, detail.getCategory(), message);
            return failureMapper.apply(fileTransportError(detail.getCategory(), message));
        } catch (RestClientException e) {
            // 其他 RestTemplate 层级故障（例如 200 应答体无法按 JSON 解析）：
            // 属于下游应答损坏，按可重试的 DOWNSTREAM_FAILURE 返回，不误报业务错误。
            log.error("sandbox.{}: malformed response, endpoint=POST {}, error={}",
                    opName, endpoint, e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", telemetryPrefix + "_UNSPECIFIED");
            return failureMapper.apply(SandboxFileError.newBuilder()
                    .setCode(FILE_ERROR_DOWNSTREAM_FAILURE)
                    .setMessage("Malformed " + opName + " response from sandbox")
                    .setRetryable(true)
                    .build());
        } catch (Exception e) {
            log.error("sandbox.{}: request failed, endpoint=POST {}, error={}",
                    opName, endpoint, e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, -1, System.currentTimeMillis() - startMs,
                    "ERROR", telemetryPrefix + "_UNSPECIFIED");
            return failureMapper.apply(SandboxFileError.newBuilder()
                    .setCode(FILE_ERROR_DOWNSTREAM_FAILURE)
                    .setMessage(nonBlankOr(e, opName + " failed"))
                    .setRetryable(false)
                    .build());
        }
        if (httpStatus != 200 || payload == null || !payload.isObject()) {
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "ERROR",
                    telemetryPrefix + "_UNSPECIFIED");
            log.warn("sandbox.{}: invalid response, endpoint=POST {}, httpStatus={}",
                    opName, endpoint, httpStatus);
            return failureMapper.apply(SandboxFileError.newBuilder()
                    .setCode(FILE_ERROR_DOWNSTREAM_FAILURE)
                    .setMessage("Invalid " + opName + " response from sandbox")
                    .setRetryable(true)
                    .build());
        }
        R reply;
        try {
            reply = successDecoder.apply(payload);
        } catch (Exception e) {
            log.error("sandbox.{}: malformed response, endpoint=POST {}, error={}",
                    opName, endpoint, e.getMessage(), e);
            emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "ERROR",
                    telemetryPrefix + "_UNSPECIFIED");
            return failureMapper.apply(SandboxFileError.newBuilder()
                    .setCode(FILE_ERROR_DOWNSTREAM_FAILURE)
                    .setMessage("Malformed " + opName + " response from sandbox")
                    .setRetryable(true)
                    .build());
        }
        emitSandboxHttp("POST", endpoint, httpStatus, durationMs, "OK", null);
        log.info("sandbox.{}: endpoint=POST {}, httpStatus={}, durationMs={}",
                opName, endpoint, httpStatus, durationMs);
        return reply;
    }

    private <R> R fileHttpFailure(
            RuntimeException e,
            String endpoint,
            long startMs,
            String telemetryPrefix,
            String opName,
            SandboxHttpErrorCategory category,
            String errorCode,
            boolean retryable,
            Function<SandboxFileError, R> failureMapper) {
        int status = extractDownstreamHttpStatus(e);
        SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                .setCategory(category)
                .setDownstreamHttpStatus(status)
                .build();
        emitSandboxHttp("POST", endpoint, status, System.currentTimeMillis() - startMs,
                "ERROR", telemetryPrefix + "_" + detail.getCategory());
        log.warn("sandbox.{}: downstream HTTP failure, endpoint=POST {}, httpStatus={}, category={}",
                opName, endpoint, status, detail.getCategory());
        return failureMapper.apply(SandboxFileError.newBuilder()
                .setCode(errorCode)
                .setMessage(nonBlankOr(e, opName + " failed"))
                .setRetryable(retryable)
                .build());
    }

    // 协议镜像类已整体删除：请求/应答体的字段清单与编解码统一由
    // SandboxProtoJsonCodec 按 pythonSandbox.proto 的运行时描述符承担，
    // proto 是字段形态的唯一真实来源。
}

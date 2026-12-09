package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import world.willfrog.agent.platform.debug.DebugObservabilityRpcKeys;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskStatusRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskResultRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxErrorDetail;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxHttpErrorCategory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 260809-26Q3-stage1-w3 D13: typed HTTP error semantics — frozen contract + per-category
 * + transport-vs-timeout split + dual-write + authoritative-absence preservation tests.
 *
 * Frozen contract (codex msg 2110f215 + Cindy 4b89c2d6/807334eb):
 *   - SandboxHttpErrorCategory enum 8 values tag 0-7
 *   - SandboxErrorDetail { category=1; optional downstream_http_status=2; } (no message, no retryable)
 *   - 4 responses additive errorDetail tags: ExecuteResponse=6, TaskStatusResponse=6,
 *     TaskResultResponse=12, GetTaskByOperationIdResponse=6
 *   - Authoritative absence (D13 red line 6): ONLY found=false + error blank + error_detail
 *     absent on GetTaskByOperationIdResponse; any present detail (incl. NOT_FOUND) is failure
 *   - Downstream 504 → DOWNSTREAM_FAILURE (NOT GATEWAY_TIMEOUT); 401/403/unknown 4xx →
 *     UNSPECIFIED (NOT INVALID_ARGUMENT)
 */
class PythonSandboxGatewayServiceImplD13Test {

    // 260809-26Q3-stage1-w3 D13 round-2 #3 (Cindy 1b29792d #3): JSONL telemetry
    // assertions need a real sessionDir + RpcContext attachments so DebugObservabilityJsonlAppender
    // writes sandbox-<runId>.jsonl on the temp dir; clear attachments after each test so the
    // thread-local does not leak between cases.
    @TempDir
    Path sessionDir;

    @AfterEach
    void clearRpcContext() {
        try {
            RpcContext.getServiceContext().clearAttachments();
        } catch (Exception ignored) {
            // defensive: RPC context cleanup must not fail the test
        }
    }

    private static PythonSandboxGatewayServiceImpl newGateway(RestTemplate restTemplate) {
        // D13 RestTemplate constructor（三客户端）。Tests use the same instance for all
        // three beans; MockRestServiceServer intercepts at the request level regardless of
        // which bean issued the call.
        PythonSandboxGatewayServiceImpl gateway =
                new PythonSandboxGatewayServiceImpl(restTemplate, restTemplate, restTemplate, new ObjectMapper());
        ReflectionTestUtils.setField(gateway, "sandboxUrl", "http://sandbox");
        // D14: existing D13 HTTP-error-surface fixtures intentionally exercise keyless
        // create against MockRestServiceServer. Explicit non-production compat mode —
        // production gate coverage lives in PythonSandboxGatewayServiceImplD14Test.
        ReflectionTestUtils.setField(gateway, "allowCreateWithoutOperationId", true);
        return gateway;
    }

    // 260809-26Q3-stage1-w3 D13 round-2 #3 (Cindy 1b29792d #3 + 179de723):
    // distinct-client helper. Long + short + workspace clients each get their own
    // MockRestServiceServer so tests can prove which bean a given entry point routes
    // through. 路由分工：
    //   - createTask: long only (1 POST on long)
    //   - getTaskStatus: short only (1 GET on short)
    //   - getTaskByOperationId: short only (1 GET on short)
    //   - getTaskResult: long only（单次 GET /tasks/{id}，不再有前置短查询）
    //   - acquireWorkspace / deleteWorkspace: workspace only
    private static PythonSandboxGatewayServiceImpl newGatewayDistinctClients(
            RestTemplate longClient, RestTemplate shortClient, RestTemplate workspaceClient
    ) {
        PythonSandboxGatewayServiceImpl gateway =
                new PythonSandboxGatewayServiceImpl(longClient, shortClient, workspaceClient, new ObjectMapper());
        ReflectionTestUtils.setField(gateway, "sandboxUrl", "http://sandbox");
        ReflectionTestUtils.setField(gateway, "allowCreateWithoutOperationId", true);
        return gateway;
    }

    // === Frozen proto tag / enum lock ===

    @Test
    void sandboxHttpErrorCategoryShouldKeepFrozenEnumTags() {
        assertEquals(0, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED.getNumber());
        assertEquals(1, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT.getNumber());
        assertEquals(2, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT.getNumber());
        assertEquals(3, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE.getNumber());
        assertEquals(4, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND.getNumber());
        assertEquals(5, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_GATEWAY_TIMEOUT.getNumber());
        assertEquals(6, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_TRANSPORT_FAILURE.getNumber());
        assertEquals(7, SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE.getNumber());
    }

    @Test
    void sandboxErrorDetailShouldKeepFrozenFieldNumbers() {
        assertEquals(1, SandboxErrorDetail.CATEGORY_FIELD_NUMBER);
        assertEquals(2, SandboxErrorDetail.DOWNSTREAM_HTTP_STATUS_FIELD_NUMBER);
    }

    @Test
    void errorDetailShouldKeepFrozenTagsAcrossFourResponses() {
        assertEquals(6, ExecuteResponse.ERRORDETAIL_FIELD_NUMBER);
        assertEquals(6, TaskStatusResponse.ERRORDETAIL_FIELD_NUMBER);
        assertEquals(12, TaskResultResponse.ERRORDETAIL_FIELD_NUMBER);
        assertEquals(6, GetTaskByOperationIdResponse.ERRORDETAIL_FIELD_NUMBER);
    }

    @Test
    void sandboxErrorDetailParentPresenceDistinguishesLegacyFromMapped() {
        // Absent parent = legacy producer; consumer MUST NOT read default category as mapped.
        ExecuteResponse legacyResp = ExecuteResponse.newBuilder().setError("some text").build();
        assertFalse(legacyResp.hasErrorDetail());

        // Present parent with explicit category = D13 mapped.
        SandboxErrorDetail detail = SandboxErrorDetail.newBuilder()
                .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND)
                .setDownstreamHttpStatus(404)
                .build();
        ExecuteResponse d13Resp = ExecuteResponse.newBuilder()
                .setError("not found")
                .setErrorDetail(detail)
                .build();
        assertTrue(d13Resp.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND,
                d13Resp.getErrorDetail().getCategory()
        );
        assertTrue(d13Resp.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(404, d13Resp.getErrorDetail().getDownstreamHttpStatus());
    }

    // === createTask per-category mapping ===

    @Test
    void createTaskConflictReturnsConflictCategoryWithDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.CONFLICT));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT,
                response.getErrorDetail().getCategory()
        );
        assertEquals(409, response.getErrorDetail().getDownstreamHttpStatus());
        assertFalse(response.getError().isBlank(), "parent error MUST stay non-blank on failure");
    }

    @Test
    void createTaskBadRequestReturnsInvalidArgumentCategoryWithDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory()
        );
        assertEquals(400, response.getErrorDetail().getDownstreamHttpStatus());
        assertFalse(response.getError().isBlank());
    }

    @Test
    void createTaskOverloadedReturnsOverloadedCategoryWithDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                response.getErrorDetail().getCategory()
        );
        assertEquals(503, response.getErrorDetail().getDownstreamHttpStatus());
    }

    @Test
    void createTaskDownstream500ReturnsDownstreamFailureCategoryWithDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                response.getErrorDetail().getCategory()
        );
        assertEquals(500, response.getErrorDetail().getDownstreamHttpStatus());
    }

    @Test
    void createTaskDownstream504ReturnsDownstreamFailureNotGatewayTimeout() {
        // Cindy 4b89c2d6 #4: downstream 504 is DOWNSTREAM_FAILURE not GATEWAY_TIMEOUT
        // (downstream did respond, even if with a 504).
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                response.getErrorDetail().getCategory(),
                "downstream 504 must map to DOWNSTREAM_FAILURE, NOT GATEWAY_TIMEOUT"
        );
        assertEquals(504, response.getErrorDetail().getDownstreamHttpStatus());
    }

    @Test
    void createTaskDownstream401ReturnsUnspecifiedNotInvalidArgument() {
        // Cindy 4b89c2d6 #4: 401/403/unknown 4xx → UNSPECIFIED, NOT INVALID_ARGUMENT
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory(),
                "401 must map to UNSPECIFIED, NOT INVALID_ARGUMENT"
        );
        assertEquals(401, response.getErrorDetail().getDownstreamHttpStatus());
    }

    // === Transport vs timeout split ===

    @Test
    void createTaskReadTimeoutReturnsGatewayTimeoutCategoryWithoutDownstreamStatus() {
        // Cindy 313d871e #3: read timeout → GATEWAY_TIMEOUT, downstream_http_status absent
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        // Spring wraps read timeout as ResourceAccessException with SocketTimeoutException cause
        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(request -> {
                    throw new org.springframework.web.client.ResourceAccessException(
                            "I/O error on POST request for \"http://sandbox/tasks\": Read timed out",
                            new java.net.SocketTimeoutException("Read timed out"));
                });

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_GATEWAY_TIMEOUT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(
                response.getErrorDetail().hasDownstreamHttpStatus(),
                "downstream_http_status MUST be absent on gateway timeout (no downstream response)"
        );
        assertFalse(response.getError().isBlank());
    }

    @Test
    void createTaskTransportFailureReturnsTransportFailureCategoryWithoutDownstreamStatus() {
        // Cindy 313d871e #3: DNS/conn refused/TLS/non-timeout IO → TRANSPORT_FAILURE
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(request -> {
                    throw new org.springframework.web.client.ResourceAccessException(
                            "I/O error on POST request for \"http://sandbox/tasks\": sandbox.local",
                            new java.net.UnknownHostException("sandbox.local"));
                });

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_TRANSPORT_FAILURE,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
    }

    @Test
    void connectionLeaseTimeoutMapsToOverloadedCategoryWithoutDownstreamStatus() {
        // 新增：连接池租借等待超时必须归类 OVERLOADED_OR_UNAVAILABLE——池满是
        // 网关侧过载，不是下游超时，也不是传输故障；downstream_http_status 缺席
        // （没有发出 HTTP 请求）。真实链路形态（已反编译核实）：httpclient5 的
        // InternalExecRuntime 在池满等待超时（j.u.c.TimeoutException）时抛
        // org.apache.hc.core5.http.ConnectionRequestTimeoutException（httpcore5 包，
        // 父类 InterruptedIOException），Spring 把它包装成 ResourceAccessException。
        // 该异常只能由真实 httpclient5 池抛出，这里按反编译核实的形态直接驱动
        // 包级静态分类器锁定映射本身。
        org.springframework.web.client.ResourceAccessException leaseTimeout =
                new org.springframework.web.client.ResourceAccessException(
                        "I/O error on GET request: Timeout waiting for connection from pool",
                        new org.apache.hc.core5.http.ConnectionRequestTimeoutException(
                                "Timeout waiting for connection from pool"));
        SandboxErrorDetail detail =
                PythonSandboxGatewayServiceImpl.buildTransportErrorDetail(leaseTimeout);
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                detail.getCategory());
        assertFalse(detail.hasDownstreamHttpStatus(),
                "pool lease timeout MUST NOT fabricate downstream_http_status");
    }

    // === Authoritative absence preservation (D13 fail-closed red line 6) ===

    @Test
    void getTaskByOperationIdBusinessNotFoundWithBlankErrorIsAuthoritativeAbsence() {
        // D13 v2 修订 3: ONLY found=false + error blank + error_detail absent = authoritative
        // absence on GetTaskByOperationIdResponse. This is the only path that MAY release
        // PREPARING on the consumer side.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/operations/run-1:call-1:1"))
                .andRespond(withSuccess("{\"found\":false}", MediaType.APPLICATION_JSON));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder()
                        .setOperationId("run-1:call-1:1")
                        .build());

        server.verify();
        assertFalse(response.getFound());
        assertTrue(response.getError().isBlank(), "blank error signal for authoritative absence");
        assertFalse(response.hasErrorDetail(), "error_detail MUST be absent for authoritative absence");
    }

    @Test
    void getTaskByOperationIdHttp404ReturnsNotFoundDetailButNotAuthoritativeAbsence() {
        // D13 v2 修订 3 + Cindy 4b89c2d6 #3: HTTP 404 from downstream gets NOT_FOUND
        // category + downstream_http_status=404, BUT this is NOT authoritative absence.
        // Any present error_detail (including NOT_FOUND) is fail-closed — consumer MUST
        // preserve PREPARING and not release it.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/operations/run-1:call-1:1"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder()
                        .setOperationId("run-1:call-1:1")
                        .build());

        server.verify();
        assertFalse(response.getFound());
        assertTrue(response.hasErrorDetail(), "404 must surface error_detail so consumer fails closed");
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND,
                response.getErrorDetail().getCategory()
        );
        assertEquals(404, response.getErrorDetail().getDownstreamHttpStatus());
        assertFalse(response.getError().isBlank(), "parent error MUST stay non-blank");
    }

    @Test
    void getTaskByOperationIdHttp503ReturnsOverloadedCategory() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/operations/run-1:call-1:1"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder()
                        .setOperationId("run-1:call-1:1")
                        .build());

        server.verify();
        assertFalse(response.getFound());
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                response.getErrorDetail().getCategory()
        );
        assertEquals(503, response.getErrorDetail().getDownstreamHttpStatus());
    }

    // === getTaskStatus 404 with NOT_FOUND detail ===

    @Test
    void getTaskStatus404ReturnsNotFoundDetailWithDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks/task-missing"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        TaskStatusResponse response = gateway.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId("task-missing").build());

        server.verify();
        assertEquals("UNKNOWN", response.getStatus());
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND,
                response.getErrorDetail().getCategory()
        );
        assertEquals(404, response.getErrorDetail().getDownstreamHttpStatus());
    }

    // === getTaskResult per-category ===
    // getTaskResult 只发一次 GET /tasks/{id}（长客户端）。下面的分类映射用例
    // 都改到状态端点本身上：一次调用、一条期望。

    @Test
    void getTaskResultConflictReturnsConflictCategoryWithDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        // 单次 GET /tasks/task-1 直接 409（旧链路是"前置查询 200 SUCCEEDED +
        // /result 409"两次调用）。
        server.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(withStatus(HttpStatus.CONFLICT));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-1").build());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT,
                response.getErrorDetail().getCategory()
        );
        assertEquals(409, response.getErrorDetail().getDownstreamHttpStatus());
        assertFalse(response.getError().isBlank());
        assertEquals("task-1", response.getTaskId(), "taskId MUST be preserved on typed failure");
        assertEquals("UNKNOWN", response.getStatus(),
                "failure without a readable status MUST surface UNKNOWN");
    }

    // === Dual-write invariant ===

    @Test
    void dualWriteBothErrorAndErrorDetailArePresentOnFailure() {
        // D13 §4.2 + §6 red line 4: new producer MUST dual-write error (string) +
        // error_detail (message) on every failure path. Old consumers reading only
        // `error` retain fail-closed behavior; new consumers switch to category.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.CONFLICT));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertFalse(response.getError().isBlank(), "parent error MUST be non-blank");
        assertTrue(response.hasErrorDetail(), "typed error_detail MUST be present");
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT,
                response.getErrorDetail().getCategory()
        );
    }

    private static ExecuteRequest buildMinimalCreateRequest() {
        return ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .build();
    }

    // === MUST-FIX 1 (Cindy 91490076 #1): getTaskResult typed failure on the single call ===
    // 原"前置状态查询失败则不调 /result"的两条用例改写为单次调用本身的失败——
    // 现在只有一次 GET /tasks/{id}，失败时不可能产生第二次调用（server.verify()
    // 锁死恰好一次）。

    @Test
    void getTaskResult503ReturnsOverloadedCategoryOnSingleStatusCall() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-1").build());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_OVERLOADED_OR_UNAVAILABLE,
                response.getErrorDetail().getCategory()
        );
        assertEquals(503, response.getErrorDetail().getDownstreamHttpStatus());
        assertFalse(response.getError().isBlank(), "parent error MUST be non-blank");
        assertEquals("task-1", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus());
    }

    @Test
    void getTaskResultGatewayTimeoutReturnsTimeoutCategoryWithoutDownstreamStatus() {
        // 唯一一次调用在传输层超时（GATEWAY_TIMEOUT）；downstream_http_status 必须
        // 缺席（没有收到下游响应），且不会再有第二次调用。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(request -> {
                    throw new org.springframework.web.client.ResourceAccessException(
                            "I/O error: Read timed out",
                            new java.net.SocketTimeoutException("Read timed out"));
                });

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-1").build());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_GATEWAY_TIMEOUT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
        assertFalse(response.getError().isBlank());
        assertEquals("task-1", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus());
    }

    // === MUST-FIX 2a (Cindy 91490076 #2): blank operationId dual-write ===

    @Test
    void getTaskByOperationIdBlankOperationIdDualWritesInvalidArgumentWithoutDownstreamStatus() {
        // Local reject — no downstream HTTP call, downstream_http_status absent.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        // No expectation — blank operationId MUST short-circuit before HTTP.

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder().setOperationId("").build());

        server.verify();
        assertFalse(response.getFound());
        assertFalse(response.getError().isBlank());
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus(),
                "local reject MUST NOT fabricate downstream_http_status");
    }

    // === MUST-FIX 2b (Cindy 91490076 #2): found=true + error nonblank writes detail ===

    @Test
    void getTaskByOperationIdFoundTrueWithErrorNonblankWritesUnspecifiedDetail() {
        // Contradictory body: found=true but error non-blank. Cindy 91490076 #2 says
        // any non-blank body error MUST surface as typed failure detail.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/operations/run-1"))
                .andRespond(withSuccess(
                        "{\"found\":true,\"task_id\":\"task-x\",\"error\":\"partial state\"}",
                        MediaType.APPLICATION_JSON));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder().setOperationId("run-1").build());

        server.verify();
        assertTrue(response.getFound(), "found=true from body still propagated");
        assertTrue(response.hasErrorDetail(), "non-blank body error MUST surface typed detail");
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory()
        );
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());
        assertEquals("partial state", response.getError());
    }

    // === MUST-FIX 2c (Cindy 91490076 #2): blank exception message uses fallback ===

    @Test
    void blankExceptionMessageUsesFallbackText() {
        // nonBlankOr(Throwable, fallback) — null/blank/whitespace message MUST fall back.
        Exception blankMsg = new RuntimeException("   ");
        Exception nullMsg = new RuntimeException((String) null);
        Exception realMsg = new RuntimeException("real failure");
        assertEquals("fallback", PythonSandboxGatewayServiceImpl.nonBlankOr(blankMsg, "fallback"));
        assertEquals("fallback", PythonSandboxGatewayServiceImpl.nonBlankOr(nullMsg, "fallback"));
        assertEquals("real failure", PythonSandboxGatewayServiceImpl.nonBlankOr(realMsg, "fallback"));
    }

    // === MUST-FIX 3 (Cindy 91490076 #3 + 6a6e6158): timeout validation ===
    // 签名：（connect, short, workspace, long, max, margin, poolTotal,
    // poolPerRoute, poolValidate），不变量扩展为 0 < short < workspace < long、
    // long >= max + margin、连接池三参数 > 0。

    @Test
    void restTemplateConfigRejectsZeroConnectTimeout() {
        assertTimeoutValidationFails(0, 10000, 120000, 2100000, 1800000, 300000,
                200, 200, 2000, "connect-timeout-millis");
    }

    @Test
    void restTemplateConfigRejectsNegativeLongReadTimeout() {
        assertTimeoutValidationFails(5000, 10000, 120000, -1, 1800000, 300000,
                200, 200, 2000, "long-read-timeout-millis");
    }

    @Test
    void restTemplateConfigRejectsShortNotStrictlyLessThanLong() {
        // short=long（2100000）时先在 short < workspace 处失败——错误消息仍点名 short。
        assertTimeoutValidationFails(5000, 2100000, 120000, 2100000, 1800000, 300000,
                200, 200, 2000, "short-read-timeout-millis");
    }

    @Test
    void restTemplateConfigRejectsLongBelowMaxPlusMargin() {
        // long = 1500000, max + margin = 1800000 + 300000 = 2100000 → long < required → reject.
        assertTimeoutValidationFails(5000, 10000, 120000, 1500000, 1800000, 300000,
                200, 200, 2000, "long-read-timeout-millis");
    }

    @Test
    void restTemplateConfigRejectsZeroMaxTaskTimeout() {
        assertTimeoutValidationFails(5000, 10000, 120000, 2100000, 0, 300000,
                200, 200, 2000, "max-task-timeout-millis");
    }

    @Test
    void restTemplateConfigAcceptsValidFrozenDefaults() {
        // Cindy 91490076 + ccqwen 5c543fea frozen defaults + 当前默认值:
        // connect=5s, short=10s, workspace=2min, long=35min, max=30min, margin=5min
        // → long (2100000) = max + margin (1800000 + 300000) ✓ and
        // short (10000) < workspace (120000) < long (2100000) ✓, pool 200/200/2000 ✓.
        org.springframework.context.ApplicationContextException thrown = null;
        try {
            world.willfrog.sandbox.config.RestTemplateConfig.validateTimeoutConfiguration(
                    5000, 10000, 120000, 2100000, 1800000, 300000, 200, 200, 2000);
        } catch (org.springframework.context.ApplicationContextException e) {
            thrown = e;
        }
        org.junit.jupiter.api.Assertions.assertNull(thrown,
                "frozen defaults MUST be accepted without throwing");
    }

    // === 新增校验用例：工作区超时档与连接池参数 ===

    @Test
    void restTemplateConfigRejectsZeroWorkspaceReadTimeout() {
        assertTimeoutValidationFails(5000, 10000, 0, 2100000, 1800000, 300000,
                200, 200, 2000, "workspace-read-timeout-millis");
    }

    @Test
    void restTemplateConfigRejectsShortNotBelowWorkspaceReadTimeout() {
        // short == workspace 违反严格递增（0 < short < workspace < long）。
        assertTimeoutValidationFails(5000, 120000, 120000, 2100000, 1800000, 300000,
                200, 200, 2000, "short-read-timeout-millis");
    }

    @Test
    void restTemplateConfigRejectsWorkspaceNotBelowLongReadTimeout() {
        // workspace == long 违反严格递增（0 < short < workspace < long）。
        assertTimeoutValidationFails(5000, 10000, 2100000, 2100000, 1800000, 300000,
                200, 200, 2000, "workspace-read-timeout-millis");
    }

    @Test
    void restTemplateConfigRejectsZeroPoolMaxTotal() {
        assertTimeoutValidationFails(5000, 10000, 120000, 2100000, 1800000, 300000,
                0, 200, 2000, "pool-max-total");
    }

    @Test
    void restTemplateConfigRejectsNegativePoolMaxPerRoute() {
        assertTimeoutValidationFails(5000, 10000, 120000, 2100000, 1800000, 300000,
                200, -1, 2000, "pool-max-per-route");
    }

    @Test
    void restTemplateConfigRejectsZeroPoolValidateAfterInactivity() {
        assertTimeoutValidationFails(5000, 10000, 120000, 2100000, 1800000, 300000,
                200, 200, 0, "pool-validate-after-inactivity-millis");
    }

    private static void assertTimeoutValidationFails(
            long connect, long shortRead, long workspaceRead, long longRead, long max, long margin,
            long poolTotal, long poolPerRoute, long poolValidate, String expectedToken
    ) {
        IllegalArgumentException ex = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> world.willfrog.sandbox.config.RestTemplateConfig.validateTimeoutConfiguration(
                        connect, shortRead, workspaceRead, longRead, max, margin,
                        poolTotal, poolPerRoute, poolValidate)
        );
        assertTrue(ex.getMessage().contains(expectedToken),
                "error message MUST mention " + expectedToken + "; got: " + ex.getMessage());
    }

    @Test
    void createTaskLocalRejectsSecondsOnlyTimeoutOverMax() {
        // Cindy 6a6e6158：阈值是 `effective > max`（不是 `> max + margin`）。
        // max 缺省 1800000ms；timeoutSeconds = 31 分钟（1860 秒 → 1860000ms）
        // 超过 max，本地拒绝，不发 HTTP。毫秒字段已从协议删除，
        // 有效超时只由 timeoutSeconds 推导。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setTimeoutSeconds(1860.0)
                .build());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus(),
                "local reject MUST NOT fabricate downstream_http_status");
        assertFalse(response.getError().isBlank());
    }

    // === MUST-FIX 4 (Cindy 91490076 #4): downstream_http_status = ACTUAL response status ===

    @Test
    void createTaskEmptyBody204UsesActualDownstreamStatusNotHardcoded200() {
        // Spring's MockRestResponseCreators.withSuccess emits 200 by default; use withStatus
        // for 204 explicitly to verify the actual status propagates.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(204, response.getErrorDetail().getDownstreamHttpStatus(),
                "downstream_http_status MUST be actual 204, not hardcoded 200");
    }

    // === MUST-FIX 5 (Cindy 91490076 #5): 404 emits ERROR not OK ===
    // (Implicitly tested via getTaskStatus404ReturnsNotFoundDetailWithDownstreamStatus above;
    // telemetry-level JSONL emission assertion is out of unit-test scope but the production
    // code at PythonSandboxGatewayServiceImpl.java emits "ERROR" + frozen category for 404.)

    @Test
    void getTaskStatusEmptyBodyUsesActualDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse response =
                gateway.getTaskStatus(GetTaskStatusRequest.newBuilder().setTaskId("task-1").build());

        server.verify();
        assertTrue(response.hasErrorDetail());
        assertEquals(204, response.getErrorDetail().getDownstreamHttpStatus(),
                "downstream_http_status MUST be actual 204, not hardcoded 200");
    }

    @Test
    void computeEffectiveTimeoutMillisFollowsSecondsOnly() {
        // 毫秒字段已从协议删除，有效超时只由 timeoutSeconds
        // 推导（15 秒 → 15000 毫秒）。
        ExecuteRequest secondsOnly = ExecuteRequest.newBuilder()
                .setTimeoutSeconds(15.0)
                .build();
        assertEquals(15000L, PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(secondsOnly));

        // 未设置 → 0（不本地拒绝；下游兜底校验由 Python 沙箱负责）。
        ExecuteRequest neither = ExecuteRequest.newBuilder().build();
        assertEquals(0L, PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(neither));
    }

    @Test
    void computeEffectiveTimeoutMillisGuardsAgainstOverflowFromSeconds() {
        // Double seconds * 1000 may overflow long; helper MUST clamp to Long.MAX_VALUE so
        // the request is rejected rather than computing a wrapped negative sum.
        ExecuteRequest huge = ExecuteRequest.newBuilder()
                .setTimeoutSeconds(Double.MAX_VALUE)
                .build();
        assertEquals(Long.MAX_VALUE, PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(huge));
    }

    // === Round-2 MUST-FIX #2 (Cindy 1b29792d #2 + codex aa8987d1): effective-timeout
    //     precision + NaN/Infinity/negative reject + zero-margin reject ===

    @Test
    void computeEffectiveTimeoutMillisRoundsUpFractionalSeconds() {
        // codex aa8987d1: fractional seconds MUST conservative-round (ceil) so max+ε
        // doesn't slip through as exactly max. 1800.0009s → 1800000.9ms → ceil → 1800001ms.
        ExecuteRequest fractional = ExecuteRequest.newBuilder()
                .setTimeoutSeconds(1800.0009)
                .build();
        assertEquals(1800001L,
                PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(fractional),
                "fractional seconds MUST ceil up so max+ε rejects, not truncate to max");
    }

    @Test
    void computeEffectiveTimeoutMillisReturnsSentinelForNaNSeconds() {
        ExecuteRequest nanSeconds = ExecuteRequest.newBuilder()
                .setTimeoutSeconds(Double.NaN)
                .build();
        assertEquals(-1L,
                PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(nanSeconds),
                "NaN seconds MUST signal invalid (-1) so caller rejects, not silently numericize");
    }

    @Test
    void computeEffectiveTimeoutMillisReturnsSentinelForInfiniteSeconds() {
        ExecuteRequest infSeconds = ExecuteRequest.newBuilder()
                .setTimeoutSeconds(Double.POSITIVE_INFINITY)
                .build();
        assertEquals(-1L,
                PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(infSeconds),
                "Infinity seconds MUST signal invalid (-1) so caller rejects");
    }

    @Test
    void computeEffectiveTimeoutMillisReturnsSentinelForNegativeSeconds() {
        ExecuteRequest negSeconds = ExecuteRequest.newBuilder()
                .setTimeoutSeconds(-1.0)
                .build();
        assertEquals(-1L,
                PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(negSeconds),
                "negative seconds MUST signal invalid (-1), not silently drop to zero");
    }

    @Test
    void computeEffectiveTimeoutMillisPreservesExactZeroAsProtoAbsent() {
        // codex aa8987d1: only exact 0 retains proto3 default/absent semantics — no reject.
        ExecuteRequest zeroSeconds = ExecuteRequest.newBuilder().build();
        assertEquals(0L,
                PythonSandboxGatewayServiceImpl.computeEffectiveTimeoutMillis(zeroSeconds));
    }

    @Test
    void createTaskRejectsNaNSessionTimeoutAsInvalidArgumentWithAbsentDownstreamStatus() {
        // Cindy 1b29792d #2 + codex aa8987d1: NaN/Infinity/negative MUST local-reject as
        // INVALID_ARGUMENT with downstream_http_status absent (no downstream call made).
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer.createServer(restTemplate); // intercept would fail if hit
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setTimeoutSeconds(Double.NaN)
                .build());

        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus(),
                "NaN reject MUST NOT fabricate downstream_http_status");
        assertFalse(response.getError().isBlank());
    }

    @Test
    void createTaskRejectsInfinityTimeoutAsInvalidArgumentWithAbsentDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setTimeoutSeconds(Double.POSITIVE_INFINITY)
                .build());

        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
    }

    @Test
    void createTaskRejectsNegativeTimeoutSecondsAsInvalidArgumentWithAbsentDownstreamStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setTimeoutSeconds(-0.001) // tiny negative
                .build());

        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
    }

    @Test
    void createTaskRejectsFractionalSecondsAtMaxPlusEpsilon() {
        // Cindy 1b29792d #2 + codex aa8987d1: 1800.0009s effective = ceil(1800000.9) = 1800001ms
        // > max 1800000ms → local reject. Verifies ceil precision is wired end-to-end.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setTimeoutSeconds(1800.0009)
                .build());

        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory()
        );
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
        assertFalse(response.getError().isBlank());
    }

    @Test
    void createTaskAcceptsExactMaxEffectiveTimeout() {
        // codex aa8987d1：恰好等于上限（1800.0 秒整，无小数部分）不得触发拒绝。
        // 只有 timeoutSeconds 一个超时字段。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withSuccess("{\"task_id\":\"t-1\",\"status\":\"QUEUED\"}",
                        MediaType.APPLICATION_JSON));

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setTimeoutSeconds(1800.0)
                .build());

        server.verify();
        assertEquals("t-1", response.getTaskId(),
                "exactly-max effective timeout MUST be forwarded to downstream, not local-rejected");
    }

    @Test
    void restTemplateConfigRejectsZeroMargin() {
        // Cindy 1b29792d #2 + codex 3d78edba: margin MUST be strictly positive — zero margin
        // would silently allow long-read == max-task-timeout, defeating the budget proof
        // (long-read needs to cover max + queue/prepare overhead).
        assertTimeoutValidationFails(5000, 10000, 120000, 2100000, 1800000, 0,
                200, 200, 2000, "queue-prepare-margin-millis");
    }

    @Test
    void restTemplateConfigRejectsNegativeMargin() {
        assertTimeoutValidationFails(5000, 10000, 120000, 2100000, 1800000, -1,
                200, 200, 2000, "queue-prepare-margin-millis");
    }

    @Test
    void restTemplateConfigRejectsMaxPlusMarginOverflow() {
        // Cindy 6a6e6158 + codex 3d78edba: max + margin addition MUST be overflow-safe.
        // max=Long.MAX_VALUE, margin=1 → overflow → reject without computing wrapped sum.
        IllegalArgumentException ex = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> world.willfrog.sandbox.config.RestTemplateConfig.validateTimeoutConfiguration(
                        5000, 10000, 120000, Long.MAX_VALUE, Long.MAX_VALUE, 1L,
                        200, 200, 2000)
        );
        // long=MAX_VALUE passes short<workspace<long checks (MAX > 120000) and the per-value
        // positive checks; the overflow guard is what trips first. Either "overflow" or
        // "long-read-timeout-millis" is fine here — but the overflow branch must execute
        // before any wrapped-sum comparison would have produced a wrong answer.
        assertTrue(ex.getMessage().contains("overflow")
                        || ex.getMessage().contains("long-read-timeout-millis"),
                "max+margin overflow MUST reject via overflow guard, not silently compute; got: "
                        + ex.getMessage());
    }

    // === Round-2 MUST-FIX #3a (Cindy 1b29792d #3 + 179de723): distinct-client tests ===

    @Test
    void createTaskUsesOnlyLongHttpClient() {
        // Per Cindy 179de723: createTask is long-path only. The short/workspace clients MUST
        // receive zero requests; if any code path accidentally routes through them, their
        // servers' strict mocks would fail.
        RestTemplate longClient = new RestTemplate();
        RestTemplate shortClient = new RestTemplate();
        RestTemplate workspaceClient = new RestTemplate();
        MockRestServiceServer longServer = MockRestServiceServer.createServer(longClient);
        // createClient's mock server is strict by default — any unexpected request throws.
        MockRestServiceServer.createServer(shortClient);
        MockRestServiceServer.createServer(workspaceClient);

        PythonSandboxGatewayServiceImpl gateway =
                newGatewayDistinctClients(longClient, shortClient, workspaceClient);

        longServer.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withSuccess("{\"task_id\":\"t-1\",\"status\":\"QUEUED\"}",
                        MediaType.APPLICATION_JSON));

        ExecuteResponse response = gateway.createTask(buildMinimalCreateRequest());

        longServer.verify();
        assertEquals("t-1", response.getTaskId());
    }

    @Test
    void getTaskStatusUsesOnlyShortHttpClient() {
        // Per Cindy 179de723: getTaskStatus is short-query only.
        RestTemplate longClient = new RestTemplate();
        RestTemplate shortClient = new RestTemplate();
        RestTemplate workspaceClient = new RestTemplate();
        MockRestServiceServer shortServer = MockRestServiceServer.createServer(shortClient);
        MockRestServiceServer.createServer(longClient); // strict: any long request throws
        MockRestServiceServer.createServer(workspaceClient);

        PythonSandboxGatewayServiceImpl gateway =
                newGatewayDistinctClients(longClient, shortClient, workspaceClient);

        shortServer.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-1\",\"status\":\"SUCCEEDED\"}",
                        MediaType.APPLICATION_JSON));

        TaskStatusResponse response = gateway.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId("task-1").build());

        shortServer.verify();
        assertEquals("SUCCEEDED", response.getStatus());
    }

    @Test
    void getTaskByOperationIdUsesOnlyShortHttpClient() {
        // Per Cindy 179de723: getTaskByOperationId is short-query only.
        RestTemplate longClient = new RestTemplate();
        RestTemplate shortClient = new RestTemplate();
        RestTemplate workspaceClient = new RestTemplate();
        MockRestServiceServer shortServer = MockRestServiceServer.createServer(shortClient);
        MockRestServiceServer.createServer(longClient);
        MockRestServiceServer.createServer(workspaceClient);

        PythonSandboxGatewayServiceImpl gateway =
                newGatewayDistinctClients(longClient, shortClient, workspaceClient);

        shortServer.expect(once(), requestTo("http://sandbox/operations/op-1"))
                .andRespond(withSuccess("{\"found\":true,\"task_id\":\"t-1\"}",
                        MediaType.APPLICATION_JSON));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder().setOperationId("op-1").build());

        shortServer.verify();
        assertTrue(response.getFound());
    }

    @Test
    void getTaskResultUsesOnlyLongHttpClientWithSingleCall() {
        // getTaskResult 只发一次 GET /tasks/{id}（长客户端）——删除了原
        // "短客户端前置状态查询 + 长客户端取 /result"的双重往返（Cindy 179de723
        // 的旧分工已不再成立）。short 与 workspace 客户端的严格 mock 兜住任何
        // 意外路由；终态结果直接从任务体的 result 键映射。
        RestTemplate longClient = new RestTemplate();
        RestTemplate shortClient = new RestTemplate();
        RestTemplate workspaceClient = new RestTemplate();
        MockRestServiceServer longServer = MockRestServiceServer.createServer(longClient);
        MockRestServiceServer.createServer(shortClient);
        MockRestServiceServer.createServer(workspaceClient);

        PythonSandboxGatewayServiceImpl gateway =
                newGatewayDistinctClients(longClient, shortClient, workspaceClient);

        longServer.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-1\",\"status\":\"SUCCEEDED\","
                                + "\"result\":{\"exit_code\":0,\"stdout\":\"ok\"}}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-1").build());

        longServer.verify();
        assertEquals("SUCCEEDED", response.getStatus());
        assertEquals(0, response.getExitCode());
    }

    @Test
    void getTaskResultTerminalWithoutResultReturnsUnknownAndDownstreamFailureWithoutHttpStatus() throws Exception {
        // 终态但任务体没有 result 键：沙箱侧持久化结果丢失或内部故障。对外必须
        // 改报 status="UNKNOWN"——若把原始终态 FAILED 原样回传，调用方的终态
        // 校验会把它误判成普通脚本失败，掩盖内部结果丢失故障。error 保留任务体
        // 诊断文本，errorDetail=DOWNSTREAM_FAILURE 且不带 downstream_http_status
        // （沙箱已经 200 应答，没有可归类的下游状态码），遥测恰好发出一条 ERROR。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-noresult-failed", "sess-noresult-failed");
        server.expect(once(), requestTo("http://sandbox/tasks/task-noresult"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-noresult\",\"status\":\"FAILED\",\"error\":\"oom\"}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-noresult").build());

        server.verify();
        assertEquals("task-noresult", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "terminal-without-result MUST surface UNKNOWN, not the raw terminal status");
        assertEquals("oom", response.getError());
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                response.getErrorDetail().getCategory());
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus(),
                "terminal-without-result MUST NOT fabricate downstream_http_status");

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-noresult-failed");
        assertEquals(1, httpEvents.size(),
                "terminal-without-result MUST emit exactly one ERROR sandbox_http event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""), "event MUST be ERROR; got: " + event);
        assertTrue(event.contains("\"errorCategory\":\"GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE\""),
                "event MUST carry GET_RESULT_..._DOWNSTREAM_FAILURE; got: " + event);
    }

    @Test
    void getSucceededTaskWithoutResultReturnsUnknownAndDownstreamFailureWithSingleErrorTelemetry() throws Exception {
        // SUCCEEDED 终态同样不允许在缺少 result 子对象时被当成有效终态；
        // 必须返回 status="UNKNOWN"、非空兜底错误文本、DOWNSTREAM_FAILURE
        //（不伪造 downstream_http_status），且恰好发出一条 ERROR 遥测。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-noresult-succeeded", "sess-noresult-succeeded");
        server.expect(once(), requestTo("http://sandbox/tasks/task-succ-noresult"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-succ-noresult\",\"status\":\"SUCCEEDED\"}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-succ-noresult").build());

        server.verify();
        assertEquals("task-succ-noresult", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "SUCCEEDED without persisted result MUST surface UNKNOWN");
        assertFalse(response.getError().isBlank(), "parent error MUST stay non-blank");
        assertTrue(response.getError().contains("without persisted result"),
                "fallback error text MUST explain the missing persisted result; got: " + response.getError());
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                response.getErrorDetail().getCategory());
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-noresult-succeeded");
        assertEquals(1, httpEvents.size(),
                "SUCCEEDED without result MUST emit exactly one ERROR event; got: " + httpEvents);
        assertTrue(httpEvents.get(0).contains("\"status\":\"ERROR\""));
        assertTrue(httpEvents.get(0).contains(
                "\"errorCategory\":\"GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE\""));
    }

    @Test
    void getCanceledTaskWithoutResultReturnsUnknownWithFallbackErrorText() {
        // CANCELED 终态同样可能没有持久化结果（取消收尾未落结果）。任务体不带
        // error 文本时，error 必须补固定说明文本（父级 error 在每个失败路径都
        // 非空），status 同样改为 UNKNOWN + DOWNSTREAM_FAILURE，且不带
        // downstream_http_status。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/tasks/task-cancel-noresult"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-cancel-noresult\",\"status\":\"CANCELED\"}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-cancel-noresult").build());

        server.verify();
        assertEquals("task-cancel-noresult", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "CANCELED terminal-without-result MUST surface UNKNOWN, not CANCELED");
        assertFalse(response.getError().isBlank(), "parent error MUST stay non-blank");
        assertTrue(response.getError().contains("without persisted result"),
                "fallback error text MUST explain the missing persisted result; got: "
                        + response.getError());
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE,
                response.getErrorDetail().getCategory());
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus(),
                "CANCELED terminal-without-result MUST NOT fabricate downstream_http_status");
    }

    // === Round-2 MUST-FIX #3b (Cindy 1b29792d #3): JSONL telemetry assertions ===

    private void bindSession(String runId, String sessionId) {
        // Bind RpcContext attachments so DebugObservabilityJsonlAppender writes to the
        // @TempDir-backed sessionDir. Verifies the emitSandboxHttp path actually appends
        // one final sandbox_http event per entry, with status + category matching the
        // behavioral response shape.
        RpcContext ctx = RpcContext.getServiceContext();
        ctx.setAttachment(DebugObservabilityRpcKeys.SESSION_DIR, sessionDir.toString());
        ctx.setAttachment(DebugObservabilityRpcKeys.RUN_ID, runId);
        ctx.setAttachment(DebugObservabilityRpcKeys.SESSION_ID, sessionId);
    }

    private static List<String> readSandboxHttpEvents(Path sessionDir, String runId) throws Exception {
        Path runFile = sessionDir.resolve("sandbox-" + runId + ".jsonl");
        try (Stream<String> lines = Files.lines(runFile)) {
            return lines.filter(line -> line.contains("\"eventType\":\"sandbox_http\"")).toList();
        }
    }

    @Test
    void getTaskStatus404EmitsSingleErrorTelemetryWithFrozenCategory() throws Exception {
        // Per Cindy 1b29792d #3: 404 path MUST emit exactly ONE final sandbox_http event
        // with status=ERROR + category GET_STATUS_..._NOT_FOUND (not OK).
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-404", "sess-404");
        server.expect(once(), requestTo("http://sandbox/tasks/task-missing"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        TaskStatusResponse response = gateway.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId("task-missing").build());

        server.verify();
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND,
                response.getErrorDetail().getCategory());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-404");
        assertEquals(1, httpEvents.size(),
                "404 MUST emit exactly one final sandbox_http event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""), "404 event status MUST be ERROR; got: " + event);
        assertTrue(event.contains("\"errorCategory\":\"GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_NOT_FOUND\""),
                "404 event errorCategory MUST be frozen NOT_FOUND label; got: " + event);
    }

    @Test
    void getTaskStatus204EmptyBodyEmitsSingleErrorTelemetryWithUnspecified() throws Exception {
        // Per Cindy 1b29792d #3 + MUST-FIX #4: 204 empty body MUST emit ERROR + UNSPECIFIED
        // (NOT OK), with the ACTUAL 204 in the event (not hardcoded 200).
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-204", "sess-204");
        server.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        TaskStatusResponse response = gateway.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId("task-1").build());

        server.verify();
        assertEquals(204, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-204");
        assertEquals(1, httpEvents.size(),
                "204 empty body MUST emit exactly one final sandbox_http event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""));
        assertTrue(event.contains("\"errorCategory\":\"GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""));
        assertTrue(event.contains("\"httpStatus\":204"),
                "event MUST carry the ACTUAL downstream status (204), not hardcoded 200; got: " + event);
    }

    @Test
    void getTaskByOperationIdAuthoritativeAbsenceEmitsSingleOkTelemetry() throws Exception {
        // Per Cindy 1b29792d #3: authoritative absence (found=false + blank error +
        // absent detail) MUST emit exactly ONE OK event (no ERROR line).
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-abs", "sess-abs");
        server.expect(once(), requestTo("http://sandbox/operations/run-1:call-1:1"))
                .andRespond(withSuccess("{\"found\":false}", MediaType.APPLICATION_JSON));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder()
                        .setOperationId("run-1:call-1:1")
                        .build());

        server.verify();
        assertFalse(response.hasErrorDetail(), "authoritative absence MUST NOT surface error_detail");

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-abs");
        assertEquals(1, httpEvents.size(),
                "authoritative absence MUST emit exactly one OK sandbox_http event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"OK\""), "authoritative absence event status MUST be OK");
        assertFalse(event.contains("errorCategory"),
                "OK event MUST NOT carry errorCategory; got: " + event);
    }

    @Test
    void getTaskByOperationIdBodyErrorEmitsSingleErrorTelemetryWithUnspecified() throws Exception {
        // Per Cindy 1b29792d #3: found=true + non-blank body error MUST emit ERROR + UNSPECIFIED
        // (single event), proving the dual-write (typed detail + telemetry ERROR) is consistent.
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-berr", "sess-berr");
        server.expect(once(), requestTo("http://sandbox/operations/run-1"))
                .andRespond(withSuccess(
                        "{\"found\":true,\"task_id\":\"t-x\",\"error\":\"partial state\"}",
                        MediaType.APPLICATION_JSON));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder().setOperationId("run-1").build());

        server.verify();
        assertTrue(response.hasErrorDetail());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-berr");
        assertEquals(1, httpEvents.size(),
                "body error MUST emit exactly one final sandbox_http event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""));
        assertTrue(event.contains(
                "\"errorCategory\":\"OPERATION_LOOKUP_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""));
    }

    // === Round-2 MUST-FIX #1 regression (Cindy 50caba3f): terminal status + /result 2xx
    //     empty body — exact regression for the production branch added in 7b6180cc.
    //     Combines distinct-client layering + behavioral shape + JSONL telemetry in one
    //     end-to-end case so the branch can never silently regress to not-ready again. ===

    @Test
    void getTaskResult204EmptyBodyPreservesTypedDetailAndEmitsSingleResultError() throws Exception {
        // 由原 Cindy 50caba3f 用例改写：单次 GET /tasks/{id} 返回 204 空体——
        // 连 status 都读不到，属于损坏应答。Verifies: taskId preserved、
        // status="UNKNOWN"、error non-blank、detail=UNSPECIFIED + actual 204、
        // 恰好一次调用、遥测恰好一条 ERROR 事件（GET_RESULT_..._UNSPECIFIED +
        // ACTUAL 204）。旧链路"终态 + /result 2xx 空体 → UNSPECIFIED"的失败关闭
        // 语义在单次往返下由本分支继承（终态有 status 但 result 缺失的对应分支
        // 已由 getTaskResultTerminalWithoutResult... 用例另锁）。
        RestTemplate longClient = new RestTemplate();
        RestTemplate shortClient = new RestTemplate();
        RestTemplate workspaceClient = new RestTemplate();
        MockRestServiceServer longServer = MockRestServiceServer.createServer(longClient);
        MockRestServiceServer.createServer(shortClient);
        MockRestServiceServer.createServer(workspaceClient);

        PythonSandboxGatewayServiceImpl gateway =
                newGatewayDistinctClients(longClient, shortClient, workspaceClient);

        bindSession("run-t204", "sess-t204");
        longServer.expect(once(), requestTo("http://sandbox/tasks/task-1"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-1").build());

        longServer.verify();

        // Behavioral shape — preserves typed detail, does NOT fall through to not-ready.
        assertEquals("task-1", response.getTaskId(), "taskId MUST be preserved");
        assertEquals("UNKNOWN", response.getStatus(),
                "no readable status on an empty body MUST surface UNKNOWN");
        assertFalse(response.getError().isBlank(), "error MUST be non-blank");
        assertTrue(response.hasErrorDetail(), "typed detail MUST be present");
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(204, response.getErrorDetail().getDownstreamHttpStatus(),
                "downstream_http_status MUST be actual 204, not hardcoded 200");

        // JSONL telemetry — 恰好一条最终事件（OK 先发再补 ERROR 的 fake-OK 形态
        // 仍被锁定禁止，D13 §4.2 red line 4）。
        List<String> allHttpEvents = readSandboxHttpEvents(sessionDir, "run-t204");
        assertEquals(1, allHttpEvents.size(),
                "empty-body fetch MUST emit exactly ONE final classified event (not OK+ERROR); "
                        + "got all events: " + allHttpEvents);
        String event = allHttpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""),
                "single result event MUST be classified as ERROR; got: " + event);
        assertTrue(event.contains(
                "\"errorCategory\":\"GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""),
                "result ERROR event MUST carry frozen GET_RESULT_..._UNSPECIFIED category; got: "
                        + event);
        assertTrue(event.contains("\"httpStatus\":204"),
                "result ERROR event MUST carry ACTUAL 204 httpStatus; got: " + event);
    }

    @Test
    void getTaskStatusEmptyJsonObjectReturnsUnknownWithUnspecifiedAndSingleErrorTelemetry() throws Exception {
        // 状态查询收到 HTTP 200 但响应体是空对象 {}（缺少 status）：属于损坏响应，
        // 必须在发 OK 遥测之前失败关闭，返回 status="UNKNOWN"、非空 error、
        // UNSPECIFIED + 实际下游状态码 200，且只发出一条 ERROR 遥测。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-status-empty-obj", "sess-status-empty-obj");
        server.expect(once(), requestTo("http://sandbox/tasks/task-empty-obj"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        TaskStatusResponse response = gateway.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId("task-empty-obj").build());

        server.verify();
        assertEquals("task-empty-obj", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "HTTP 200 empty JSON object MUST return UNKNOWN, never blank status");
        assertFalse(response.getError().isBlank(), "error MUST be non-blank");
        assertTrue(response.hasErrorDetail(), "error_detail MUST be present");
        assertEquals(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-status-empty-obj");
        assertEquals(1, httpEvents.size(),
                "missing-status response MUST emit exactly one ERROR event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""), "event MUST be ERROR; got: " + event);
        assertTrue(event.contains("\"errorCategory\":\"GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""),
                "event MUST carry GET_STATUS_..._UNSPECIFIED; got: " + event);
        assertTrue(event.contains("\"httpStatus\":200"), "event MUST carry actual 200; got: " + event);
    }

    @Test
    void getTaskStatusOnlyTaskIdWithoutStatusReturnsUnknownWithUnspecifiedAndSingleErrorTelemetry() throws Exception {
        // 状态查询收到 HTTP 200 且响应体只有 task_id 没有 status：同样属于损坏响应，
        // 绝不能返回 status="" 并记成功遥测。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-status-only-id", "sess-status-only-id");
        server.expect(once(), requestTo("http://sandbox/tasks/task-only-id"))
                .andRespond(withSuccess("{\"task_id\":\"task-only-id\"}", MediaType.APPLICATION_JSON));

        TaskStatusResponse response = gateway.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId("task-only-id").build());

        server.verify();
        assertEquals("task-only-id", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "HTTP 200 with only task_id MUST return UNKNOWN, never blank status");
        assertFalse(response.getError().isBlank(), "error MUST be non-blank");
        assertTrue(response.hasErrorDetail());
        assertEquals(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-status-only-id");
        assertEquals(1, httpEvents.size(),
                "only-task_id response MUST emit exactly one ERROR event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""), "event MUST be ERROR; got: " + event);
        assertTrue(event.contains("\"errorCategory\":\"GET_STATUS_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""),
                "event MUST carry GET_STATUS_..._UNSPECIFIED; got: " + event);
        assertTrue(event.contains("\"httpStatus\":200"));
    }

    @Test
    void getTaskResultNonNumericExitCodeReturnsUnknownAndSingleErrorTelemetry() throws Exception {
        // SUCCEEDED 结果里携带非法数值 exit_code:"abc" 时，编解码器必须拒绝而不是
        // 静默回落成 exitCode=0；网关返回 status="UNKNOWN"、UNSPECIFIED + 200，
        // 并发出一条 ERROR 遥测（不发 OK），调用方终态校验器随即按状态不符拒绝。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-bad-exit-abc", "sess-bad-exit-abc");
        server.expect(once(), requestTo("http://sandbox/tasks/task-bad-exit"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-bad-exit\",\"status\":\"SUCCEEDED\","
                                + "\"result\":{\"exit_code\":\"abc\",\"stdout\":\"user output\"}}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-bad-exit").build());

        server.verify();
        assertEquals("task-bad-exit", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "malformed exit_code MUST NOT surface as SUCCEEDED with default exitCode=0");
        assertFalse(response.getError().isBlank(), "error MUST be non-blank");
        assertEquals("", response.getStdout(), "malformed result MUST NOT deliver partial stdout");
        assertTrue(response.hasErrorDetail());
        assertEquals(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-bad-exit-abc");
        assertEquals(1, httpEvents.size(),
                "malformed result MUST emit exactly one ERROR event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""), "event MUST be ERROR; got: " + event);
        assertTrue(event.contains("\"errorCategory\":\"GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""),
                "event MUST carry GET_RESULT_..._UNSPECIFIED; got: " + event);
        assertTrue(event.contains("\"httpStatus\":200"));
    }

    @Test
    void getTaskResultOutOfRangeExitCodeReturnsUnknownAndSingleErrorTelemetry() throws Exception {
        // exit_code 超出 int32 范围时同样必须按损坏响应拒绝，绝不能静默变成 exitCode=0。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-bad-exit-overflow", "sess-bad-exit-overflow");
        server.expect(once(), requestTo("http://sandbox/tasks/task-overflow-exit"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-overflow-exit\",\"status\":\"SUCCEEDED\","
                                + "\"result\":{\"exit_code\":9999999999999,\"stdout\":\"user output\"}}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-overflow-exit").build());

        server.verify();
        assertEquals("task-overflow-exit", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "out-of-range int32 exit_code MUST NOT surface as SUCCEEDED");
        assertFalse(response.getError().isBlank());
        assertTrue(response.hasErrorDetail());
        assertEquals(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-bad-exit-overflow");
        assertEquals(1, httpEvents.size(),
                "out-of-range exit_code MUST emit exactly one ERROR event; got: " + httpEvents);
        assertTrue(httpEvents.get(0).contains("\"status\":\"ERROR\""));
        assertTrue(httpEvents.get(0).contains(
                "\"errorCategory\":\"GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""));
    }

    @Test
    void getTaskResultArtifactInvalidSizeBytesReturnsUnknownAndSingleErrorTelemetry() throws Exception {
        // 产物列表内部携带非法数值 size_bytes:"abc" 时，编解码器绝不能把它当作单条
        // 坏产物跳过后交付“成功但没有产物”；必须向上抛出异常并由网关返回 status="UNKNOWN"、
        // UNSPECIFIED + 实际 200 状态码与恰好一条 ERROR 遥测，调用方结果校验器随即拒绝。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-bad-artifact-size-abc", "sess-bad-artifact-size-abc");
        server.expect(once(), requestTo("http://sandbox/tasks/task-bad-artifact-size"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-bad-artifact-size\",\"status\":\"SUCCEEDED\","
                                + "\"result\":{\"exit_code\":0,\"stdout\":\"user output\","
                                + "\"collected_artifacts\":[{\"filename\":\"report.csv\",\"size_bytes\":\"abc\"}]}}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-bad-artifact-size").build());

        server.verify();
        assertEquals("task-bad-artifact-size", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "artifact size_bytes:\"abc\" MUST NOT be swallowed as a skipped item on a SUCCEEDED result");
        assertEquals("", response.getStdout(), "malformed artifact numeric MUST NOT deliver partial stdout");
        assertEquals(0, response.getCollectedArtifactsCount());
        assertFalse(response.getError().isBlank());
        assertTrue(response.hasErrorDetail());
        assertEquals(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-bad-artifact-size-abc");
        assertEquals(1, httpEvents.size(),
                "artifact invalid size_bytes MUST emit exactly one ERROR event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""), "event MUST be ERROR; got: " + event);
        assertTrue(event.contains("\"errorCategory\":\"GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""),
                "event MUST carry GET_RESULT_..._UNSPECIFIED; got: " + event);
        assertTrue(event.contains("\"httpStatus\":200"));
    }

    @Test
    void getTaskResultArtifactOutOfRangeSizeBytesReturnsUnknownAndSingleErrorTelemetry() throws Exception {
        // 产物列表内部 size_bytes 超出 int64 范围时，同样不得跳过并按成功交付。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-bad-artifact-size-overflow", "sess-bad-artifact-size-overflow");
        server.expect(once(), requestTo("http://sandbox/tasks/task-overflow-artifact-size"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"task-overflow-artifact-size\",\"status\":\"SUCCEEDED\","
                                + "\"result\":{\"exit_code\":0,\"stdout\":\"user output\","
                                + "\"collected_artifacts\":[{\"filename\":\"big.bin\","
                                + "\"size_bytes\":99999999999999999999999}]}}",
                        MediaType.APPLICATION_JSON));

        TaskResultResponse response = gateway.getTaskResult(
                GetTaskResultRequest.newBuilder().setTaskId("task-overflow-artifact-size").build());

        server.verify();
        assertEquals("task-overflow-artifact-size", response.getTaskId());
        assertEquals("UNKNOWN", response.getStatus(),
                "out-of-range int64 artifact size_bytes MUST NOT surface as SUCCEEDED");
        assertFalse(response.getError().isBlank());
        assertTrue(response.hasErrorDetail());
        assertEquals(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-bad-artifact-size-overflow");
        assertEquals(1, httpEvents.size(),
                "artifact overflow size_bytes MUST emit exactly one ERROR event; got: " + httpEvents);
        assertTrue(httpEvents.get(0).contains("\"status\":\"ERROR\""));
        assertTrue(httpEvents.get(0).contains(
                "\"errorCategory\":\"GET_RESULT_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""));
    }

    @Test
    void getTaskByOperationIdMalformedFoundFieldReturnsFailureDetailAndSingleErrorTelemetry() throws Exception {
        // 操作号回查收到 HTTP 200 但字段类型损坏（例如 found:"yes"）：网关必须返回
        // found=false、非空 error 与 UNSPECIFIED + 实际 200 状态码，且恰好发出一条 ERROR 遥测，
        // 绝不能返回空白 error 且缺少 error_detail，否则调用方会误判为“确定不存在”。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        bindSession("run-op-malformed-found", "sess-op-malformed-found");
        server.expect(once(), requestTo("http://sandbox/operations/op-bad-found"))
                .andRespond(withSuccess("{\"found\":\"yes\"}", MediaType.APPLICATION_JSON));

        GetTaskByOperationIdResponse response = gateway.getTaskByOperationId(
                GetTaskByOperationIdRequest.newBuilder().setOperationId("op-bad-found").build());

        server.verify();
        assertFalse(response.getFound());
        assertFalse(response.getError().isBlank(),
                "malformed operation lookup MUST carry non-blank error so caller does not treat it as authoritative absence");
        assertTrue(response.hasErrorDetail(),
                "malformed operation lookup MUST carry error_detail");
        assertEquals(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED,
                response.getErrorDetail().getCategory());
        assertTrue(response.getErrorDetail().hasDownstreamHttpStatus());
        assertEquals(200, response.getErrorDetail().getDownstreamHttpStatus());

        List<String> httpEvents = readSandboxHttpEvents(sessionDir, "run-op-malformed-found");
        assertEquals(1, httpEvents.size(),
                "malformed operation lookup MUST emit exactly one ERROR event; got: " + httpEvents);
        String event = httpEvents.get(0);
        assertTrue(event.contains("\"status\":\"ERROR\""), "event MUST be ERROR; got: " + event);
        assertTrue(event.contains(
                "\"errorCategory\":\"OPERATION_LOOKUP_SANDBOX_HTTP_ERROR_CATEGORY_UNSPECIFIED\""),
                "event MUST carry OPERATION_LOOKUP_..._UNSPECIFIED; got: " + event);
        assertTrue(event.contains("\"httpStatus\":200"), "event MUST carry actual 200; got: " + event);
    }
}

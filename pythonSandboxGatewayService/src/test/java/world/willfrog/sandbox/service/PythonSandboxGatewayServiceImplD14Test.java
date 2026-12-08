package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxHttpErrorCategory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.ExpectedCount.never;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * V1.5 需求 02 第七步之后的创建路径本地校验（继承自 D14/Q-14 的生产幂等门）：
 * <ul>
 *   <li>生产创建必须带非空操作号（幂等键，trim 后判定）；只有显式打开
 *       sandbox.gateway.allow-create-without-operation-id 的非生产夹具才允许
 *       无键创建（无幂等、无崩溃恢复）。</li>
 *   <li>带操作号时 requestFingerprint（请求指纹）必须匹配严格格式
 *       "sha256:" + 64 位小写十六进制；格式不对本地拒绝，不发 HTTP。</li>
 *   <li>网关不再校验任何"规范字段"（档位名、容量单位数、内存上限、毫秒超时、
 *       规范版本、运行环境版本、五个摘要）——这些字段已从协议删除；指纹与
 *       操作号的绑定、比对核验只保留在 Python 沙箱的存储包里。</li>
 * </ul>
 */
class PythonSandboxGatewayServiceImplD14Test {

    private static final long STANDARD_MEMORY = 512L * 1024L * 1024L;

    private static PythonSandboxGatewayServiceImpl newGateway(RestTemplate restTemplate) {
        // 构造器为三客户端（long/short/workspace）；本类只走 createTask（long），
        // MockRestServiceServer 按请求拦截，三个 bean 传同一实例即可。
        PythonSandboxGatewayServiceImpl gateway =
                new PythonSandboxGatewayServiceImpl(restTemplate, restTemplate, restTemplate, new ObjectMapper());
        ReflectionTestUtils.setField(gateway, "sandboxUrl", "http://sandbox");
        // Production default: refuse create without operationId.
        ReflectionTestUtils.setField(gateway, "allowCreateWithoutOperationId", false);
        return gateway;
    }

    /**
     * 带操作号请求的最小完整形态：只设网关仍关心的六个字段（代码、操作号、
     * 指纹、档位名、内存上限、秒超时），其余留空。
     */
    private static ExecuteRequest.Builder completeKeyedBuilder() {
        return ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setOperationId("run-1:call-1:1")
                .setRequestFingerprint("sha256:" + "f".repeat(64))
                .setResourceClass("STANDARD")
                .setMemoryLimitBytes(STANDARD_MEMORY)
                .setTimeoutSeconds(60.0);
    }

    @Test
    void createTaskRejectsMissingOperationIdAsInvalidArgumentWithoutHttp() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(never(), requestTo("http://sandbox/tasks"));

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .build());

        server.verify();
        assertFalse(response.getError().isBlank());
        assertTrue(response.getError().contains("operationId is required"));
        assertFalse(response.getError().contains("allow-create-without-operation-id"),
                "caller-facing error must not expose config keys");
        assertTrue(response.hasErrorDetail());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory());
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
    }

    @Test
    void createTaskRejectsResourceClassOnlyWithoutOperationId() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(never(), requestTo("http://sandbox/tasks"));

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setResourceClass("STANDARD")
                .build());

        server.verify();
        assertTrue(response.getError().contains("operationId is required"));
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory());
    }

    @Test
    void createTaskRejectsWhitespaceOnlyOperationIdWithoutHttp() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(never(), requestTo("http://sandbox/tasks"));

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setOperationId("   ")
                .setResourceClass("STANDARD")
                .build());

        server.verify();
        assertTrue(response.getError().contains("operationId is required"));
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory());
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
    }

    // 带操作号但指纹格式不对：四种坏形态（无 sha256: 前缀、大写十六进制、
    // 少一位、完全不是摘要）都必须本地拒绝，不发 HTTP，error 文案点名
    // requestFingerprint。创建路径与取消路径共用同一条严格正则。
    @ParameterizedTest
    @ValueSource(strings = {
            "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
            "sha256:FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF",
            "sha256:ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
            "not-a-digest"
    })
    void createTaskRejectsMalformedRequestFingerprintWithoutHttp(String fingerprint) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(never(), requestTo("http://sandbox/tasks"));

        ExecuteResponse response = gateway.createTask(completeKeyedBuilder()
                .setRequestFingerprint(fingerprint)
                .build());

        server.verify();
        assertTrue(response.getError().contains("requestFingerprint"),
                "error must name the offending field; got: " + response.getError());
        assertEquals(
                SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT,
                response.getErrorDetail().getCategory());
        assertFalse(response.getErrorDetail().hasDownstreamHttpStatus());
    }

    @Test
    void createTaskWithKeyedBuilderForwardsKeyedIdentityGroup() {
        // 断言带操作号请求的完整线上形态：恰好 10 个键（含恒在的 dataset_ids/
        // libraries/两个 CSV 空串）。严格模式禁止任何多余键——容量单位数、
        // 毫秒超时、运行环境版本、规范版本、五个摘要键已经不存在于 DTO。
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andExpect(content().json("""
                        {
                          "dataset_ids": [],
                          "code": "print(1)",
                          "libraries": [],
                          "timeout_seconds": 60.0,
                          "paths_dataset_csv": "",
                          "path_manifest_csv": "",
                          "resource_class": "STANDARD",
                          "operation_id": "run-1:call-1:1",
                          "request_fingerprint": "sha256:ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                          "memory_limit_bytes": 536870912
                        }
                        """, true))
                .andRespond(withSuccess(
                        "{\"task_id\":\"t-d14\",\"status\":\"QUEUED\"}",
                        MediaType.APPLICATION_JSON));

        ExecuteResponse response = gateway.createTask(completeKeyedBuilder().build());

        server.verify();
        assertEquals("t-d14", response.getTaskId());
        assertTrue(response.getError().isBlank());
    }

    @Test
    void createTaskForwardsCustomPositiveMemoryLimitBytes() {
        // 内存上限原样透传（网关不硬编码任何档位字节数，也不校验它与档位名的
        // 对应关系——那个比对在 Python 沙箱）。
        long customMemory = 777L * 1024L * 1024L;
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andExpect(content().json("""
                        {
                          "operation_id": "run-1:call-1:1",
                          "memory_limit_bytes": 814743552
                        }
                        """, false))
                .andRespond(withSuccess(
                        "{\"task_id\":\"t-mem\",\"status\":\"QUEUED\"}",
                        MediaType.APPLICATION_JSON));

        ExecuteResponse response = gateway.createTask(completeKeyedBuilder()
                .setMemoryLimitBytes(customMemory)
                .build());

        server.verify();
        assertEquals("t-mem", response.getTaskId());
        assertTrue(response.getError().isBlank());
    }

    @Test
    void explicitNonProductionFlagAllowsKeylessCreate() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        ReflectionTestUtils.setField(gateway, "allowCreateWithoutOperationId", true);
        server.expect(once(), requestTo("http://sandbox/tasks"))
                .andRespond(withSuccess(
                        "{\"task_id\":\"t-legacy\",\"status\":\"QUEUED\"}",
                        MediaType.APPLICATION_JSON));

        ExecuteResponse response = gateway.createTask(ExecuteRequest.newBuilder()
                .setCode("print(1)")
                .setResourceClass("STANDARD")
                .build());

        server.verify();
        assertEquals("t-legacy", response.getTaskId());
    }
}

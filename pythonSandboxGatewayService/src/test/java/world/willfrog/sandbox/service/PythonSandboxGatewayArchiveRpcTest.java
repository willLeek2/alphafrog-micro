package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import world.willfrog.alphafrogmicro.sandbox.idl.ListExpiredWorkspaceVersionsRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ListWorkspaceVersionsResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.PersistWorkspaceVersionRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PersistWorkspaceVersionResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.RestoreWorkspaceVersionRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.RestoreWorkspaceVersionResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PythonSandboxGatewayArchiveRpcTest {

    @Test
    void persistKeepsHttp200BusinessErrorText() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(once(), requestTo("http://sandbox/workspaces/versions/persist"))
                .andRespond(withSuccess("""
                        {"result":"BUSY","error":"workspace containers still running"}
                        """, MediaType.APPLICATION_JSON));

        PersistWorkspaceVersionResponse response = gateway.persistWorkspaceVersion(
                PersistWorkspaceVersionRequest.newBuilder()
                        .setRunId("run-1")
                        .setWorkspaceId("ws-1")
                        .setIdempotencyKey("k")
                        .setUploadUrl("https://example.test/put")
                        .setObjectKey("alphafrog-sandbox-v1/run-1.tgz")
                        .setCompletedAt("2026-12-19T12:00:00Z")
                        .build());

        assertEquals("BUSY", response.getResult());
        assertEquals("workspace containers still running", response.getError());
        assertFalse(response.hasErrorDetail());
        server.verify();
    }

    @Test
    void persistKeepsSoftLimitAndSkippedEntries() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(once(), requestTo("http://sandbox/workspaces/versions/persist"))
                .andRespond(withSuccess("""
                        {"result":"CREATED","soft_limit_exceeded":true,"skipped":["fifo:pipe","outbound-symlink:out"]}
                        """, MediaType.APPLICATION_JSON));

        PersistWorkspaceVersionResponse response = gateway.persistWorkspaceVersion(
                PersistWorkspaceVersionRequest.newBuilder()
                        .setRunId("run-1")
                        .setWorkspaceId("ws-1")
                        .setIdempotencyKey("k")
                        .setUploadUrl("https://example.test/put")
                        .setDeleteUrl("https://example.test/delete")
                        .setObjectKey("alphafrog-sandbox-v1/run-1.tgz")
                        .setCompletedAt("2026-12-19T12:00:00Z")
                        .build());

        assertEquals("CREATED", response.getResult());
        assertEquals(true, response.getSoftLimitExceeded());
        assertEquals(List.of("fifo:pipe", "outbound-symlink:out"), response.getSkippedList());
        server.verify();
    }

    @Test
    void restoreKeepsMissingAsBusinessResult() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(once(), requestTo("http://sandbox/workspaces/versions/restore"))
                .andRespond(withSuccess("""
                        {"result":"MISSING","error":"workspace not found"}
                        """, MediaType.APPLICATION_JSON));

        RestoreWorkspaceVersionResponse response = gateway.restoreWorkspaceVersion(
                RestoreWorkspaceVersionRequest.newBuilder()
                        .setRunId("run-1")
                        .setWorkspaceId("ws-1")
                        .setVersionId("11111111-1111-1111-1111-111111111111")
                        .setDownloadUrl("https://example.test/get")
                        .setIdempotencyKey("restore-1")
                        .build());

        assertEquals("MISSING", response.getResult());
        assertEquals("workspace not found", response.getError());
        server.verify();
    }

    @Test
    void listExpiredForwardsPositivePageSize() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(once(), requestTo("http://sandbox/workspaces/versions/expired"))
                .andRespond(withSuccess("""
                        {"versions":[{"version_id":"11111111-1111-1111-1111-111111111111","object_key":"alphafrog-sandbox-v1/a.tgz"}]}
                        """, MediaType.APPLICATION_JSON));

        ListWorkspaceVersionsResponse response = gateway.listExpiredWorkspaceVersions(
                ListExpiredWorkspaceVersionsRequest.newBuilder()
                        .setPageSize(20)
                        .build());

        assertEquals(1, response.getVersionsCount());
        assertEquals("11111111-1111-1111-1111-111111111111",
                response.getVersions(0).getVersionId());
        server.verify();
    }

    private static PythonSandboxGatewayServiceImpl newGateway(RestTemplate restTemplate) {
        PythonSandboxGatewayServiceImpl gateway =
                new PythonSandboxGatewayServiceImpl(
                        restTemplate, restTemplate, restTemplate, restTemplate, new ObjectMapper());
        ReflectionTestUtils.setField(gateway, "sandboxUrl", "http://sandbox");
        return gateway;
    }
}

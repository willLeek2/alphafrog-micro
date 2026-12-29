package world.willfrog.sandbox.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import world.willfrog.alphafrogmicro.sandbox.idl.AbortSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.AbortSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.BeginSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.DeleteSandboxFileReply;
import world.willfrog.alphafrogmicro.sandbox.idl.DeleteSandboxFileRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteReply;
import world.willfrog.alphafrogmicro.sandbox.idl.FinishSandboxFileWriteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestReply;
import world.willfrog.alphafrogmicro.sandbox.idl.GetSkillCatalogDigestRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ListSandboxFilesReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ListSandboxFilesRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ReadSandboxFileChunkReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ReadSandboxFileChunkRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ReplaceSandboxFileTextReply;
import world.willfrog.alphafrogmicro.sandbox.idl.ReplaceSandboxFileTextRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileEntry;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileError;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxFileMatch;
import world.willfrog.alphafrogmicro.sandbox.idl.SearchSandboxFilesReply;
import world.willfrog.alphafrogmicro.sandbox.idl.SearchSandboxFilesRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkReply;
import world.willfrog.alphafrogmicro.sandbox.idl.WriteSandboxFileChunkRequest;
import world.willfrog.sandbox.config.RestTemplateConfig;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 平台 01 子项 A：网关 10 个「受控单文件接口」RPC 的单测。
 *
 * 覆盖四类契约：
 * 1. proto ↔ HTTP 映射：请求经 SandboxProtoJsonCodec 转成 snake_case JSON，bytes
 *    字段走标准 Base64，repeated 嵌套消息（entries / matches / skipped_reasons）
 *    与全部 reply 字段无损解码；
 * 2. 超时档位：short（10 秒）/ workspace（120 秒）/ archive（600 秒）三档既有
 *    RestTemplate 各司其职，用四个互相独立的客户端严格 mock 证明不串档；
 * 3. 业务错误透传：HTTP 200 + {"error":{code,message,retryable}} 原样进入
 *    reply.error，retryable 按沙箱给的值透传（true/false 都保留）；
 * 4. 传输/HTTP 故障分类：连接失败、超时、连接池租借超时、5xx、4xx、损坏应答
 *    映射为稳定的非业务错误码（SANDBOX_UNAVAILABLE / SANDBOX_TIMEOUT /
 *    SANDBOX_OVERLOADED / DOWNSTREAM_FAILURE / INVALID_ARGUMENT / CONFLICT /
 *    NOT_FOUND），传输类故障一律 retryable=true，绝不误报成沙箱业务错误码；
 * 5. 既有的 validateTimeoutConfiguration 排序校验保持不变。
 */
class PythonSandboxGatewayFileRpcTest {

    // ------------------------------------------------------------------
    // 1. 10 个 RPC 的 proto ↔ HTTP 映射
    // ------------------------------------------------------------------

    @Test
    void listSandboxFilesMapsRequestToSnakeCaseJsonAndDecodesEntries() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/list"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "run_id": "run-1",
                          "workspace_id": "ws-1",
                          "workspace_generation": "gen-7",
                          "path": "/sandbox/workspace/data",
                          "root": "workspace",
                          "pattern": "*.csv",
                          "recursive": true,
                          "max_entries": 500
                        }
                        """, true))
                .andRespond(withSuccess("""
                        {
                          "entries": [
                            {"name":"a.csv","type":"file","size":123,"mtime":1700000000,
                             "path":"/sandbox/workspace/data/a.csv"},
                            {"name":"sub","type":"dir","size":0,"mtime":1700000001,
                             "path":"/sandbox/workspace/data/sub"}
                          ],
                          "truncated": true,
                          "error": null
                        }
                        """, MediaType.APPLICATION_JSON));

        ListSandboxFilesReply reply = gateway.listSandboxFiles(ListSandboxFilesRequest.newBuilder()
                .setRunId("run-1")
                .setWorkspaceId("ws-1")
                .setWorkspaceGeneration("gen-7")
                .setPath("/sandbox/workspace/data")
                .setRoot("workspace")
                .setPattern("*.csv")
                .setRecursive(true)
                .setMaxEntries(500)
                .build());

        server.verify();
        assertFalse(reply.hasError());
        assertTrue(reply.getTruncated());
        assertEquals(2, reply.getEntriesCount());
        SandboxFileEntry first = reply.getEntries(0);
        assertEquals("a.csv", first.getName());
        assertEquals("file", first.getType());
        assertEquals(123L, first.getSize());
        assertEquals(1700000000L, first.getMtime());
        assertEquals("/sandbox/workspace/data/a.csv", first.getPath());
        SandboxFileEntry second = reply.getEntries(1);
        assertEquals("sub", second.getName());
        assertEquals("dir", second.getType());
        assertEquals("/sandbox/workspace/data/sub", second.getPath());
    }

    @Test
    void readSandboxFileChunkMapsAllRequestAndReplyFields() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/read"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "run_id": "run-2",
                          "workspace_id": "ws-2",
                          "path": "/sandbox/input/manifests/m.csv",
                          "root": "input",
                          "input_root": "manifests",
                          "start_line": 3,
                          "start_byte_offset": 12,
                          "max_lines": 50,
                          "max_bytes": 4096
                        }
                        """, true))
                .andRespond(withSuccess("""
                        {
                          "text": "line3-prefix",
                          "start_line": 3,
                          "start_byte_offset": 12,
                          "line_count": 1,
                          "total_lines": 10,
                          "total_bytes": 9876,
                          "next_line": 3,
                          "next_byte_offset": 24,
                          "eof": false,
                          "truncated_by_bytes": true,
                          "line_truncated": true
                        }
                        """, MediaType.APPLICATION_JSON));

        ReadSandboxFileChunkReply reply = gateway.readSandboxFileChunk(
                ReadSandboxFileChunkRequest.newBuilder()
                        .setRunId("run-2")
                        .setWorkspaceId("ws-2")
                        .setPath("/sandbox/input/manifests/m.csv")
                        .setRoot("input")
                        .setInputRoot("manifests")
                        .setStartLine(3)
                        .setStartByteOffset(12)
                        .setMaxLines(50)
                        .setMaxBytes(4096)
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals("line3-prefix", reply.getText());
        assertEquals(3, reply.getStartLine());
        assertEquals(12, reply.getStartByteOffset());
        assertEquals(1, reply.getLineCount());
        assertEquals(10, reply.getTotalLines());
        assertEquals(9876L, reply.getTotalBytes());
        assertEquals(3, reply.getNextLine());
        assertEquals(24, reply.getNextByteOffset());
        assertFalse(reply.getEof());
        assertTrue(reply.getTruncatedByBytes());
        assertTrue(reply.getLineTruncated());
    }

    @Test
    void beginSandboxFileWriteMapsRequestAndUploadId() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        String sha256 = "a".repeat(64);

        server.expect(once(), requestTo("http://sandbox/workspace-files/write/begin"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "run_id": "run-3",
                          "workspace_id": "ws-3",
                          "workspace_generation": "gen-3",
                          "path": "/sandbox/workspace/out/big.bin",
                          "total_size": 30000000,
                          "expected_sha256": "%s"
                        }
                        """.formatted(sha256), true))
                .andRespond(withSuccess("""
                        {"upload_id":"upload-123"}
                        """, MediaType.APPLICATION_JSON));

        BeginSandboxFileWriteReply reply = gateway.beginSandboxFileWrite(
                BeginSandboxFileWriteRequest.newBuilder()
                        .setRunId("run-3")
                        .setWorkspaceId("ws-3")
                        .setWorkspaceGeneration("gen-3")
                        .setPath("/sandbox/workspace/out/big.bin")
                        .setTotalSize(30_000_000L)
                        .setExpectedSha256(sha256)
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals("upload-123", reply.getUploadId());
    }

    @Test
    void writeSandboxFileChunkEncodesBytesAsStandardBase64AndMapsReply() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        // 故意切成非 UTF-8 码点边界并含 0x00，证明网关按原始字节做 Base64 透传。
        byte[] raw = new byte[] {(byte) 0xE4, (byte) 0xB8, (byte) 0xAD, 0x00, (byte) 0xFF};
        String base64 = Base64.getEncoder().encodeToString(raw);

        server.expect(once(), requestTo("http://sandbox/workspace-files/write/chunk"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "upload_id": "upload-123",
                          "offset": 1048576,
                          "data": "%s"
                        }
                        """.formatted(base64), true))
                .andRespond(withSuccess("""
                        {"bytes_written":1048581}
                        """, MediaType.APPLICATION_JSON));

        WriteSandboxFileChunkReply reply = gateway.writeSandboxFileChunk(
                WriteSandboxFileChunkRequest.newBuilder()
                        .setUploadId("upload-123")
                        .setOffset(1048576L)
                        .setData(ByteString.copyFrom(raw))
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals(1048581L, reply.getBytesWritten());
    }

    @Test
    void finishSandboxFileWriteMapsRequestAndReply() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        String sha256 = "0123456789abcdef".repeat(4);

        server.expect(once(), requestTo("http://sandbox/workspace-files/write/finish"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "upload_id": "upload-123",
                          "sha256": "%s"
                        }
                        """.formatted(sha256), true))
                .andRespond(withSuccess("""
                        {
                          "path": "/sandbox/workspace/out/big.bin",
                          "size_bytes": 30000000,
                          "created": true
                        }
                        """, MediaType.APPLICATION_JSON));

        FinishSandboxFileWriteReply reply = gateway.finishSandboxFileWrite(
                FinishSandboxFileWriteRequest.newBuilder()
                        .setUploadId("upload-123")
                        .setSha256(sha256)
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals("/sandbox/workspace/out/big.bin", reply.getPath());
        assertEquals(30_000_000L, reply.getSizeBytes());
        assertTrue(reply.getCreated());
    }

    @Test
    void abortSandboxFileWriteMapsRequestAndSuccessReply() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/write/abort"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"upload_id":"upload-123"}
                        """, true))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        AbortSandboxFileWriteReply reply = gateway.abortSandboxFileWrite(
                AbortSandboxFileWriteRequest.newBuilder()
                        .setUploadId("upload-123")
                        .build());

        server.verify();
        assertFalse(reply.hasError());
    }

    @Test
    void replaceSandboxFileTextMapsRequestAndReply() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/replace"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "run_id": "run-4",
                          "workspace_id": "ws-4",
                          "path": "/sandbox/workspace/a.txt",
                          "old_text": "alpha\\nbeta",
                          "new_text": "gamma",
                          "expected_replacements": 2
                        }
                        """, true))
                .andRespond(withSuccess("""
                        {"replacements":2,"size_bytes":42}
                        """, MediaType.APPLICATION_JSON));

        ReplaceSandboxFileTextReply reply = gateway.replaceSandboxFileText(
                ReplaceSandboxFileTextRequest.newBuilder()
                        .setRunId("run-4")
                        .setWorkspaceId("ws-4")
                        .setPath("/sandbox/workspace/a.txt")
                        .setOldText("alpha\nbeta")
                        .setNewText("gamma")
                        .setExpectedReplacements(2)
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals(2, reply.getReplacements());
        assertEquals(42L, reply.getSizeBytes());
    }

    @Test
    void deleteSandboxFileMapsRequestAndDeletedFlag() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/delete"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "run_id": "run-5",
                          "workspace_id": "ws-5",
                          "path": "/sandbox/workspace/tmp.txt"
                        }
                        """, true))
                .andRespond(withSuccess("""
                        {"deleted":true,"path":"/sandbox/workspace/tmp.txt"}
                        """, MediaType.APPLICATION_JSON));

        DeleteSandboxFileReply reply = gateway.deleteSandboxFile(
                DeleteSandboxFileRequest.newBuilder()
                        .setRunId("run-5")
                        .setWorkspaceId("ws-5")
                        .setPath("/sandbox/workspace/tmp.txt")
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertTrue(reply.getDeleted());
        assertEquals("/sandbox/workspace/tmp.txt", reply.getPath());
    }

    @Test
    void searchSandboxFilesMapsMatchesAndSkippedReasons() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {
                          "run_id": "run-6",
                          "workspace_id": "ws-6",
                          "path": "/sandbox/workspace",
                          "pattern": "[A-Z]+\\\\d+",
                          "regex": true,
                          "case_sensitive": true,
                          "max_matches": 50,
                          "max_file_bytes": 1048576
                        }
                        """, true))
                .andRespond(withSuccess("""
                        {
                          "matches": [
                            {"path":"/sandbox/workspace/a.txt","line_number":2,"line_text":"ABC123"},
                            {"path":"/sandbox/workspace/b.txt","line_number":9,"line_text":"XYZ9"}
                          ],
                          "match_count": 2,
                          "truncated": false,
                          "skipped_files": 3,
                          "skipped_reasons": {
                            "binary": 1,
                            "too_large": 1,
                            "symlink": 1,
                            "special": 0
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        SearchSandboxFilesReply reply = gateway.searchSandboxFiles(
                SearchSandboxFilesRequest.newBuilder()
                        .setRunId("run-6")
                        .setWorkspaceId("ws-6")
                        .setPath("/sandbox/workspace")
                        .setPattern("[A-Z]+\\d+")
                        .setRegex(true)
                        .setCaseSensitive(true)
                        .setMaxMatches(50)
                        .setMaxFileBytes(1_048_576L)
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals(2, reply.getMatchCount());
        assertFalse(reply.getTruncated());
        assertEquals(3, reply.getSkippedFiles());
        assertEquals(2, reply.getMatchesCount());
        SandboxFileMatch first = reply.getMatches(0);
        assertEquals("/sandbox/workspace/a.txt", first.getPath());
        assertEquals(2, first.getLineNumber());
        assertEquals("ABC123", first.getLineText());
        SandboxFileMatch second = reply.getMatches(1);
        assertEquals("/sandbox/workspace/b.txt", second.getPath());
        assertEquals(9, second.getLineNumber());
        assertEquals("XYZ9", second.getLineText());
        assertTrue(reply.hasSkippedReasons());
        assertEquals(1, reply.getSkippedReasons().getBinary());
        assertEquals(1, reply.getSkippedReasons().getTooLarge());
        assertEquals(1, reply.getSkippedReasons().getSymlink());
        assertEquals(0, reply.getSkippedReasons().getSpecial());
    }

    @Test
    void searchSandboxFilesWithoutSkippedReasonsKeepsSubMessageAbsent() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        // Python 成功应答会显式带 "error": null 与 "skipped_reasons": null（Pydantic 默认
        // 输出 null），codec 必须跳过 null 键，不伪造成 hasError()/hasSkippedReasons()。
        server.expect(once(), requestTo("http://sandbox/workspace-files/search"))
                .andRespond(withSuccess("""
                        {"matches":[],"match_count":0,"truncated":false,"skipped_files":0,
                         "skipped_reasons":null,"error":null}
                        """, MediaType.APPLICATION_JSON));

        SearchSandboxFilesReply reply = gateway.searchSandboxFiles(
                SearchSandboxFilesRequest.newBuilder()
                        .setRunId("run-6")
                        .setWorkspaceId("ws-6")
                        .setPath("/sandbox/workspace")
                        .setPattern("needle")
                        .build());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals(0, reply.getMatchesCount());
        assertFalse(reply.hasSkippedReasons());
    }

    @Test
    void getSkillCatalogDigestPostsEmptyObjectAndDecodesReply() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/skill-catalog-digest"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{}", true))
                .andRespond(withSuccess("""
                        {
                          "digest": "sha256:abcdef",
                          "file_count": 12,
                          "total_bytes": 3456,
                          "configured": true
                        }
                        """, MediaType.APPLICATION_JSON));

        GetSkillCatalogDigestReply reply = gateway.getSkillCatalogDigest(
                GetSkillCatalogDigestRequest.getDefaultInstance());

        server.verify();
        assertFalse(reply.hasError());
        assertEquals("sha256:abcdef", reply.getDigest());
        assertEquals(12L, reply.getFileCount());
        assertEquals(3456L, reply.getTotalBytes());
        assertTrue(reply.getConfigured());
    }

    // ------------------------------------------------------------------
    // 2. 超时档位：short / workspace / archive 三档既有客户端各自归位
    // ------------------------------------------------------------------

    private static Stream<Arguments> tierCases() {
        return Stream.of(
                tierCase("listSandboxFiles", "short", "/workspace-files/list",
                        g -> g.listSandboxFiles(minimalListRequest()).getError().getCode()),
                tierCase("readSandboxFileChunk", "short", "/workspace-files/read",
                        g -> g.readSandboxFileChunk(minimalReadRequest()).getError().getCode()),
                tierCase("writeSandboxFileChunk", "short", "/workspace-files/write/chunk",
                        g -> g.writeSandboxFileChunk(minimalChunkRequest()).getError().getCode()),
                tierCase("abortSandboxFileWrite", "short", "/workspace-files/write/abort",
                        g -> g.abortSandboxFileWrite(minimalAbortRequest()).getError().getCode()),
                tierCase("beginSandboxFileWrite", "workspace", "/workspace-files/write/begin",
                        g -> g.beginSandboxFileWrite(minimalBeginRequest()).getError().getCode()),
                tierCase("finishSandboxFileWrite", "workspace", "/workspace-files/write/finish",
                        g -> g.finishSandboxFileWrite(minimalFinishRequest()).getError().getCode()),
                tierCase("replaceSandboxFileText", "workspace", "/workspace-files/replace",
                        g -> g.replaceSandboxFileText(minimalReplaceRequest()).getError().getCode()),
                tierCase("deleteSandboxFile", "workspace", "/workspace-files/delete",
                        g -> g.deleteSandboxFile(minimalDeleteRequest()).getError().getCode()),
                tierCase("searchSandboxFiles", "archive", "/workspace-files/search",
                        g -> g.searchSandboxFiles(minimalSearchRequest()).getError().getCode()),
                tierCase("getSkillCatalogDigest", "archive", "/workspace-files/skill-catalog-digest",
                        g -> g.getSkillCatalogDigest(minimalDigestRequest()).getError().getCode())
        );
    }

    private static Arguments tierCase(String name, String tier, String route,
                                      Function<PythonSandboxGatewayServiceImpl, String> invoke) {
        return Arguments.of(name, tier, route, invoke);
    }

    @ParameterizedTest(name = "[{index}] {0} 走 {1} 档客户端")
    @MethodSource("tierCases")
    void eachFileRpcUsesOnlyItsExpectedTimeoutTierClient(String name, String tier, String route,
            Function<PythonSandboxGatewayServiceImpl, String> invokeAndGetErrorCode) {
        DistinctClients clients = new DistinctClients();
        // 只有期望档位的客户端设置匹配；其余三个严格 mock 收到任何请求都会失败。
        clients.serverFor(tier).expect(once(), requestTo("http://sandbox" + route))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        String errorCode = invokeAndGetErrorCode.apply(clients.gateway());

        assertEquals("", errorCode, name + " 的正常应答不应带 error");
        clients.verifyAll();
    }

    // ------------------------------------------------------------------
    // 3. 业务错误透传（HTTP 200 + error 对象）
    // ------------------------------------------------------------------

    private static Stream<Arguments> allFileRpcs() {
        return Stream.of(
                fileRpcCase("listSandboxFiles", "/workspace-files/list",
                        g -> g.listSandboxFiles(minimalListRequest()).getError()),
                fileRpcCase("readSandboxFileChunk", "/workspace-files/read",
                        g -> g.readSandboxFileChunk(minimalReadRequest()).getError()),
                fileRpcCase("beginSandboxFileWrite", "/workspace-files/write/begin",
                        g -> g.beginSandboxFileWrite(minimalBeginRequest()).getError()),
                fileRpcCase("writeSandboxFileChunk", "/workspace-files/write/chunk",
                        g -> g.writeSandboxFileChunk(minimalChunkRequest()).getError()),
                fileRpcCase("finishSandboxFileWrite", "/workspace-files/write/finish",
                        g -> g.finishSandboxFileWrite(minimalFinishRequest()).getError()),
                fileRpcCase("abortSandboxFileWrite", "/workspace-files/write/abort",
                        g -> g.abortSandboxFileWrite(minimalAbortRequest()).getError()),
                fileRpcCase("replaceSandboxFileText", "/workspace-files/replace",
                        g -> g.replaceSandboxFileText(minimalReplaceRequest()).getError()),
                fileRpcCase("deleteSandboxFile", "/workspace-files/delete",
                        g -> g.deleteSandboxFile(minimalDeleteRequest()).getError()),
                fileRpcCase("searchSandboxFiles", "/workspace-files/search",
                        g -> g.searchSandboxFiles(minimalSearchRequest()).getError()),
                fileRpcCase("getSkillCatalogDigest", "/workspace-files/skill-catalog-digest",
                        g -> g.getSkillCatalogDigest(minimalDigestRequest()).getError())
        );
    }

    private static Arguments fileRpcCase(String name, String route,
                                         Function<PythonSandboxGatewayServiceImpl, SandboxFileError> invoke) {
        return Arguments.of(name, route, invoke);
    }

    @ParameterizedTest(name = "[{index}] {0} 透传业务错误 code/message/retryable")
    @MethodSource("allFileRpcs")
    void businessErrorIsPassedThroughForEveryRpc(String name, String route,
            Function<PythonSandboxGatewayServiceImpl, SandboxFileError> invoke) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox" + route))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {
                          "error": {
                            "code": "WORKSPACE_BUSY",
                            "message": "工作区正在执行沙箱任务或另一个写操作，请稍后重试",
                            "retryable": true
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        SandboxFileError error = invoke.apply(gateway);

        server.verify();
        assertEquals("WORKSPACE_BUSY", error.getCode(), name + " 的 error.code 必须原样透传");
        assertEquals("工作区正在执行沙箱任务或另一个写操作，请稍后重试", error.getMessage(),
                name + " 的 error.message 必须原样透传");
        assertTrue(error.getRetryable(), name + " 的 retryable=true 必须原样透传");
    }

    @Test
    void nonRetryableBusinessErrorPreservesRetryableFalse() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/list"))
                .andRespond(withSuccess("""
                        {
                          "error": {
                            "code": "PATH_TRAVERSAL",
                            "message": "不允许上级路径跳转：/sandbox/workspace/../skills/a.md",
                            "retryable": false
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        ListSandboxFilesReply reply = gateway.listSandboxFiles(minimalListRequest());

        server.verify();
        assertTrue(reply.hasError());
        assertEquals("PATH_TRAVERSAL", reply.getError().getCode());
        assertEquals("不允许上级路径跳转：/sandbox/workspace/../skills/a.md",
                reply.getError().getMessage());
        assertFalse(reply.getError().getRetryable(), "retryable=false 必须保持 false");
    }

    @Test
    void retryableOmittedInBusinessErrorDefaultsToFalse() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        server.expect(once(), requestTo("http://sandbox/workspace-files/delete"))
                .andRespond(withSuccess("""
                        {"error":{"code":"IS_DIRECTORY","message":"目标是目录，只允许删除常规文件"}}
                        """, MediaType.APPLICATION_JSON));

        DeleteSandboxFileReply reply = gateway.deleteSandboxFile(minimalDeleteRequest());

        server.verify();
        assertTrue(reply.hasError());
        assertEquals("IS_DIRECTORY", reply.getError().getCode());
        assertFalse(reply.getError().getRetryable());
    }

    // ------------------------------------------------------------------
    // 4. 传输 / HTTP / 损坏应答的分类（不误报为业务错误）
    // ------------------------------------------------------------------

    @Test
    void readTimeoutMapsToSandboxTimeoutWithRetryableTrue() {
        SandboxFileError error = callAgainstMock("/workspace-files/read",
                request -> {
                    throw new ResourceAccessException(
                            "I/O error on POST request: Read timed out",
                            new SocketTimeoutException("Read timed out"));
                },
                g -> g.readSandboxFileChunk(minimalReadRequest()).getError());

        assertEquals("SANDBOX_TIMEOUT", error.getCode());
        assertTrue(error.getRetryable());
        assertFalse(error.getMessage().isBlank());
    }

    @Test
    void transportFailureMapsToSandboxUnavailableWithRetryableTrue() {
        SandboxFileError error = callAgainstMock("/workspace-files/delete",
                request -> {
                    throw new ResourceAccessException(
                            "I/O error on POST request: sandbox.local",
                            new UnknownHostException("sandbox.local"));
                },
                g -> g.deleteSandboxFile(minimalDeleteRequest()).getError());

        assertEquals("SANDBOX_UNAVAILABLE", error.getCode());
        assertTrue(error.getRetryable());
        assertFalse(error.getMessage().isBlank());
    }

    @Test
    void connectionPoolLeaseTimeoutMapsToSandboxOverloadedWithRetryableTrue() {
        SandboxFileError error = callAgainstMock("/workspace-files/search",
                request -> {
                    throw new ResourceAccessException(
                            "I/O error on POST request: Timeout waiting for connection from pool",
                            new org.apache.hc.core5.http.ConnectionRequestTimeoutException(
                                    "Timeout waiting for connection from pool"));
                },
                g -> g.searchSandboxFiles(minimalSearchRequest()).getError());

        assertEquals("SANDBOX_OVERLOADED", error.getCode());
        assertTrue(error.getRetryable());
    }

    @Test
    void downstream503MapsToSandboxOverloadedWithRetryableTrue() {
        SandboxFileError error = callAgainstMock("/workspace-files/write/begin",
                withStatus(HttpStatus.SERVICE_UNAVAILABLE),
                g -> g.beginSandboxFileWrite(minimalBeginRequest()).getError());

        assertEquals("SANDBOX_OVERLOADED", error.getCode());
        assertTrue(error.getRetryable());
    }

    @Test
    void downstream504MapsToDownstreamFailureNotGatewayTimeout() {
        // 与既有 D13 分类一致：下游已应答 504 属于 DOWNSTREAM_FAILURE，
        // 不是网关自身等待超时（SANDBOX_TIMEOUT）。
        SandboxFileError error = callAgainstMock("/workspace-files/write/finish",
                withStatus(HttpStatus.GATEWAY_TIMEOUT),
                g -> g.finishSandboxFileWrite(minimalFinishRequest()).getError());

        assertEquals("DOWNSTREAM_FAILURE", error.getCode());
        assertNotEquals("SANDBOX_TIMEOUT", error.getCode());
        assertTrue(error.getRetryable());
    }

    @Test
    void downstream500MapsToDownstreamFailureWithRetryableTrue() {
        SandboxFileError error = callAgainstMock("/workspace-files/search",
                withStatus(HttpStatus.INTERNAL_SERVER_ERROR),
                g -> g.searchSandboxFiles(minimalSearchRequest()).getError());

        assertEquals("DOWNSTREAM_FAILURE", error.getCode());
        assertTrue(error.getRetryable());
    }

    @Test
    void downstream400And422MapToNonRetryableInvalidArgument() {
        SandboxFileError badRequest = callAgainstMock("/workspace-files/list",
                withStatus(HttpStatus.BAD_REQUEST),
                g -> g.listSandboxFiles(minimalListRequest()).getError());
        assertEquals("INVALID_ARGUMENT", badRequest.getCode());
        assertFalse(badRequest.getRetryable());

        SandboxFileError unprocessable = callAgainstMock("/workspace-files/replace",
                withStatus(HttpStatus.UNPROCESSABLE_ENTITY),
                g -> g.replaceSandboxFileText(minimalReplaceRequest()).getError());
        assertEquals("INVALID_ARGUMENT", unprocessable.getCode());
        assertFalse(unprocessable.getRetryable());
    }

    @Test
    void downstream409And404MapToNonRetryableConflictAndNotFound() {
        SandboxFileError conflict = callAgainstMock("/workspace-files/write/begin",
                withStatus(HttpStatus.CONFLICT),
                g -> g.beginSandboxFileWrite(minimalBeginRequest()).getError());
        assertEquals("CONFLICT", conflict.getCode());
        assertFalse(conflict.getRetryable());

        SandboxFileError notFound = callAgainstMock("/workspace-files/write/abort",
                withStatus(HttpStatus.NOT_FOUND),
                g -> g.abortSandboxFileWrite(minimalAbortRequest()).getError());
        assertEquals("NOT_FOUND", notFound.getCode());
        assertFalse(notFound.getRetryable());
    }

    @Test
    void downstream401MapsToNonRetryableDownstreamFailure() {
        // 与既有 workspace RPC 一致：未明确映射的 4xx（含 401/403）不得冒充业务参数错误。
        SandboxFileError error = callAgainstMock("/workspace-files/skill-catalog-digest",
                withStatus(HttpStatus.UNAUTHORIZED),
                g -> g.getSkillCatalogDigest(minimalDigestRequest()).getError());

        assertEquals("DOWNSTREAM_FAILURE", error.getCode());
        assertFalse(error.getRetryable());
    }

    @Test
    void nonObjectHttp200BodyMapsToRetryableDownstreamFailure() {
        SandboxFileError error = callAgainstMock("/workspace-files/list",
                withSuccess("[]", MediaType.APPLICATION_JSON),
                g -> g.listSandboxFiles(minimalListRequest()).getError());

        assertEquals("DOWNSTREAM_FAILURE", error.getCode());
        assertTrue(error.getRetryable());
    }

    @Test
    void malformedHttp200BodyMapsToRetryableDownstreamFailure() {
        SandboxFileError malformedField = callAgainstMock("/workspace-files/list",
                withSuccess("{\"entries\":\"not-an-array\"}", MediaType.APPLICATION_JSON),
                g -> g.listSandboxFiles(minimalListRequest()).getError());
        assertEquals("DOWNSTREAM_FAILURE", malformedField.getCode());
        assertTrue(malformedField.getRetryable());
        assertFalse(malformedField.getMessage().isBlank());

        SandboxFileError emptyBody = callAgainstMock("/workspace-files/list",
                withSuccess("", MediaType.APPLICATION_JSON),
                g -> g.listSandboxFiles(minimalListRequest()).getError());
        assertEquals("DOWNSTREAM_FAILURE", emptyBody.getCode());
        assertTrue(emptyBody.getRetryable());
        assertFalse(emptyBody.getMessage().isBlank());
    }

    @Test
    void transportErrorsNeverUseSandboxBusinessErrorCodes() {
        SandboxFileError timeout = callAgainstMock("/workspace-files/list",
                request -> {
                    throw new ResourceAccessException(
                            "I/O error on POST request: Read timed out",
                            new SocketTimeoutException("Read timed out"));
                },
                g -> g.listSandboxFiles(minimalListRequest()).getError());
        for (String businessCode : java.util.List.of(
                "PATH_OUT_OF_SCOPE", "PATH_TRAVERSAL", "WORKSPACE_BUSY", "FILE_TOO_LARGE",
                "IS_DIRECTORY", "UPLOAD_NOT_FOUND")) {
            assertNotEquals(businessCode, timeout.getCode());
        }
        assertEquals("SANDBOX_TIMEOUT", timeout.getCode());
    }

    @Test
    void nullRequestIsRejectedLocallyWithoutHttpCall() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);

        ListSandboxFilesReply reply = gateway.listSandboxFiles(null);

        server.verify();
        assertTrue(reply.hasError());
        assertEquals("INVALID_ARGUMENT", reply.getError().getCode());
        assertFalse(reply.getError().getRetryable());
    }

    // ------------------------------------------------------------------
    // 5. validateTimeoutConfiguration 原校验不变（含三档排序）
    // ------------------------------------------------------------------

    @Test
    void timeoutValidationAcceptsFrozenThreeTierDefaults() {
        // connect=5s, short=10s, workspace=2min, archive=10min, long=35min,
        // max=30min, margin=5min, pool 200/200/2000。
        RestTemplateConfig.validateTimeoutConfiguration(
                5000, 10000, 120000, 600000, 2100000, 1800000, 300000, 200, 200, 2000);
    }

    @Test
    void timeoutValidationStillEnforcesStrictOrderIncludingArchiveTier() {
        IllegalArgumentException archiveNotAboveWorkspace = assertThrows(
                IllegalArgumentException.class,
                () -> RestTemplateConfig.validateTimeoutConfiguration(
                        5000, 10000, 120000, 120000, 2100000, 1800000, 300000, 200, 200, 2000));
        assertTrue(archiveNotAboveWorkspace.getMessage().contains("archive-read-timeout-millis"),
                "archive 必须严格大于 workspace；got: " + archiveNotAboveWorkspace.getMessage());

        IllegalArgumentException archiveNotBelowLong = assertThrows(
                IllegalArgumentException.class,
                () -> RestTemplateConfig.validateTimeoutConfiguration(
                        5000, 10000, 120000, 2100000, 2100000, 1800000, 300000, 200, 200, 2000));
        assertTrue(archiveNotBelowLong.getMessage().contains("archive-read-timeout-millis"),
                "archive 必须严格小于 long；got: " + archiveNotBelowLong.getMessage());
    }

    @Test
    void legacyNineArgTimeoutValidationStillWorksWithArchiveDefault() {
        // 旧 9 参重载默认 archive=600000：合法默认值通过；long 不足仍被拒绝。
        RestTemplateConfig.validateTimeoutConfiguration(
                5000, 10000, 120000, 2100000, 1800000, 300000, 200, 200, 2000);
        IllegalArgumentException longTooShort = assertThrows(
                IllegalArgumentException.class,
                () -> RestTemplateConfig.validateTimeoutConfiguration(
                        5000, 10000, 120000, 600000, 1800000, 300000, 200, 200, 2000));
        assertTrue(longTooShort.getMessage().contains("long-read-timeout-millis"));
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    private static PythonSandboxGatewayServiceImpl newGateway(RestTemplate restTemplate) {
        return newGateway(restTemplate, restTemplate, restTemplate, restTemplate);
    }

    private static PythonSandboxGatewayServiceImpl newGateway(
            RestTemplate longClient, RestTemplate shortClient,
            RestTemplate workspaceClient, RestTemplate archiveClient) {
        PythonSandboxGatewayServiceImpl gateway = new PythonSandboxGatewayServiceImpl(
                longClient, shortClient, workspaceClient, archiveClient, new ObjectMapper());
        ReflectionTestUtils.setField(gateway, "sandboxUrl", "http://sandbox");
        return gateway;
    }

    private static SandboxFileError callAgainstMock(
            String route,
            ResponseCreator responseCreator,
            Function<PythonSandboxGatewayServiceImpl, SandboxFileError> invoke) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        PythonSandboxGatewayServiceImpl gateway = newGateway(restTemplate);
        server.expect(once(), requestTo("http://sandbox" + route))
                .andExpect(method(HttpMethod.POST))
                .andRespond(responseCreator);
        SandboxFileError error = invoke.apply(gateway);
        server.verify();
        return error;
    }

    private static ListSandboxFilesRequest minimalListRequest() {
        return ListSandboxFilesRequest.newBuilder()
                .setRunId("run-1").setWorkspaceId("ws-1")
                .setPath("/sandbox/workspace/a.txt").build();
    }

    private static ReadSandboxFileChunkRequest minimalReadRequest() {
        return ReadSandboxFileChunkRequest.newBuilder()
                .setRunId("run-1").setWorkspaceId("ws-1")
                .setPath("/sandbox/workspace/a.txt").setStartLine(1).build();
    }

    private static BeginSandboxFileWriteRequest minimalBeginRequest() {
        return BeginSandboxFileWriteRequest.newBuilder()
                .setRunId("run-1").setWorkspaceId("ws-1")
                .setPath("/sandbox/workspace/a.txt").setTotalSize(5).build();
    }

    private static WriteSandboxFileChunkRequest minimalChunkRequest() {
        return WriteSandboxFileChunkRequest.newBuilder()
                .setUploadId("upload-1").setOffset(0)
                .setData(ByteString.copyFrom("hello", StandardCharsets.UTF_8)).build();
    }

    private static FinishSandboxFileWriteRequest minimalFinishRequest() {
        return FinishSandboxFileWriteRequest.newBuilder()
                .setUploadId("upload-1").setSha256("0".repeat(64)).build();
    }

    private static AbortSandboxFileWriteRequest minimalAbortRequest() {
        return AbortSandboxFileWriteRequest.newBuilder().setUploadId("upload-1").build();
    }

    private static ReplaceSandboxFileTextRequest minimalReplaceRequest() {
        return ReplaceSandboxFileTextRequest.newBuilder()
                .setRunId("run-1").setWorkspaceId("ws-1")
                .setPath("/sandbox/workspace/a.txt")
                .setOldText("a").setNewText("b").setExpectedReplacements(1).build();
    }

    private static DeleteSandboxFileRequest minimalDeleteRequest() {
        return DeleteSandboxFileRequest.newBuilder()
                .setRunId("run-1").setWorkspaceId("ws-1")
                .setPath("/sandbox/workspace/a.txt").build();
    }

    private static SearchSandboxFilesRequest minimalSearchRequest() {
        return SearchSandboxFilesRequest.newBuilder()
                .setRunId("run-1").setWorkspaceId("ws-1")
                .setPath("/sandbox/workspace").setPattern("needle").build();
    }

    private static GetSkillCatalogDigestRequest minimalDigestRequest() {
        return GetSkillCatalogDigestRequest.getDefaultInstance();
    }

    /** 四个互相独立、各自严格 mock 的 RestTemplate，用于证明超时档位不串档。 */
    private static final class DistinctClients {
        private final RestTemplate longClient = new RestTemplate();
        private final RestTemplate shortClient = new RestTemplate();
        private final RestTemplate workspaceClient = new RestTemplate();
        private final RestTemplate archiveClient = new RestTemplate();
        private final MockRestServiceServer longServer =
                MockRestServiceServer.createServer(longClient);
        private final MockRestServiceServer shortServer =
                MockRestServiceServer.createServer(shortClient);
        private final MockRestServiceServer workspaceServer =
                MockRestServiceServer.createServer(workspaceClient);
        private final MockRestServiceServer archiveServer =
                MockRestServiceServer.createServer(archiveClient);

        private PythonSandboxGatewayServiceImpl gateway() {
            return newGateway(longClient, shortClient, workspaceClient, archiveClient);
        }

        private MockRestServiceServer serverFor(String tier) {
            return switch (tier) {
                case "short" -> shortServer;
                case "workspace" -> workspaceServer;
                case "archive" -> archiveServer;
                case "long" -> longServer;
                default -> throw new IllegalArgumentException("未知超时档位: " + tier);
            };
        }

        private void verifyAll() {
            longServer.verify();
            shortServer.verify();
            workspaceServer.verify();
            archiveServer.verify();
        }
    }
}

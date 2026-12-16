package world.willfrog.agent.tools.rag;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.artifact.RunRawRefStore;
import world.willfrog.agent.platform.artifact.ToolOutputReadResult;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResultItem;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ResolveDocumentSourceResponse;
import org.mockito.ArgumentCaptor;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagToolsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void ragSearchShouldReturnStructuredRefsAndShortRawRefHints() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.ragSearch(any(RagSearchRequest.class))).thenReturn(RagSearchResponse.newBuilder()
                .addItems(RagSearchResultItem.newBuilder()
                        .setScore(0.91f)
                        .setDocType("announcement")
                        .setTsCode("600519.SH")
                        .setTitle("贵州茅台2024年年度报告")
                        .setDate("20250430")
                        .setChunkText("经营活动产生的现金流量净额".repeat(80))
                        .setOssUrl("oss://reports/600519-2024.md")
                        .setChunkIndex(12)
                        .build())
                .setTotal(1)
                .build());

        StubRunRawRefStore rawRefStore = new StubRunRawRefStore();
        RagTools tools = configure(new RagTools(objectMapper, Optional.of(rawRefStore), Optional.empty()));
        injectService(tools, service);
        AgentContext.setRunId("run-1");
        AgentContext.setUserId("user-1");
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.ragSearch("现金流", "announcement", "600519.SH", "", 5),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) data.get("summary");
        assertEquals(1, summary.get("hit_count"));
        assertEquals(Boolean.TRUE, summary.get("budget_hit"));
        assertEquals("raw_ref_001", data.get("rawRef"));
        assertFalse(data.containsKey("raw_refs"), "full raw refs must not be visible to the agent");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> topRefs = (List<Map<String, Object>>) data.get("top_refs");
        Map<String, Object> ref = topRefs.get(0);
        assertEquals("rag_ref_001", ref.get("ref_id"));
        assertEquals("announcement", ref.get("source_id"));
        assertEquals("上市公司公告", ref.get("source_name"));
        assertEquals("oss://reports/600519-2024.md#chunk=12", ref.get("source_key"));
        assertEquals(12, ref.get("chunk_index"));
        assertNotNull(ref.get("preview"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hints = (List<Map<String, Object>>) data.get("read_hints");
        assertEquals("keyword", hints.get(0).get("mode"));
        assertEquals("raw_ref_001", hints.get(0).get("rawRef"));
        assertEquals("range", hints.get(1).get("mode"));
        assertEquals("raw_ref_001", hints.get(1).get("rawRef"));
        assertTrue(rawRefStore.registeredContent.contains("raw_refs"));
    }

    @Test
    void loadDocumentShouldReturnPreviewAndShortRawRefForLongDocument() throws Exception {
        String body = "长文档内容".repeat(1300);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/doc", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            StubRunRawRefStore rawRefStore = new StubRunRawRefStore();
            RagTools tools = configure(new RagTools(objectMapper, Optional.of(rawRefStore), Optional.empty()));
            ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
            when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                    .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                            .setDocType("announcement").setResolvedBy("record").build());
            injectService(tools, service);
            AgentContext.setRunId("run-doc");
            AgentContext.setUserId("user-doc");
            AgentContext.setSmartRetrievalEnabled(true);
            AgentContext.setRetrievalSources(List.of("announcement"));

            Map<String, Object> response = objectMapper.readValue(
                    tools.loadDocument("http://127.0.0.1:" + server.getAddress().getPort() + "/doc"),
                    new TypeReference<>() {}
            );

            assertEquals(Boolean.TRUE, response.get("ok"));
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) response.get("data");
            assertEquals("announcement", data.get("source_id"));
            assertEquals("上市公司公告", data.get("source_name"));
            assertEquals(Boolean.TRUE, data.get("truncated"));
            assertEquals("raw_ref_001", data.get("rawRef"));
            assertFalse(data.containsKey("content"), "full document must be hidden after rawRef registration");
            assertNotNull(data.get("read_hints"));
            assertTrue(rawRefStore.registeredContent.contains(body));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void loadDocumentShouldRejectRawRefArgument() throws Exception {
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("raw_ref_001"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("INVALID_ARGUMENT", error.get("code"));
    }

    @Test
    void ragSearchWithoutSmartRetrievalReturnsCapabilityDisabled() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);

        Map<String, Object> response = objectMapper.readValue(
                tools.ragSearch("q", "announcement", "", "", 5),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("CAPABILITY_DISABLED", error.get("code"));
        org.mockito.Mockito.verify(service, org.mockito.Mockito.never()).ragSearch(any(RagSearchRequest.class));
    }

    @Test
    void ragSearchRejectsDisallowedDocTypeWithoutCallingService() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.ragSearch("q", "research_report", "", "", 5),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("SOURCE_NOT_ALLOWED", error.get("code"));
        org.mockito.Mockito.verify(service, org.mockito.Mockito.never()).ragSearch(any(RagSearchRequest.class));
    }

    @Test
    void ragSearchBlankDocTypeSendsAllAllowedDocTypes() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.ragSearch(any(RagSearchRequest.class))).thenReturn(RagSearchResponse.newBuilder().setTotal(0).build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement", "research_report"));

        Map<String, Object> response = objectMapper.readValue(
                tools.ragSearch("q", "", "", "", 5),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        ArgumentCaptor<RagSearchRequest> captor = ArgumentCaptor.forClass(RagSearchRequest.class);
        org.mockito.Mockito.verify(service).ragSearch(captor.capture());
        assertEquals(List.of("announcement", "research_report"), captor.getValue().getDocTypesList());
    }

    @Test
    void loadDocumentRejectsOwnerNotSelected() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("research_report").setResolvedBy("prefix").build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("http://example.invalid/research/doc.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("SOURCE_NOT_ALLOWED", error.get("code"));
    }

    @Test
    void loadDocumentRejectsUnknownOwner() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.getDefaultInstance());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("http://example.invalid/unknown/doc.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("SOURCE_NOT_ALLOWED", error.get("code"));
    }

    @Test
    void loadDocumentPureObjectPathPagesThroughRagReadDocument() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("announcement").setResolvedBy("record").build());
        when(service.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenReturn(RagReadDocumentRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .setContent("第一页内容")
                        .setNextOffset(5)
                        .setTotalLength(10)
                        .build())
                .thenReturn(RagReadDocumentRpcResponse.newBuilder()
                        .setHttpStatus(200)
                        .setContent("第二页")
                        .setNextOffset(-1)
                        .setTotalLength(10)
                        .build());

        StubRunRawRefStore rawRefStore = new StubRunRawRefStore();
        RagTools tools = configure(new RagTools(objectMapper, Optional.of(rawRefStore), Optional.empty()));
        injectService(tools, service);
        AgentContext.setRunId("run-obj");
        AgentContext.setUserId("user-obj");
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("alphafrog-rag/ann/600519.SH/20240315_x.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals("第一页内容第二页", data.get("content"));
        assertEquals(Boolean.FALSE, data.get("content_truncated"));
        assertEquals(10, data.get("total_length"));
        assertEquals("announcement", data.get("source_id"));
        assertTrue(data.containsKey("content"), "short document must stay inline without rawRef");
        assertFalse(data.containsKey("rawRef"));
        assertNull(rawRefStore.registeredContent);

        ArgumentCaptor<RagReadDocumentRpcRequest> captor =
                ArgumentCaptor.forClass(RagReadDocumentRpcRequest.class);
        org.mockito.Mockito.verify(service, org.mockito.Mockito.times(2)).ragReadDocument(captor.capture());
        List<RagReadDocumentRpcRequest> requests = captor.getAllValues();
        assertEquals("alphafrog-rag/ann/600519.SH/20240315_x.md", requests.get(0).getOssKey());
        assertEquals(requests.get(0).getOssKey(), requests.get(1).getOssKey());
        assertEquals(0L, requests.get(0).getOffset());
        assertEquals(200_000L, requests.get(0).getLimit());
        assertEquals(5L, requests.get(1).getOffset());
        assertEquals(200_000L, requests.get(1).getLimit());
    }

    @Test
    void loadDocumentPureObjectPathStopsAtTotalCharLimitAndRegistersRawRef() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("announcement").setResolvedBy("record").build());
        when(service.ragReadDocument(any(RagReadDocumentRpcRequest.class))).thenAnswer(invocation -> {
            RagReadDocumentRpcRequest request = invocation.getArgument(0);
            return RagReadDocumentRpcResponse.newBuilder()
                    .setHttpStatus(200)
                    .setContent("页".repeat(200_000))
                    .setNextOffset(request.getOffset() + 200_000L)
                    .setTotalLength(3_000_000L)
                    .build();
        });

        StubRunRawRefStore rawRefStore = new StubRunRawRefStore();
        RagTools tools = configure(new RagTools(objectMapper, Optional.of(rawRefStore), Optional.empty()));
        injectService(tools, service);
        AgentContext.setRunId("run-limit");
        AgentContext.setUserId("user-limit");
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("alphafrog-rag/ann/600519.SH/20240315_long.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.TRUE, response.get("ok"));
        org.mockito.Mockito.verify(service, org.mockito.Mockito.times(10))
                .ragReadDocument(any(RagReadDocumentRpcRequest.class));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertEquals(Boolean.TRUE, data.get("content_truncated"));
        assertEquals(3_000_000, data.get("total_length"));
        assertEquals(2_000_000, data.get("content_length"));
        assertFalse(data.containsKey("content"), "oversized document must be hidden behind rawRef");
        assertEquals("raw_ref_001", data.get("rawRef"));
        assertNotNull(rawRefStore.registeredContent);
        assertTrue(rawRefStore.registeredContent.contains("页".repeat(200_000)));
        // rawRef 里保存的全文快照也要带截断标记和全文长度，模型重读原文时才知道内容不完整
        assertTrue(rawRefStore.registeredContent.contains("\"content_truncated\":true"));
        assertTrue(rawRefStore.registeredContent.contains("\"total_length\":3000000"));
    }

    @Test
    void loadDocumentPureObjectPathMapsDocumentNotFoundToToolError() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("announcement").setResolvedBy("record").build());
        when(service.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenReturn(RagReadDocumentRpcResponse.newBuilder()
                        .setHttpStatus(404)
                        .setErrorCode("DOCUMENT_NOT_FOUND")
                        .setError("对象不存在")
                        .build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("alphafrog-rag/ann/600519.SH/missing.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("TOOL_ERROR", error.get("code"));
        assertEquals("对象不存在", error.get("message"));
        @SuppressWarnings("unchecked")
        Map<String, Object> details = (Map<String, Object>) error.get("details");
        assertEquals("DOCUMENT_NOT_FOUND", details.get("error_code"));
    }

    @Test
    void loadDocumentPureObjectPathMapsInvalidRequestToToolError() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("announcement").setResolvedBy("record").build());
        when(service.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenReturn(RagReadDocumentRpcResponse.newBuilder()
                        .setHttpStatus(400)
                        .setErrorCode("INVALID_REQUEST")
                        .setError("请求参数不合法")
                        .build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("alphafrog-rag/outside-prefix/doc.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("TOOL_ERROR", error.get("code"));
        assertEquals("请求参数不合法", error.get("message"));
        @SuppressWarnings("unchecked")
        Map<String, Object> details = (Map<String, Object>) error.get("details");
        assertEquals("INVALID_REQUEST", details.get("error_code"));
    }

    @Test
    void loadDocumentPureObjectPathMapsInternalToUpstreamOrSystem() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("announcement").setResolvedBy("record").build());
        when(service.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenReturn(RagReadDocumentRpcResponse.newBuilder()
                        .setHttpStatus(500)
                        .setErrorCode("INTERNAL")
                        .setError("读原文服务内部错误")
                        .build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("alphafrog-rag/ann/600519.SH/20240315_x.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("UPSTREAM_OR_SYSTEM", error.get("code"));
        assertEquals("读原文服务内部错误", error.get("message"));
        assertEquals("UPSTREAM_OR_SYSTEM", error.get("category"));
        @SuppressWarnings("unchecked")
        Map<String, Object> details = (Map<String, Object>) error.get("details");
        assertEquals("INTERNAL", details.get("error_code"));
    }

    @Test
    void loadDocumentPureObjectPathMapsDubboExceptionToUpstreamOrSystem() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("announcement").setResolvedBy("record").build());
        when(service.ragReadDocument(any(RagReadDocumentRpcRequest.class)))
                .thenThrow(new RuntimeException("dubbo timeout"));
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("alphafrog-rag/ann/600519.SH/20240315_x.md"),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("UPSTREAM_OR_SYSTEM", error.get("code"));
        assertEquals("dubbo timeout", error.get("message"));
        assertEquals("UPSTREAM_OR_SYSTEM", error.get("category"));
    }

    @Test
    void ragSearchWithServerErrorCodeReturnsFailureInsteadOfEmptyHits() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.ragSearch(any(RagSearchRequest.class))).thenReturn(RagSearchResponse.newBuilder()
                .setTotal(0)
                .setErrorCode("EMBEDDING_UNAVAILABLE")
                .setErrorMessage("向量化服务调用失败")
                .build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.ragSearch("现金流", "", "", "", 5),
                new TypeReference<>() {}
        );

        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("EMBEDDING_UNAVAILABLE", error.get("code"));
        assertEquals("向量化服务调用失败", error.get("message"));
    }

    @Test
    void ragSearchUnknownServerErrorCodeIsPassedThroughAsIs() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.ragSearch(any(RagSearchRequest.class))).thenReturn(RagSearchResponse.newBuilder()
                .setTotal(0)
                .setErrorCode("SOMETHING_NEW")
                .setErrorMessage("服务端新增的错误码")
                .build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.ragSearch("现金流", "", "", "", 5),
                new TypeReference<>() {}
        );

        // 工具侧不枚举错误码：服务端给了什么就原样带出，避免新增错误码被当成「没有相关资料」
        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("SOMETHING_NEW", error.get("code"));
        assertEquals("服务端新增的错误码", error.get("message"));
    }

    @Test
    void ragSearchEmptyErrorCodeWithZeroHitsIsNormalEmptyResult() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.ragSearch(any(RagSearchRequest.class))).thenReturn(RagSearchResponse.newBuilder()
                .setTotal(0)
                .build());
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.ragSearch("现金流", "", "", "", 5),
                new TypeReference<>() {}
        );

        // 错误码为空才是真正的「没有相关资料」：正常成功、命中 0 条
        assertEquals(Boolean.TRUE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) data.get("summary");
        assertEquals(0, summary.get("hit_count"));
        assertEquals(List.of(), data.get("top_refs"));
    }

    @Test
    void loadDocumentPureObjectPathStopsWhenPagingDoesNotAdvance() throws Exception {
        ExternalInfoDubboService service = mock(ExternalInfoDubboService.class);
        when(service.resolveDocumentSource(any(ResolveDocumentSourceRequest.class)))
                .thenReturn(ResolveDocumentSourceResponse.newBuilder()
                        .setDocType("announcement").setResolvedBy("record").build());
        // 服务端异常：下一页位置等于当前请求位置，翻页永远不会前进
        when(service.ragReadDocument(any(RagReadDocumentRpcRequest.class))).thenAnswer(invocation -> {
            RagReadDocumentRpcRequest request = invocation.getArgument(0);
            return RagReadDocumentRpcResponse.newBuilder()
                    .setHttpStatus(200)
                    .setContent("")
                    .setOffset(request.getOffset())
                    .setNextOffset(request.getOffset())
                    .setTotalLength(10)
                    .build();
        });
        RagTools tools = configure(new RagTools(objectMapper, Optional.empty(), Optional.empty()));
        injectService(tools, service);
        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));

        Map<String, Object> response = objectMapper.readValue(
                tools.loadDocument("alphafrog-rag/ann/600519.SH/20240315_stuck.md"),
                new TypeReference<>() {}
        );

        // 必须在一次调用后就按上游故障返回，不能无限翻页，也不能把半截正文当成完整原文
        org.mockito.Mockito.verify(service, org.mockito.Mockito.times(1))
                .ragReadDocument(any(RagReadDocumentRpcRequest.class));
        assertEquals(Boolean.FALSE, response.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertEquals("UPSTREAM_OR_SYSTEM", error.get("code"));
        assertEquals("UPSTREAM_OR_SYSTEM", error.get("category"));
    }

    private void injectService(RagTools tools, ExternalInfoDubboService service) throws Exception {
        Field field = RagTools.class.getDeclaredField("externalInfoDubboService");
        field.setAccessible(true);
        field.set(tools, service);
    }

    private static class StubRunRawRefStore implements RunRawRefStore {
        private String registeredContent;

        @Override
        public String register(String runId, String userId, String displayName, String content, long ttlSeconds) {
            this.registeredContent = content;
            return "raw_ref_001";
        }

        @Override
        public String read(String runId, String userId, String shortId) {
            return registeredContent;
        }

        @Override
        public ToolOutputReadResult read(String runId, String userId, String shortId,
                                         int offset, int limit, String keyword) {
            return ToolOutputReadResult.builder()
                    .content("window")
                    .hasMore(false)
                    .nextOffset(6)
                    .totalLength(6)
                    .build();
        }

        @Override
        public boolean belongsToRun(String runId, String shortId) {
            return "raw_ref_001".equals(shortId);
        }
    }
}

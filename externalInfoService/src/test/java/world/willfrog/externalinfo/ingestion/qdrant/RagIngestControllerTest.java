package world.willfrog.externalinfo.ingestion.qdrant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.externalinfo.config.RagQdrantSettings;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;
import world.willfrog.externalinfo.retrieval.QdrantClientProvider;
import world.willfrog.externalinfo.retrieval.VectorStoreUnavailableException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class RagIngestControllerTest {

    @Mock
    private QdrantService qdrantService;

    private static RagIngestRequest request(String docId, int chunkCount) {
        RagIngestRequest request = new RagIngestRequest();
        request.setDocId(docId);
        request.setDocType("announcement");
        java.util.List<RagIngestRequest.ChunkItem> chunks = new java.util.ArrayList<>();
        for (int i = 0; i < chunkCount; i++) {
            RagIngestRequest.ChunkItem item = new RagIngestRequest.ChunkItem();
            item.setText("片段 " + i);
            item.setEmbedding(List.of(0.1, 0.2));
            chunks.add(item);
        }
        request.setChunks(chunks);
        return request;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> bodyOf(ResponseEntity<?> response) {
        return (Map<String, Object>) response.getBody();
    }

    @Test
    void ingestShouldRejectBlankDocIdWith400AndErrorCode() {
        RagIngestController controller = new RagIngestController(qdrantService);

        ResponseEntity<?> response = controller.ingest(request("  ", 1));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        Map<String, Object> body = bodyOf(response);
        assertEquals(RagErrorCodes.INVALID_REQUEST, body.get("errorCode"));
        assertEquals("docId is required", body.get("error"));
        assertFalse(body.containsKey("docId"));
        verifyNoInteractions(qdrantService);
    }

    @Test
    void ingestShouldReturnUpsertedAndDocIdOnSuccess() {
        RagIngestController controller = new RagIngestController(qdrantService);
        when(qdrantService.upsert(any(RagIngestRequest.class))).thenReturn(2);

        ResponseEntity<?> response = controller.ingest(request("ann_7", 2));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> body = bodyOf(response);
        assertEquals(2, body.get("upserted"));
        assertEquals("ann_7", body.get("docId"));
        // 成功响应没有错误码与错误信息
        assertFalse(body.containsKey("errorCode"));
        assertFalse(body.containsKey("error"));
    }

    @Test
    void ingestShouldMapRagOperationExceptionToHttpStatusAndErrorCode() {
        RagIngestController controller = new RagIngestController(qdrantService);
        when(qdrantService.upsert(any(RagIngestRequest.class))).thenThrow(
                new RagOperationException(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, 502, "向量库写入返回非 2xx"));

        ResponseEntity<?> response = controller.ingest(request("ann_7", 2));

        assertEquals(502, response.getStatusCode().value());
        Map<String, Object> body = bodyOf(response);
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, body.get("errorCode"));
        assertTrue(body.get("error").toString().contains("向量库写入返回非 2xx"));
        assertEquals("ann_7", body.get("docId"));
    }

    @Test
    void ingestShouldReturn502WriteIncompleteWhenUpsertedLessThanChunks() {
        RagIngestController controller = new RagIngestController(qdrantService);
        when(qdrantService.upsert(any(RagIngestRequest.class))).thenReturn(1);

        ResponseEntity<?> response = controller.ingest(request("ann_7", 2));

        assertEquals(502, response.getStatusCode().value());
        Map<String, Object> body = bodyOf(response);
        assertEquals(RagErrorCodes.VECTOR_STORE_WRITE_INCOMPLETE, body.get("errorCode"));
        assertEquals(1, body.get("upserted"));
        assertTrue(body.get("error").toString().contains("requested 2 chunks but upserted 1"));
    }

    @Test
    void ingestShouldReturn500InternalOnUnexpectedFailure() {
        RagIngestController controller = new RagIngestController(qdrantService);
        when(qdrantService.upsert(any(RagIngestRequest.class)))
                .thenThrow(new IllegalStateException("意外错误"));

        ResponseEntity<?> response = controller.ingest(request("ann_7", 1));

        assertEquals(500, response.getStatusCode().value());
        Map<String, Object> body = bodyOf(response);
        assertEquals(RagErrorCodes.INTERNAL, body.get("errorCode"));
        assertTrue(body.get("error").toString().contains("意外错误"));
    }

    @Test
    void ingestShouldReturn502VectorStoreUnavailableWhenProviderInCooldown() {
        // 真实 QdrantService + 冷却期内抛向量库不可用异常的客户端提供者，
        // 验证完整写入入口链路：控制器最终回 502 + VECTOR_STORE_UNAVAILABLE，不再落 500 INTERNAL
        QdrantClientProvider provider = mock(QdrantClientProvider.class);
        when(provider.get()).thenThrow(
                new VectorStoreUnavailableException("上次建集合失败，30 秒后重试: h1:6334:coll:2"));
        QdrantService realService = new QdrantService(
                new RagQdrantSettings("127.0.0.1", 6334, 6333, "test_collection", 2),
                provider, new ObjectMapper());
        RagIngestController controller = new RagIngestController(realService);

        // 切片向量长度与集合维度一致（各 2），保证异常只来自建集合冷却判断
        ResponseEntity<?> response = controller.ingest(request("ann_7", 1));

        assertEquals(502, response.getStatusCode().value());
        Map<String, Object> body = bodyOf(response);
        assertEquals(RagErrorCodes.VECTOR_STORE_UNAVAILABLE, body.get("errorCode"));
        assertEquals("ann_7", body.get("docId"));
        assertTrue(body.get("error").toString().contains("上次建集合失败"));
    }

    @Test
    void ingestShouldHandleNullChunksAsZero() {
        RagIngestController controller = new RagIngestController(qdrantService);
        RagIngestRequest request = new RagIngestRequest();
        request.setDocId("ann_7");
        request.setChunks(null);

        // chunks 为空时 upsert 按请求非法拒绝（400 INVALID_REQUEST）
        when(qdrantService.upsert(any(RagIngestRequest.class))).thenThrow(
                new RagOperationException(RagErrorCodes.INVALID_REQUEST, 400, "chunks 不能为空"));

        ResponseEntity<?> response = controller.ingest(request);

        assertEquals(400, response.getStatusCode().value());
        assertEquals(RagErrorCodes.INVALID_REQUEST, bodyOf(response).get("errorCode"));
        assertNull(bodyOf(response).get("upserted"));
    }

    @Test
    void ingestShouldReturn400InvalidRequestWhenBodyIsUnreadable() throws Exception {
        RagIngestController controller = new RagIngestController(qdrantService);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        // 请求体不是合法 JSON：Spring 在进入方法体之前就抛 HttpMessageNotReadableException，
        // 控制器要把它统一成 400 + INVALID_REQUEST，而不是 Spring 默认的没有错误码的错误体
        MvcResult result = mockMvc.perform(post("/rag/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"docId\": \"ann_7\", \"chunks\": ["))
                .andExpect(status().isBadRequest())
                .andReturn();

        @SuppressWarnings("unchecked")
        Map<String, Object> body = new ObjectMapper().readValue(
                result.getResponse().getContentAsString(), Map.class);
        assertEquals(RagErrorCodes.INVALID_REQUEST, body.get("errorCode"));
        assertEquals("request body is not readable", body.get("error"));
        assertNull(body.get("upserted"));
        verifyNoInteractions(qdrantService);
    }
}

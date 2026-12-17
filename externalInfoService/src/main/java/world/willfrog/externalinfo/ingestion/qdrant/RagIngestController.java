package world.willfrog.externalinfo.ingestion.qdrant;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * RAG 向量写入内部端点：接收 frontend 转发的 chunks + embeddings，写入 Qdrant。
 *
 * <p>此端点仅在 Docker 内网（alphafrog-network）可访问，18096 端口未对外暴露。
 * 鉴权由 frontend 层统一处理，此处直接信任来自内网的请求。</p>
 *
 * <p>写入失败不再吞掉：切片缺向量、维度不符、向量库不可用等
 * {@link RagOperationException} 按 `error`（可读原因）与 `errorCode`（固定错误码）
 * 以对应状态码返回；返回 200 就代表全部切片都已写入。</p>
 */
@RestController
@RequestMapping("/rag")
@Slf4j
public class RagIngestController {

    private final QdrantService qdrantService;

    public RagIngestController(QdrantService qdrantService) {
        this.qdrantService = qdrantService;
    }

    @PostMapping("/ingest")
    public ResponseEntity<?> ingest(@RequestBody RagIngestRequest request) {
        if (request.getDocId() == null || request.getDocId().isBlank()) {
            return failure(400, RagErrorCodes.INVALID_REQUEST, "docId is required", "", 0);
        }
        int expectedChunks = request.getChunks() == null ? 0 : request.getChunks().size();
        try {
            int upserted = qdrantService.upsert(request);
            if (upserted < expectedChunks) {
                // 理论上 upsert 要么全写入要么抛错；出现部分写入按写入不完整如实上报
                return failure(502, RagErrorCodes.VECTOR_STORE_WRITE_INCOMPLETE,
                        "requested " + expectedChunks + " chunks but upserted " + upserted,
                        request.getDocId(), upserted);
            }
            log.info("[RagIngestController] Ingested doc_id={} doc_type={} chunks={} upserted={}",
                    request.getDocId(), request.getDocType(), expectedChunks, upserted);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("upserted", upserted);
            body.put("docId", request.getDocId());
            return ResponseEntity.ok(body);
        } catch (RagOperationException e) {
            log.warn("[RagIngestController] 写入失败: doc_id={}, errorCode={}, error={}",
                    request.getDocId(), e.getErrorCode(), e.getMessage());
            return failure(e.getHttpStatus(), e.getErrorCode(), e.getMessage(),
                    request.getDocId(), 0);
        } catch (Exception e) {
            log.error("[RagIngestController] 写入未分类异常: doc_id={}", request.getDocId(), e);
            return failure(500, RagErrorCodes.INTERNAL,
                    "internal error: " + e.getMessage(), request.getDocId(), 0);
        }
    }

    /**
     * 请求体本身解析失败（不是合法 JSON、字段类型不对）时，Spring 默认只回 400 且没有错误码。
     * 这里统一成 400 + INVALID_REQUEST，和 Dubbo 路径里「元数据不是合法 JSON」的错误码标签一致，
     * 调用方两条路径拿到的标签才稳定。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(HttpMessageNotReadableException e) {
        log.warn("[RagIngestController] 请求体无法解析: {}", e.getMessage());
        return failure(400, RagErrorCodes.INVALID_REQUEST, "request body is not readable", "", 0);
    }

    /** 按错误码与 HTTP 状态码构造失败响应体：error（可读原因）+ errorCode（固定码）。 */
    private static ResponseEntity<Map<String, Object>> failure(int httpStatus, String errorCode,
                                                               String error, String docId, int upserted) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error == null ? "" : error);
        body.put("errorCode", errorCode);
        if (docId != null && !docId.isBlank()) {
            body.put("docId", docId);
        }
        if (upserted > 0) {
            body.put("upserted", upserted);
        }
        return ResponseEntity.status(httpStatus).body(body);
    }
}

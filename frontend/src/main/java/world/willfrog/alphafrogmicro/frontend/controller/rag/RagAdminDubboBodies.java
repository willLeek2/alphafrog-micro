package world.willfrog.alphafrogmicro.frontend.controller.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestChunk;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReadDocumentRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileDocMismatch;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagReconcileTableReport;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class RagAdminDubboBodies {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private RagAdminDubboBodies() {
    }

    static RagIngestRpcRequest ingestRequest(Map<String, Object> body) {
        RagIngestRpcRequest.Builder builder = RagIngestRpcRequest.newBuilder()
                .setDocId(stringValue(body, "docId"))
                .setDocType(stringValue(body, "docType"));
        Object chunks = body == null ? null : body.get("chunks");
        if (chunks instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                RagIngestChunk.Builder chunk = RagIngestChunk.newBuilder()
                        .setText(stringValue(map, "text"));
                Object embedding = map.get("embedding");
                if (embedding instanceof List<?> numbers) {
                    for (Object number : numbers) {
                        if (number instanceof Number value) {
                            chunk.addEmbedding(value.doubleValue());
                        }
                    }
                }
                Object metadata = map.get("metadata");
                if (metadata != null) {
                    chunk.setMetadataJson(writeJson(metadata));
                }
                builder.addChunks(chunk);
            }
        }
        return builder.build();
    }

    static RagUploadDocRpcRequest uploadRequest(Map<String, Object> body) {
        return RagUploadDocRpcRequest.newBuilder()
                .setDocType(stringValue(body, "docType"))
                .setTsCode(stringValue(body, "tsCode"))
                .setDate(stringValue(body, "date"))
                .setTitle(stringValue(body, "title"))
                .setContent(stringValue(body, "content"))
                .setFileExtension(stringValue(body, "fileExtension"))
                .build();
    }

    static RagRecordListRpcRequest listRequest(Map<String, Object> body) {
        RagRecordListRpcRequest.Builder builder = RagRecordListRpcRequest.newBuilder()
                .setDocType(stringValue(body, "docType"))
                .setLimit(intValue(body, "limit"))
                .setOffset(intValue(body, "offset"))
                .setDateFrom(stringValue(body, "dateFrom"))
                .setDateTo(stringValue(body, "dateTo"))
                // 补偿扫描阶段：空或 pending 查未上传记录，uploaded 查已上传未向量化记录
                .setStage(stringValue(body, "stage"));
        Object tsCode = body == null ? null : body.get("tsCode");
        if (tsCode != null) {
            builder.setTsCodeJson(writeJson(tsCode));
        }
        Object titlePatterns = body == null ? null : body.get("titlePatterns");
        if (titlePatterns instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    builder.addTitlePatterns(String.valueOf(item));
                }
            }
        }
        Object titleMatch = body == null ? null : body.get("titleMatch");
        if (titleMatch != null) {
            builder.setTitleMatchJson(writeJson(titleMatch));
        }
        return builder.build();
    }

    static RagRecordMarkRpcRequest markRequest(Map<String, Object> body) {
        return RagRecordMarkRpcRequest.newBuilder()
                .setDocType(stringValue(body, "docType"))
                .setRecordId(longValue(body, "recordId"))
                .setOssKey(stringValue(body, "ossKey"))
                .build();
    }

    static ResponseEntity<Map<String, Object>> ingestResponse(RagIngestRpcResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (response.getHttpStatus() >= 400) {
            body.put("error", errorText(response.getError()));
        } else {
            body.put("upserted", response.getUpserted());
            body.put("docId", response.getDocId());
        }
        // 服务端固定错误码（VECTOR_STORE_UNAVAILABLE / VECTOR_STORE_WRITE_INCOMPLETE 等）原样透传，
        // 成功和失败都带：调用方按它判断写入是否完整，不能只看 HTTP 状态码
        body.put("errorCode", response.getErrorCode());
        return ResponseEntity.status(response.getHttpStatus()).body(body);
    }

    static ResponseEntity<Map<String, Object>> uploadResponse(RagUploadDocRpcResponse response) {
        if (response.getHttpStatus() >= 400) {
            return ResponseEntity.status(response.getHttpStatus()).body(error(response.getError()));
        }
        return ResponseEntity.status(response.getHttpStatus()).body(Map.of("ossKey", response.getOssKey()));
    }

    static ResponseEntity<Map<String, Object>> listResponse(RagRecordListRpcResponse response) {
        if (response.getHttpStatus() >= 400) {
            return ResponseEntity.status(response.getHttpStatus()).body(error(response.getError()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("docType", response.getDocType());
        body.put("count", response.getCount());
        body.put("records", readJson(response.getRecordsJson(), List.of()));
        return ResponseEntity.status(response.getHttpStatus()).body(body);
    }

    static ResponseEntity<Map<String, Object>> markResponse(RagRecordMarkRpcResponse response) {
        if (response.getHttpStatus() >= 400) {
            return ResponseEntity.status(response.getHttpStatus()).body(error(response.getError()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("recordId", response.getRecordId());
        body.put("affected", response.getAffected());
        return ResponseEntity.status(response.getHttpStatus()).body(body);
    }

    /** 读原文请求：ossKey 必填，offset/limit 可选（不传时由服务端按默认窗口处理）。 */
    static RagReadDocumentRpcRequest readDocumentRequest(Map<String, Object> body) {
        return RagReadDocumentRpcRequest.newBuilder()
                .setOssKey(stringValue(body, "ossKey"))
                .setOffset(longValue(body, "offset"))
                .setLimit(longValue(body, "limit"))
                .build();
    }

    static ResponseEntity<Map<String, Object>> readDocumentResponse(RagReadDocumentRpcResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (response.getHttpStatus() >= 400) {
            body.put("error", errorText(response.getError()));
            body.put("errorCode", response.getErrorCode());
            return ResponseEntity.status(response.getHttpStatus()).body(body);
        }
        body.put("content", response.getContent());
        body.put("offset", response.getOffset());
        body.put("nextOffset", response.getNextOffset());
        body.put("totalLength", response.getTotalLength());
        body.put("truncated", response.getTruncated());
        return ResponseEntity.status(response.getHttpStatus()).body(body);
    }

    /** 知识库对账响应转 JSON：表级计数、向量库点数分布与四类不一致清单，map 原样转成 JSON 对象。 */
    static ResponseEntity<Map<String, Object>> reconcileResponse(RagReconcileRpcResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (response.getHttpStatus() >= 400) {
            body.put("error", errorText(response.getError()));
            return ResponseEntity.status(response.getHttpStatus()).body(body);
        }
        List<Map<String, Object>> tables = new ArrayList<>();
        for (RagReconcileTableReport table : response.getTablesList()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("docType", table.getDocType());
            row.put("pending", table.getPending());
            row.put("uploadedNotVectorized", table.getUploadedNotVectorized());
            row.put("vectorized", table.getVectorized());
            tables.add(row);
        }
        body.put("tables", tables);
        body.put("vectorTotalPoints", response.getVectorTotalPoints());
        body.put("vectorPointsByDocType", new LinkedHashMap<>(response.getVectorPointsByDocTypeMap()));
        body.put("pointsPerDoc", new LinkedHashMap<>(response.getPointsPerDocMap()));
        body.put("missingInVectorStore", mismatches(response.getMissingInVectorStoreList()));
        body.put("orphanInVectorStore", mismatches(response.getOrphanInVectorStoreList()));
        body.put("objectMissing", mismatches(response.getObjectMissingList()));
        body.put("objectCheckFailed", mismatches(response.getObjectCheckFailedList()));
        body.put("pointsWithoutDocId", response.getPointsWithoutDocId());
        return ResponseEntity.status(response.getHttpStatus()).body(body);
    }

    private static List<Map<String, Object>> mismatches(List<RagReconcileDocMismatch> list) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (RagReconcileDocMismatch mismatch : list) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("docType", mismatch.getDocType());
            row.put("recordId", mismatch.getRecordId());
            row.put("docId", mismatch.getDocId());
            row.put("ossUrl", mismatch.getOssUrl());
            row.put("reason", mismatch.getReason());
            rows.add(row);
        }
        return rows;
    }

    static ResponseEntity<Map<String, Object>> failedToReach() {
        return ResponseEntity.internalServerError().body(error("Failed to reach externalInfoService"));
    }

    /** 按指数成分股展开筛选时，取成分股的远程调用失败不能当作空成分股，按上游故障返回 500。 */
    static ResponseEntity<Map<String, Object>> failedToFetchIndexMembers() {
        return ResponseEntity.internalServerError().body(Map.of("error", "获取指数成分股失败"));
    }

    private static Map<String, Object> error(String message) {
        return Map.of("error", errorText(message));
    }

    private static String errorText(String message) {
        return message == null || message.isBlank() ? "Failed to reach externalInfoService" : message;
    }

    private static String stringValue(Map<?, ?> body, String key) {
        if (body == null || body.get(key) == null) {
            return "";
        }
        return String.valueOf(body.get(key));
    }

    private static int intValue(Map<?, ?> body, String key) {
        if (body == null || !(body.get(key) instanceof Number number)) {
            return 0;
        }
        return number.intValue();
    }

    private static long longValue(Map<?, ?> body, String key) {
        if (body == null || !(body.get(key) instanceof Number number)) {
            return 0L;
        }
        return number.longValue();
    }

    private static String writeJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("failed to encode json field", e);
        }
    }

    private static Object readJson(String json, Object fallback) {
        if (json == null || json.isBlank()) {
            return fallback;
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<Object>() { });
        } catch (JsonProcessingException e) {
            return fallback;
        }
    }
}

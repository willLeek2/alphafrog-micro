package world.willfrog.alphafrogmicro.frontend.controller.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestChunk;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagIngestRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordListRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagRecordMarkRpcResponse;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagUploadDocRpcResponse;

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
                .setDateTo(stringValue(body, "dateTo"));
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
        if (response.getHttpStatus() >= 400) {
            return ResponseEntity.status(response.getHttpStatus()).body(error(response.getError()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("upserted", response.getUpserted());
        body.put("docId", response.getDocId());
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

    static ResponseEntity<Map<String, Object>> failedToReach() {
        return ResponseEntity.internalServerError().body(error("Failed to reach externalInfoService"));
    }

    private static Map<String, Object> error(String message) {
        return Map.of("error", message == null || message.isBlank() ? "Failed to reach externalInfoService" : message);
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

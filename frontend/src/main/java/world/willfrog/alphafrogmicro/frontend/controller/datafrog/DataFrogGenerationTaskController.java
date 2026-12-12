package world.willfrog.alphafrogmicro.frontend.controller.datafrog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.util.JsonFormat;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.datafrog.idl.CreateGenerationTaskRequest;
import world.willfrog.datafrog.idl.CreateGenerationTaskResponse;
import world.willfrog.datafrog.idl.GenerationTaskService;
import world.willfrog.datafrog.idl.GetGenerationTaskRequest;
import world.willfrog.datafrog.idl.GetGenerationTaskResponse;

import java.io.IOException;
import java.util.Map;

/**
 * 把数据平台生成任务的 HTTP 入口转到 DataFrog 的 Dubbo 提供方。
 *
 * <p>泳道 frontend 的请求线程已经带有流量范围，消费方过滤器会把官方 {@code dubbo.tag}
 * 写进这次调用。DataFrog 进程内的 HTTP 入口不经过该过滤器，因此验收流量从本入口进入。</p>
 */
@RestController
@RequestMapping("/api/data-platform/v1")
@Slf4j
public class DataFrogGenerationTaskController {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @DubboReference(group = "datafrog", check = false, timeout = 120000)
    private GenerationTaskService generationTaskService;

    @PostMapping(value = "/generation-tasks", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> create(HttpServletRequest request, @RequestBody Map<String, Object> body)
            throws IOException {
        String sessionToken = sessionToken(request);
        if (sessionToken == null) {
            return ResponseEntity.status(401).body(Map.of("error", "missing Authorization"));
        }
        CreateGenerationTaskRequest protoRequest = CreateGenerationTaskRequest.newBuilder()
                .setSessionToken(sessionToken)
                .setTargetObjectName(stringValue(body, "targetObjectName", "target_object_name"))
                .setSpecJson(stringValue(body, "specJson", "spec_json"))
                .setClientRequestId(stringValue(body, "clientRequestId", "client_request_id"))
                .build();
        try {
            CreateGenerationTaskResponse response = generationTaskService.createGenerationTask(protoRequest);
            return ResponseEntity.ok(toJson(response));
        } catch (Exception e) {
            log.error("[DataFrogGenerationTaskController] createGenerationTask 调用失败: {}", e.getMessage());
            return ResponseEntity.status(502).body(Map.of("error", "failed to reach DataFrog GenerationTaskService"));
        }
    }

    @GetMapping("/generation-tasks/{taskId}")
    public ResponseEntity<?> get(HttpServletRequest request, @PathVariable String taskId) throws IOException {
        String sessionToken = sessionToken(request);
        if (sessionToken == null) {
            return ResponseEntity.status(401).body(Map.of("error", "missing Authorization"));
        }
        GetGenerationTaskRequest protoRequest = GetGenerationTaskRequest.newBuilder()
                .setSessionToken(sessionToken)
                .setTaskId(taskId == null ? "" : taskId)
                .build();
        try {
            GetGenerationTaskResponse response = generationTaskService.getGenerationTask(protoRequest);
            return ResponseEntity.ok(toJson(response));
        } catch (Exception e) {
            log.error("[DataFrogGenerationTaskController] getGenerationTask 调用失败: {}", e.getMessage());
            return ResponseEntity.status(502).body(Map.of("error", "failed to reach DataFrog GenerationTaskService"));
        }
    }

    void setGenerationTaskService(GenerationTaskService generationTaskService) {
        this.generationTaskService = generationTaskService;
    }

    private JsonNode toJson(com.google.protobuf.Message message) throws IOException {
        return objectMapper.readTree(JsonFormat.printer().print(message));
    }

    private static String sessionToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || header.isBlank()) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            trimmed = trimmed.substring(7).trim();
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String stringValue(Map<String, Object> body, String camel, String snake) {
        if (body == null) {
            return "";
        }
        Object value = body.get(camel);
        if (value == null) {
            value = body.get(snake);
        }
        return value == null ? "" : String.valueOf(value);
    }
}

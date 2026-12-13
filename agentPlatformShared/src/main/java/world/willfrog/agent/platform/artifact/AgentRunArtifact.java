package world.willfrog.agent.platform.artifact;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 主库存放的一次沙箱收割产物元数据。
 *
 * <p>幂等身份是 {@code (runId, taskId, filename)}。列表和下载用的 {@code artifactId}
 * 由这三项确定性生成，重试写入仍是同一标识。</p>
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunArtifact {
    public static final String TYPE_RUN_OUTPUT = "run_output";
    public static final String SOURCE_SANDBOX_HARVEST = "sandbox_harvest";

    private Long id;
    private String artifactId;
    private String runId;
    private String userId;
    private String taskId;
    private String toolCallId;
    private String artifactType;
    private String filename;
    private String relativePath;
    private String contentType;
    private Long sizeBytes;
    private String checksum;
    private String source;
    private OffsetDateTime producedAt;

    /** 由运行、任务、文件名生成稳定的下载标识。 */
    public static String stableArtifactId(String runId, String taskId, String filename) {
        String identity = nvl(runId) + '\n' + nvl(taskId) + '\n' + nvl(filename);
        return TYPE_RUN_OUTPUT + ":" + sha256Hex(identity.getBytes(StandardCharsets.UTF_8));
    }

    /** 按小写后缀推断媒体类型；未知后缀按通用二进制流。 */
    public static String contentTypeForFilename(String fileName) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".csv")) {
            return "text/csv";
        }
        if (name.endsWith(".json")) {
            return "application/json";
        }
        if (name.endsWith(".xlsx")) {
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        }
        if (name.endsWith(".png")) {
            return "image/png";
        }
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (name.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (name.endsWith(".py")) {
            return "text/x-python";
        }
        if (name.endsWith(".md")) {
            return "text/markdown";
        }
        if (name.endsWith(".txt")) {
            return "text/plain";
        }
        if (name.endsWith(".pdf")) {
            return "application/pdf";
        }
        return "application/octet-stream";
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}

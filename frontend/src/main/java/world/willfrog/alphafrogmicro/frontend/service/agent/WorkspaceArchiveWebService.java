package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.HttpMethod;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.common.comm.Protocol;
import com.aliyun.oss.model.GeneratePresignedUrlRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.WorkspaceArchiveVersion;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminAuditLogDao;
import world.willfrog.alphafrogmicro.common.dao.agent.WorkspaceArchiveQueryDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditLog;

import java.net.URL;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 用户按逻辑工作区列出归档版本；管理员按运行编号直查主表后签发只读链接，并写入审计日志。
 */
@Service
@RequiredArgsConstructor
public class WorkspaceArchiveWebService {

    static final String ARCHIVE_HINT = "归档只保留文件，不保留已安装的软件包和正在运行的进程";
    private static final String ALLOWED_PREFIX = "alphafrog-sandbox-v1/";

    private final WorkspaceArchiveQueryDao archiveQueryDao;
    private final AdminAuditLogDao adminAuditLogDao;
    private final ObjectMapper objectMapper;

    @Value("${agent.workspace.archive.oss-endpoint:}")
    private String ossEndpoint = "";
    @Value("${agent.workspace.archive.oss-bucket:}")
    private String ossBucket = "";
    @Value("${agent.workspace.archive.oss-access-key-id:}")
    private String ossAccessKeyId = "";
    @Value("${agent.workspace.archive.oss-access-key-secret:}")
    private String ossAccessKeySecret = "";
    @Value("${agent.workspace.archive.signed-url-ttl-seconds:900}")
    private long signedUrlTtlSeconds = 900L;

    public Map<String, Object> listForUser(String userId, String runId) {
        AgentRun run = archiveQueryDao.findOwnedVisibleRun(runId, userId);
        if (run == null) {
            return null;
        }
        return listByRun(run);
    }

    public Map<String, Object> listForAdmin(String runId) {
        AgentRun run = archiveQueryDao.findRunById(runId);
        if (run == null) {
            return null;
        }
        return listByRun(run);
    }

    public Map<String, Object> issueAdminReadUrl(String operatorId, String runId, String versionId) {
        AgentRun run = archiveQueryDao.findRunById(runId);
        if (run == null) {
            return null;
        }
        WorkspaceArchiveVersion version = archiveQueryDao.findVersionById(versionId);
        if (version == null) {
            return Map.of();
        }
        String logicalId = resolveLogicalWorkspaceId(run);
        if (logicalId == null || !logicalId.equals(version.getLogicalWorkspaceId())) {
            return Map.of();
        }
        requireAllowed(version.getObjectKey());
        Instant expiresAt = Instant.now().plusSeconds(clampSignedUrlTtlSeconds(signedUrlTtlSeconds));
        AdminAuditLog audit = new AdminAuditLog();
        audit.setAuditId(UUID.randomUUID().toString());
        audit.setOperatorId(operatorId == null ? "" : operatorId);
        audit.setAction("VIEW_WORKSPACE_ARCHIVE");
        audit.setTargetType("WORKSPACE_ARCHIVE_VERSION");
        audit.setTargetId(versionId);
        audit.setBeforeJson("{}");
        audit.setAfterJson("{\"runId\":\"" + runId + "\",\"versionId\":\"" + versionId + "\"}");
        audit.setReason("authorized-content-view");
        audit.setIdempotencyKey("workspace-archive-view:" + operatorId + ":" + versionId);
        adminAuditLogDao.insert(audit);
        String url = signGet(version.getObjectKey(), expiresAt);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", runId);
        payload.put("versionId", versionId);
        payload.put("url", url);
        payload.put("expiresAt", expiresAt.toString());
        payload.put("hint", ARCHIVE_HINT);
        return payload;
    }

    private Map<String, Object> listByRun(AgentRun run) {
        String logicalId = resolveLogicalWorkspaceId(run);
        List<Map<String, Object>> versions = new ArrayList<>();
        if (logicalId != null) {
            List<WorkspaceArchiveVersion> rows = archiveQueryDao.listByLogicalWorkspaceId(logicalId);
            if (rows != null) {
                for (WorkspaceArchiveVersion row : rows) {
                    versions.add(toUserVersion(row));
                }
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", run.getId());
        payload.put("logicalWorkspaceId", logicalId);
        payload.put("hint", ARCHIVE_HINT);
        payload.put("versions", versions);
        return payload;
    }

    private String resolveLogicalWorkspaceId(AgentRun run) {
        String fromExt = readExt(run, "workspace_restore_logical_workspace_id");
        if (fromExt != null && !fromExt.isBlank()) {
            return fromExt;
        }
        return archiveQueryDao.findLogicalWorkspaceIdByRunId(run.getId());
    }

    private Map<String, Object> toUserVersion(WorkspaceArchiveVersion row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("versionId", row.getVersionId());
        item.put("parentVersionId", row.getParentVersionId());
        item.put("archiveSizeBytes", row.getArchiveSizeBytes());
        item.put("fileCount", row.getFileCount());
        item.put("createdAt", formatTime(row.getCreatedAt()));
        item.put("terminalStatus", row.getTerminalStatus());
        item.put("versionStatus", row.getStatus());
        item.put("rejectReason", row.getRejectReason());
        return item;
    }

    private String readExt(AgentRun run, String key) {
        if (run.getExt() == null || run.getExt().isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(run.getExt());
            JsonNode value = node.path(key);
            return value.isMissingNode() || value.isNull() ? null : value.asText();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String formatTime(OffsetDateTime value) {
        if (value == null) {
            return null;
        }
        return value.toInstant().toString();
    }

    static long clampSignedUrlTtlSeconds(long ttlSeconds) {
        return Math.min(Math.max(ttlSeconds, 60L), 3600L);
    }

    private static void requireAllowed(String objectKey) {
        if (objectKey == null || objectKey.isBlank()
                || objectKey.startsWith("/")
                || !objectKey.startsWith(ALLOWED_PREFIX)
                || objectKey.contains("..")) {
            throw new IllegalArgumentException("只允许操作 " + ALLOWED_PREFIX + " 下的对象，且路径不得包含 ..");
        }
    }

    private String signGet(String objectKey, Instant expiresAt) {
        if (ossEndpoint.isBlank() || ossBucket.isBlank()
                || ossAccessKeyId.isBlank() || ossAccessKeySecret.isBlank()) {
            throw new IllegalStateException("对象存储尚未配置，无法签发归档阅读链接");
        }
        ClientBuilderConfiguration configuration = new ClientBuilderConfiguration();
        String trimmed = ossEndpoint.trim();
        if (trimmed.startsWith("http://")) {
            configuration.setProtocol(Protocol.HTTP);
        } else if (trimmed.startsWith("https://")) {
            configuration.setProtocol(Protocol.HTTPS);
        }
        OSS client = new OSSClientBuilder().build(trimmed, ossAccessKeyId, ossAccessKeySecret, configuration);
        try {
            GeneratePresignedUrlRequest request = new GeneratePresignedUrlRequest(
                    ossBucket, objectKey, HttpMethod.GET);
            request.setExpiration(Date.from(expiresAt));
            URL signed = client.generatePresignedUrl(request);
            return signed.toString();
        } finally {
            client.shutdown();
        }
    }
}

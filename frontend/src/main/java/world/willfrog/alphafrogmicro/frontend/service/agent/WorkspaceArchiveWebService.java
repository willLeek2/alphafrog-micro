package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.WorkspaceArchiveVersion;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetRequest;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetResponse;
import world.willfrog.alphafrogmicro.agent.idl.WorkspaceArchiveSignService;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminAuditLogDao;
import world.willfrog.alphafrogmicro.common.dao.agent.WorkspaceArchiveQueryDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditLog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 用户按逻辑工作区列出归档版本；管理员按运行编号直查主表后，由认证网关读取对象存储并流式转发给浏览器。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkspaceArchiveWebService {

    static final String ARCHIVE_HINT = "归档只保留文件，不保留已安装的软件包和正在运行的进程";
    static final String SOFT_LIMIT_HINT = "工作区已归档，但体积超过 1GiB 软上限";
    static final String SKIPPED_ENTRIES_HINT = "工作区已归档，已跳过管道、符号链接等特殊文件";
    static final String HARD_REJECT_HINT = "工作区未能归档";
    private static final Set<String> READABLE_STATUSES = Set.of("READY", "PARTIAL");
    private static final String OSS_UNCONFIGURED = "oss-unconfigured";
    private static final String REJECTED = "REJECTED";

    private final WorkspaceArchiveQueryDao archiveQueryDao;
    private final AdminAuditLogDao adminAuditLogDao;
    private final ObjectMapper objectMapper;
    private final WorkspaceArchiveObjectFetcher objectFetcher;

    @DubboReference(group = "langchain", check = false)
    private WorkspaceArchiveSignService archiveSignService;

    @Value("${alphafrog.workspace-archive.admin-proxy-read-timeout-millis:1800000}")
    private long adminProxyReadTimeoutMillis = AdminArchiveStream.DEFAULT_TRANSFER_TIMEOUT_MILLIS;

    public Map<String, Object> listForUser(String userId, String runId) {
        AgentRun run = archiveQueryDao.findOwnedVisibleRun(runId, userId);
        if (run != null) {
            return listByRun(run, userId);
        }
        if (archiveQueryDao.findRunById(runId) != null) {
            return null;
        }
        String logicalId = archiveQueryDao.findLogicalWorkspaceIdByRunIdAndUserId(runId, userId);
        if (logicalId == null || logicalId.isBlank()) {
            return null;
        }
        return listByLogical(runId, logicalId, userId);
    }

    public Map<String, Object> listForAdmin(String runId) {
        AgentRun run = archiveQueryDao.findRunById(runId);
        if (run != null) {
            return listByRun(run, run.getUserId());
        }
        String logicalId = archiveQueryDao.findLogicalWorkspaceIdByRunId(runId);
        if (logicalId == null || logicalId.isBlank()) {
            return null;
        }
        String userId = archiveQueryDao.findUserIdByRunId(runId);
        return listByLogical(runId, logicalId, userId);
    }

    public AdminArchiveStream openAdminArchiveStream(String operatorId, String runId, String versionId) {
        WorkspaceArchiveVersion version = archiveQueryDao.findVersionById(versionId);
        if (version == null) {
            return null;
        }
        AgentRun run = archiveQueryDao.findRunById(runId);
        if (run == null) {
            if (runId == null || !runId.equals(version.getRunId())) {
                return null;
            }
        } else {
            String logicalId = resolveLogicalWorkspaceId(run);
            if (logicalId == null || !logicalId.equals(version.getLogicalWorkspaceId())) {
                return null;
            }
        }
        if (version.getStatus() == null || !READABLE_STATUSES.contains(version.getStatus())) {
            return null;
        }
        Long expectedBytes = version.getArchiveSizeBytes();
        if (expectedBytes == null || expectedBytes < 0L) {
            throw new WorkspaceArchiveSizeMismatchException("版本记录缺少归档字节数，无法转发");
        }
        if (archiveSignService == null) {
            throw new WorkspaceArchiveOssUnavailableException("对象存储签发服务暂不可用");
        }
        SignWorkspaceArchiveGetResponse signed;
        try {
            signed = archiveSignService.signGet(
                    SignWorkspaceArchiveGetRequest.newBuilder()
                            .setObjectKey(nvl(version.getObjectKey()))
                            .build());
        } catch (RpcException ex) {
            log.warn("WORKSPACE_ARCHIVE_ADMIN_PROXY_SIGN_FAILED runId={} versionId={} reason={}",
                    runId, versionId, ArchiveProxyLog.withoutQuery(ex.getMessage()));
            throw new WorkspaceArchiveOssUnavailableException("对象存储签发服务暂不可用");
        }
        if (signed == null || signed.getUrl().isBlank()) {
            if (signed != null && OSS_UNCONFIGURED.equals(signed.getError())) {
                throw new WorkspaceArchiveOssUnavailableException("对象存储尚未配置，无法读取归档内容");
            }
            return null;
        }
        WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened;
        try {
            opened = objectFetcher.open(signed.getUrl());
        } catch (IOException ex) {
            log.warn("WORKSPACE_ARCHIVE_ADMIN_PROXY_OPEN_FAILED runId={} versionId={} reason={}",
                    runId, versionId, ArchiveProxyLog.withoutQuery(ex.getMessage()));
            throw new WorkspaceArchiveOssUnavailableException("读取归档对象失败");
        }
        try {
            if (opened.contentLength() != expectedBytes) {
                log.warn("WORKSPACE_ARCHIVE_ADMIN_PROXY_SIZE_MISMATCH runId={} versionId={} versionBytes={} objectBytes={}",
                        runId, versionId, expectedBytes, opened.contentLength());
                throw new WorkspaceArchiveSizeMismatchException("归档对象大小与版本记录不一致");
            }
            AdminAuditLog audit = new AdminAuditLog();
            audit.setAuditId(UUID.randomUUID().toString());
            audit.setOperatorId(operatorId == null ? "" : operatorId);
            audit.setAction("VIEW_WORKSPACE_ARCHIVE");
            audit.setTargetType("WORKSPACE_ARCHIVE_VERSION");
            audit.setTargetId(versionId);
            audit.setBeforeJson("{}");
            audit.setAfterJson(afterJson(runId, versionId));
            audit.setReason("authorized-content-view");
            audit.setIdempotencyKey("workspace-archive-view:" + operatorId + ":" + versionId);
            adminAuditLogDao.insert(audit);
            return new AdminArchiveStream(
                    opened,
                    expectedBytes,
                    nvl(version.getArchiveSha256()),
                    runId,
                    versionId,
                    adminProxyReadTimeoutMillis);
        } catch (RuntimeException ex) {
            try {
                opened.close();
            } catch (IOException closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
    }

    private Map<String, Object> listByRun(AgentRun run, String userId) {
        String logicalId = resolveLogicalWorkspaceId(run);
        return listByLogical(run.getId(), logicalId, userId);
    }

    private Map<String, Object> listByLogical(String runId, String logicalId, String userId) {
        List<Map<String, Object>> versions = new ArrayList<>();
        if (logicalId != null && userId != null && !userId.isBlank()) {
            List<WorkspaceArchiveVersion> rows = archiveQueryDao.listByLogicalWorkspaceId(logicalId, userId);
            if (rows != null) {
                for (WorkspaceArchiveVersion row : rows) {
                    versions.add(toUserVersion(row));
                }
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", runId);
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

    Map<String, Object> toUserVersion(WorkspaceArchiveVersion row) {
        boolean rejected = REJECTED.equals(row.getStatus());
        boolean softLimitExceeded = Boolean.TRUE.equals(row.getSoftLimitExceeded());
        List<String> skippedEntries = parseSkippedEntries(row.getSkippedEntries());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("versionId", row.getVersionId());
        item.put("parentVersionId", row.getParentVersionId());
        item.put("runId", row.getRunId());
        item.put("archiveSha256", row.getArchiveSha256());
        item.put("archiveSizeBytes", row.getArchiveSizeBytes());
        item.put("fileCount", row.getFileCount());
        item.put("createdAt", formatTime(row.getCreatedAt()));
        item.put("terminalStatus", row.getTerminalStatus());
        item.put("versionStatus", row.getStatus());
        item.put("rejectReason", rejected ? row.getRejectReason() : null);
        item.put("softLimitExceeded", softLimitExceeded);
        item.put("skippedEntries", skippedEntries);
        item.put("hint", versionHint(rejected, softLimitExceeded, skippedEntries));
        return item;
    }

    private static String versionHint(boolean rejected, boolean softLimitExceeded, List<String> skippedEntries) {
        if (rejected) {
            return HARD_REJECT_HINT;
        }
        List<String> parts = new ArrayList<>();
        if (softLimitExceeded) {
            parts.add(SOFT_LIMIT_HINT);
        }
        if (skippedEntries != null && !skippedEntries.isEmpty()) {
            parts.add(SKIPPED_ENTRIES_HINT);
        }
        if (parts.isEmpty()) {
            return null;
        }
        return String.join("；", parts);
    }

    private List<String> parseSkippedEntries(String raw) {
        if (raw == null || raw.isBlank() || "null".equals(raw.trim())) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node == null || !node.isArray()) {
                return List.of();
            }
            List<String> items = new ArrayList<>();
            for (JsonNode item : node) {
                if (item == null || item.isNull()) {
                    continue;
                }
                String text = item.asText();
                if (text != null && !text.isBlank()) {
                    items.add(text);
                }
            }
            return items;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String afterJson(String runId, String versionId) {
        try {
            return objectMapper.writeValueAsString(Map.of("runId", nvl(runId), "versionId", nvl(versionId)));
        } catch (JsonProcessingException ignored) {
            return "{}";
        }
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

    private static String formatTime(java.time.OffsetDateTime value) {
        if (value == null) {
            return null;
        }
        return value.toInstant().toString();
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}

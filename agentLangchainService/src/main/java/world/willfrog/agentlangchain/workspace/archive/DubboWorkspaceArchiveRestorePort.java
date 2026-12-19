package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.tools.python.WorkspaceArchiveRestorePort;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.RestoreWorkspaceVersionRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.RestoreWorkspaceVersionResponse;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class DubboWorkspaceArchiveRestorePort implements WorkspaceArchiveRestorePort {

    private static final Set<String> SUCCESS_RESULTS = Set.of("RESTORED", "EXISTING");
    private static final long RESTORE_WAIT_DEADLINE_MS = TimeUnit.MINUTES.toMillis(9);
    private static final long RESTORE_POLL_MS = 1_000L;

    private final ObjectMapper objectMapper;
    volatile Sleeper sleeper = Thread::sleep;

    @DubboReference(
            timeout = 2_100_000,
            retries = 0,
            methods = {
                    @org.apache.dubbo.config.annotation.Method(
                            name = "persistWorkspaceVersion", timeout = 610_000, retries = 0),
                    @org.apache.dubbo.config.annotation.Method(
                            name = "pruneWorkspaceVersions", timeout = 610_000, retries = 0),
                    @org.apache.dubbo.config.annotation.Method(
                            name = "restoreWorkspaceVersion", timeout = 610_000, retries = 0),
                    @org.apache.dubbo.config.annotation.Method(
                            name = "listWorkspaceVersions", timeout = 610_000, retries = 0),
                    @org.apache.dubbo.config.annotation.Method(
                            name = "listExpiredWorkspaceVersions", timeout = 610_000, retries = 0)
            })
    private PythonSandboxService sandbox;

    @Value("${agent.workspace.archive.oss-endpoint:}")
    private String ossEndpoint = "";
    @Value("${agent.workspace.archive.oss-bucket:}")
    private String ossBucket = "";
    @Value("${agent.workspace.archive.oss-access-key-id:}")
    private String ossAccessKeyId = "";
    @Value("${agent.workspace.archive.oss-access-key-secret:}")
    private String ossAccessKeySecret = "";
    @Value("${agent.workspace.archive.signed-url-ttl-seconds:900}")
    private long signedUrlTtlSeconds = WorkspaceArchiveOssSigner.DEFAULT_SIGNED_URL_TTL_SECONDS;

    @Autowired(required = false)
    private NacosMemoryConfigs nacosMemoryConfigs;

    public DubboWorkspaceArchiveRestorePort(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void restoreIfNeeded(AgentRun run, String workspaceId, String workspaceGeneration) {
        if (run == null || workspaceId == null || workspaceId.isBlank()) {
            return;
        }
        String versionId = readExt(run, "workspace_restore_version_id");
        if (versionId == null || versionId.isBlank()) {
            return;
        }
        if (ossEndpoint.isBlank() || ossBucket.isBlank()
                || ossAccessKeyId.isBlank() || ossAccessKeySecret.isBlank()) {
            log.info("对象存储尚未配置，跳过工作区恢复: runId={}", run.getId());
            return;
        }
        String objectKey = readExt(run, "workspace_restore_object_key");
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalStateException("工作区归档恢复缺少已冻结的对象路径: runId=" + run.getId());
        }
        WorkspaceArchiveOssKeys.requireAllowed(objectKey);
        Instant expiresAt = Instant.now().plusSeconds(effectiveSignedUrlTtlSeconds());
        String downloadUrl = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.GET, ossEndpoint, ossBucket, objectKey,
                ossAccessKeyId, ossAccessKeySecret, expiresAt);
        RestoreWorkspaceVersionRequest request = RestoreWorkspaceVersionRequest.newBuilder()
                .setRunId(run.getId())
                .setWorkspaceId(workspaceId)
                .setWorkspaceGeneration(workspaceGeneration == null ? "" : workspaceGeneration)
                .setVersionId(versionId)
                .setIdempotencyKey("restore:" + run.getId() + ":" + versionId)
                .setDownloadUrl(downloadUrl)
                .build();
        long deadline = System.currentTimeMillis() + RESTORE_WAIT_DEADLINE_MS;
        while (true) {
            RestoreWorkspaceVersionResponse response = sandbox.restoreWorkspaceVersion(request);
            if (response == null || response.hasErrorDetail()) {
                throw new IllegalStateException("工作区归档恢复失败: "
                        + (response == null ? "empty" : response.getError()));
            }
            if (SUCCESS_RESULTS.contains(response.getResult())) {
                return;
            }
            if ("BUSY".equals(response.getResult())) {
                if (System.currentTimeMillis() >= deadline) {
                    throw new IllegalStateException("工作区归档恢复等待超时: " + response.getError());
                }
                sleepQuietly();
                continue;
            }
            throw new IllegalStateException("工作区归档恢复失败: "
                    + (response.getError().isBlank() ? response.getResult() : response.getError()));
        }
    }

    private void sleepQuietly() {
        try {
            sleeper.sleep(RESTORE_POLL_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("工作区归档恢复等待被中断", interrupted);
        }
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private long effectiveSignedUrlTtlSeconds() {
        long ttl = signedUrlTtlSeconds;
        if (nacosMemoryConfigs != null) {
            var raw = nacosMemoryConfigs.get("python-sandbox.json");
            if (raw.isPresent()) {
                try {
                    JsonNode value = objectMapper.readTree(raw.get()).get("archiveSignedUrlTtlSeconds");
                    if (value != null && value.canConvertToLong()) {
                        ttl = value.longValue();
                    }
                } catch (Exception ignored) {
                    // 热配置解析失败时沿用启动值。
                }
            }
        }
        return WorkspaceArchiveOssSigner.clampTtlSeconds(ttl);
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
}

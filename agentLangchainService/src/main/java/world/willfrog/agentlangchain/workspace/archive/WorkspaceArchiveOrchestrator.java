package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.WorkspaceArchiveJob;
import world.willfrog.agent.platform.entity.WorkspaceArchivePrune;
import world.willfrog.agent.platform.event.AgentRunFinalizedEvent;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchiveJobMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchivePruneMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agentlangchain.gateway.LaneScopeGateway;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.sandbox.idl.PersistWorkspaceVersionRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PersistWorkspaceVersionResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.PruneWorkspaceVersionsRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PruneWorkspaceVersionsResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.QueryWorkspaceRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.QueryWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceVersion;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 运行进入终态后冻结归档快照，签发只写短期链接，并让沙箱打包上传。
 * 超限淘汰由编排侧签发单次删除链接，沙箱先删对象再删版本行。
 */
@Component
@ConditionalOnExpression("${agent.langchain.provider.enabled:false} and ${agent.workspace.archive-enabled:false}")
@Slf4j
public class WorkspaceArchiveOrchestrator {

    private static final Set<String> ARCHIVE_STATUSES = Set.of(
            AgentRunStatus.COMPLETED.name(),
            AgentRunStatus.PARTIAL.name(),
            AgentRunStatus.FAILED.name(),
            AgentRunStatus.CANCELED.name());
    private static final Set<String> PERSIST_FINISHED = Set.of(
            "SUCCEEDED", "SKIPPED", "REJECTED", "ABANDONED");
    static final String DELETE_UNSETTLED_MESSAGE =
            "run_delete_unsettled: 子代理或外部任务仍在收尾，请稍后再删除";
    static final String DELETE_ARCHIVE_UNSETTLED_MESSAGE =
            "run_delete_archive_unsettled: 工作区归档仍在收尾，请稍后再删除";

    private final AgentRunMapper runs;
    private final WorkspaceArchiveJobMapper jobs;
    private final WorkspaceArchivePruneMapper prunes;
    private final ObjectMapper objectMapper;
    private final RunOwnershipGateway ownership;
    private final ConcurrentHashMap<String, PersistLockEntry> persistLocks = new ConcurrentHashMap<>();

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
    @Value("${agent.workspace.archive.oss-prefix:alphafrog-sandbox-v1}")
    private String ossPrefix = "alphafrog-sandbox-v1";
    @Value("${agent.workspace.archive.signed-url-ttl-seconds:900}")
    private long signedUrlTtlSeconds = WorkspaceArchiveOssSigner.DEFAULT_SIGNED_URL_TTL_SECONDS;
    @Value("${agent.workspace.archive.delete-lock-wait-seconds:5}")
    private long deleteLockWaitSeconds = 5;

    @Autowired(required = false)
    private NacosMemoryConfigs nacosMemoryConfigs;

    @Autowired(required = false)
    @Qualifier("workspaceArchiveExecutor")
    private TaskExecutor archiveExecutor;

    public WorkspaceArchiveOrchestrator(AgentRunMapper runs,
                                        WorkspaceArchiveJobMapper jobs,
                                        WorkspaceArchivePruneMapper prunes,
                                        ObjectMapper objectMapper,
                                        RunOwnershipGateway ownership) {
        this.runs = runs;
        this.jobs = jobs;
        this.prunes = prunes;
        this.objectMapper = objectMapper;
        this.ownership = ownership;
    }

    public void onRunFinalized(AgentRunFinalizedEvent event) {
        if (event == null || event.runId() == null || event.runId().isBlank()) {
            return;
        }
        if (event.conservative()) {
            log.info("跳过到期转入的归档: runId={} status={}", event.runId(), event.terminalStatus());
            return;
        }
        if (event.terminalStatus() == null || !ARCHIVE_STATUSES.contains(event.terminalStatus())) {
            log.info("跳过非归档终态: runId={} status={}", event.runId(), event.terminalStatus());
            return;
        }
        PersistLockEntry entry = retainPersistLock(event.runId());
        entry.lock.lock();
        try {
            freezeSnapshotIfStillVisible(event.runId());
        } finally {
            unlockPersist(event.runId(), entry);
        }
    }

    private void freezeSnapshotIfStillVisible(String runId) {
        AgentRun run = runs.findById(runId);
        if (run == null || run.getCompletedAt() == null) {
            log.warn("归档时运行主表没有完成时间: runId={}", runId);
            return;
        }
        if (run.getUserHiddenAt() != null || runs.isDeletionStarted(run.getId())) {
            log.info("运行已隐藏或进入删除，放弃本次快照: runId={}", run.getId());
            return;
        }
        if (run.getStatus() == null || !ARCHIVE_STATUSES.contains(run.getStatus().name())) {
            log.info("归档时运行已离开终态，放弃本次快照: runId={} status={}",
                    runId, run.getStatus());
            return;
        }
        String parentVersionId = jobs.findLatestSucceededVersionId(run.getId());
        if (parentVersionId == null || parentVersionId.isBlank()) {
            parentVersionId = readExt(run, "workspace_restore_parent_version_id");
        }
        if (parentVersionId == null || parentVersionId.isBlank()) {
            parentVersionId = readExt(run, "workspace_restore_version_id");
        }
        String jobId = UUID.randomUUID().toString();
        jobs.insertFrozenSnapshot(jobId, run.getId(), run.getUserId(), run.getCompletedAt(),
                run.getStatus().name(), blankToNull(parentVersionId));
        WorkspaceArchiveJob job = jobs.findByRunAndCompletedAt(run.getId(), run.getCompletedAt());
        if (job == null || persistFinished(job.getStatus())) {
            return;
        }
        submitPersist(run, job);
    }

    /**
     * 拿到这些运行的归档锁后，把尚未成功的作业标为因删除而停止。
     * 调用方必须在软隐藏或物理删除分类写完之后关闭返回值，避免新建快照。
     */
    public AutoCloseable abandonUnfinishedAndWait(Collection<String> runIds) {
        PersistLockLease lease = new PersistLockLease();
        List<String> ids = uniqueRunIds(runIds);
        try {
            for (String runId : ids) {
                lease.hold(runId, tryLockPersistOrThrow(runId));
            }
            for (String runId : ids) {
                jobs.markAbandonedIfUnfinished(runId, "deletion-requested");
            }
            return lease;
        } catch (RuntimeException failure) {
            lease.close();
            throw failure;
        }
    }

    @Scheduled(fixedDelayString = "${agent.workspace.archive.retry-ms:30000}",
            initialDelayString = "${agent.workspace.archive.retry-initial-ms:15000}")
    public void retryUnfinishedJobs() {
        String deploymentId = ownership.currentDeploymentId();
        String laneTag = LaneScopeGateway.normalizeLaneTag(ownership.currentLaneTag());
        try {
            List<WorkspaceArchiveJob> pending = jobs.listRetryable(20, deploymentId, laneTag);
            if (pending != null) {
                for (WorkspaceArchiveJob job : pending) {
                    try {
                        AgentRun run = runs.findById(job.getRunId());
                        if (run == null) {
                            jobs.markAbandonedIfUnfinished(job.getRunId(), "orphan-run-deleted");
                            continue;
                        }
                        if (!ownership.owns(run)) {
                            continue;
                        }
                        persistIfConfigured(run, job);
                    } catch (RuntimeException failure) {
                        log.warn("归档补偿上传失败，保留待重试: runId={} completedAt={}",
                                job.getRunId(), job.getCompletedAt(), failure);
                    }
                }
            }
        } catch (RuntimeException failure) {
            log.warn("归档作业补偿扫描失败，继续淘汰重试", failure);
        }
        retryPendingPrunes(laneTag);
    }

    private void submitPersist(AgentRun run, WorkspaceArchiveJob job) {
        if (archiveExecutor == null) {
            persistIfConfigured(run, job);
            return;
        }
        archiveExecutor.execute(() -> {
            try {
                persistIfConfigured(run, job);
            } catch (RuntimeException failure) {
                log.warn("归档异步上传失败，保留待重试: runId={} completedAt={}",
                        job.getRunId(), job.getCompletedAt(), failure);
            }
        });
    }

    void persistIfConfigured(AgentRun run) {
        WorkspaceArchiveJob job = jobs.findByRunAndCompletedAt(run.getId(), run.getCompletedAt());
        persistIfConfigured(run, job);
    }

    void persistIfConfigured(AgentRun run, WorkspaceArchiveJob job) {
        if (run == null || job == null || job.getCompletedAt() == null) {
            return;
        }
        PersistLockEntry entry = retainPersistLock(run.getId());
        entry.lock.lock();
        try {
            persistIfConfiguredLocked(run, job);
        } finally {
            unlockPersist(run.getId(), entry);
        }
    }

    private void persistIfConfiguredLocked(AgentRun run, WorkspaceArchiveJob job) {
        AgentRun latestRun = runs.findById(run.getId());
        if (latestRun != null && (latestRun.getUserHiddenAt() != null
                || runs.isDeletionStarted(latestRun.getId()))) {
            jobs.markAbandonedIfUnfinished(run.getId(),
                    latestRun.getUserHiddenAt() != null ? "user-hidden" : "deletion-started");
            return;
        }
        WorkspaceArchiveJob latestJob = jobs.findByRunAndCompletedAt(run.getId(), job.getCompletedAt());
        if (latestJob == null || persistFinished(latestJob.getStatus())) {
            return;
        }
        if (ossEndpoint.isBlank() || ossBucket.isBlank()
                || ossAccessKeyId.isBlank() || ossAccessKeySecret.isBlank()) {
            log.info("对象存储尚未配置，归档快照已冻结、暂不上传: runId={}", run.getId());
            return;
        }
        if (!runs.isWorkspaceRetentionSettled(run.getId())) {
            log.info("工作区责任尚未结清，归档保持待重试: runId={}", run.getId());
            jobs.touchUpdatedAt(run.getId(), job.getCompletedAt());
            return;
        }
        OffsetDateTime frozenCompletedAt = latestJob.getCompletedAt();
        String terminalStatus = nvl(latestJob.getTerminalStatus());
        String parentVersionId = nvl(latestJob.getParentVersionId());
        QueryWorkspaceResponse query = LaneScopeGateway.call(run, () -> sandbox.queryWorkspace(
                QueryWorkspaceRequest.newBuilder().setRunId(run.getId()).build()));
        if (query == null || !query.hasWorkspace()) {
            jobs.markStatusIfUnfinished(run.getId(), frozenCompletedAt, "SKIPPED", null, null,
                    "no-local-workspace");
            return;
        }
        String workspaceId = query.getWorkspace().getWorkspaceId();
        String objectKey = ossPrefix + "/" + run.getId() + "/" + frozenCompletedAt.toInstant()
                + ".tgz";
        WorkspaceArchiveOssKeys.requireAllowed(objectKey);
        Instant expiresAt = Instant.now().plusSeconds(effectiveSignedUrlTtlSeconds());
        String uploadUrl = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.PUT, ossEndpoint, ossBucket, objectKey,
                ossAccessKeyId, ossAccessKeySecret, expiresAt);
        String deleteUrl = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.DELETE, ossEndpoint, ossBucket, objectKey,
                ossAccessKeyId, ossAccessKeySecret, expiresAt);
        String completedAt = frozenCompletedAt.withOffsetSameInstant(ZoneOffset.UTC).toString();
        String idempotencyKey = run.getId() + ":" + completedAt;
        PersistWorkspaceVersionResponse persisted = LaneScopeGateway.call(run, () ->
                sandbox.persistWorkspaceVersion(
                        PersistWorkspaceVersionRequest.newBuilder()
                                .setRunId(run.getId())
                                .setWorkspaceId(workspaceId)
                                .setWorkspaceGeneration(query.getWorkspace().getWorkspaceGeneration())
                                .setParentVersionId(parentVersionId)
                                .setTerminalStatus(terminalStatus)
                                .setIdempotencyKey(idempotencyKey)
                                .setUploadUrl(uploadUrl)
                                .setDeleteUrl(deleteUrl)
                                .setObjectKey(objectKey)
                                .setCompletedAt(completedAt)
                                .setUserId(nvl(run.getUserId()))
                                .setLogicalWorkspaceId(nvl(readExt(run, "workspace_restore_logical_workspace_id")))
                                .build()));
        WorkspaceArchiveJob afterPersist = jobs.findByRunAndCompletedAt(run.getId(), frozenCompletedAt);
        if (afterPersist != null && persistFinished(afterPersist.getStatus())) {
            if ("ABANDONED".equals(afterPersist.getStatus())
                    && persisted != null
                    && persisted.hasVersion()
                    && !persisted.getVersion().getVersionId().isBlank()) {
                pruneStale(run, persisted.getVersion());
            }
            return;
        }
        if (persisted == null || persisted.hasErrorDetail()) {
            jobs.markStatusIfUnfinished(run.getId(), frozenCompletedAt, "FAILED", null, objectKey,
                    persisted == null ? "empty-persist-response" : persisted.getError());
            return;
        }
        if ("BUSY".equals(persisted.getResult())) {
            jobs.markStatusIfUnfinished(run.getId(), frozenCompletedAt, "PENDING", null, objectKey,
                    persisted.getError());
            return;
        }
        if ("REJECTED".equals(persisted.getResult())) {
            jobs.markStatusIfUnfinished(run.getId(), frozenCompletedAt, "REJECTED", null, objectKey,
                    persisted.getError());
            return;
        }
        if (!persisted.getError().isBlank()
                && !"CREATED".equals(persisted.getResult())
                && !"EXISTING".equals(persisted.getResult())) {
            jobs.markStatusIfUnfinished(run.getId(), frozenCompletedAt, "FAILED", null, objectKey,
                    persisted.getError());
            return;
        }
        WorkspaceVersion version = persisted.getVersion();
        int marked = jobs.markStatusIfUnfinished(run.getId(), frozenCompletedAt, "SUCCEEDED",
                version.getVersionId().isBlank() ? null : version.getVersionId(),
                version.getObjectKey().isBlank() ? objectKey : version.getObjectKey(),
                persisted.getError());
        if (marked != 1) {
            if (!version.getVersionId().isBlank()) {
                pruneStale(run, version);
            }
            return;
        }
        for (WorkspaceVersion stale : persisted.getStaleVersionsList()) {
            pruneStale(run, stale);
        }
        retryPendingPrunes(LaneScopeGateway.normalizeLaneTag(ownership.currentLaneTag()));
    }

    /**
     * 过期归档清理入口：前缀校验后签发 DELETE，沙箱先删对象再删行。
     * 失败保留版本行，下一轮扫描重试。
     */
    public void pruneExpiredArchive(String workspaceId, String versionId, String objectKey) {
        WorkspaceVersion.Builder stale = WorkspaceVersion.newBuilder()
                .setVersionId(nvl(versionId))
                .setObjectKey(nvl(objectKey));
        if (workspaceId != null && !workspaceId.isBlank()) {
            stale.setWorkspaceId(workspaceId);
        }
        AgentRun laneCarrier = new AgentRun();
        laneCarrier.setLaneTag(LaneScopeGateway.currentLaneTag());
        pruneStale(laneCarrier, stale.build());
    }

    private void retryPendingPrunes(String laneTag) {
        List<WorkspaceArchivePrune> pending = prunes.listRetryable(20, laneTag);
        if (pending == null || pending.isEmpty()) {
            return;
        }
        for (WorkspaceArchivePrune row : pending) {
            try {
                AgentRun run = row.getRunId() == null || row.getRunId().isBlank()
                        ? null : runs.findById(row.getRunId());
                if (run == null) {
                    run = new AgentRun();
                    run.setLaneTag(row.getLaneTag());
                } else if (!ownership.owns(run)) {
                    continue;
                }
                pruneStale(run, toVersion(row));
            } catch (RuntimeException failure) {
                log.warn("归档淘汰补偿失败，保留待重试: versionId={}", row.getVersionId(), failure);
            }
        }
    }

    private void pruneStale(AgentRun run, WorkspaceVersion stale) {
        if (stale.getObjectKey().isBlank() || stale.getVersionId().isBlank()) {
            return;
        }
        String pruneWorkspaceId = !stale.getWorkspaceId().isBlank()
                ? stale.getWorkspaceId()
                : stale.getLogicalWorkspaceId();
        if (pruneWorkspaceId.isBlank()) {
            log.warn("跳过缺少工作区身份的归档删除: versionId={}", stale.getVersionId());
            return;
        }
        try {
            WorkspaceArchiveOssKeys.requireAllowed(stale.getObjectKey());
        } catch (IllegalArgumentException rejected) {
            enqueuePrune(run, stale, pruneWorkspaceId);
            prunes.markAttempt(stale.getVersionId(), "REJECTED", rejected.getMessage());
            log.warn("跳过越出 alphafrog-sandbox-v1/ 前缀的过期对象删除: versionId={} objectKey={}",
                    stale.getVersionId(), stale.getObjectKey());
            return;
        }
        enqueuePrune(run, stale, pruneWorkspaceId);
        if (ossEndpoint.isBlank() || ossBucket.isBlank()
                || ossAccessKeyId.isBlank() || ossAccessKeySecret.isBlank()) {
            log.info("对象存储尚未配置，归档删除保留下次重试: versionId={}", stale.getVersionId());
            return;
        }
        Instant expiresAt = Instant.now().plusSeconds(effectiveSignedUrlTtlSeconds());
        String deleteUrl = WorkspaceArchiveOssSigner.sign(
                WorkspaceArchiveOssSigner.Permission.DELETE, ossEndpoint, ossBucket, stale.getObjectKey(),
                ossAccessKeyId, ossAccessKeySecret, expiresAt);
        PruneWorkspaceVersionsRequest request = PruneWorkspaceVersionsRequest.newBuilder()
                .setWorkspaceId(pruneWorkspaceId)
                .setVersionId(stale.getVersionId())
                .setIdempotencyKey("prune:" + stale.getVersionId())
                .setDeleteUrl(deleteUrl)
                .build();
        PruneWorkspaceVersionsResponse pruned = run == null
                ? sandbox.pruneWorkspaceVersions(request)
                : LaneScopeGateway.call(run, () -> sandbox.pruneWorkspaceVersions(request));
        if (pruned == null || pruned.hasErrorDetail()) {
            String error = pruned == null ? "empty" : pruned.getError();
            prunes.markAttempt(stale.getVersionId(), "PENDING", error);
            log.warn("淘汰过期版本未得到确认: versionId={} error={}",
                    stale.getVersionId(), error);
            return;
        }
        if ("BUSY".equals(pruned.getOutcome())) {
            prunes.markAttempt(stale.getVersionId(), "PENDING", nvl(pruned.getError()));
            log.info("淘汰过期版本忙碌，下次重试: versionId={} error={}",
                    stale.getVersionId(), pruned.getError());
            return;
        }
        if ("REJECTED".equals(pruned.getOutcome())) {
            prunes.markAttempt(stale.getVersionId(), "REJECTED", nvl(pruned.getError()));
            log.warn("淘汰过期版本被拒绝: versionId={} error={}",
                    stale.getVersionId(), pruned.getError());
            return;
        }
        if (pruned.getDeleted()
                || "DELETED".equals(pruned.getOutcome())
                || "MISSING".equals(pruned.getOutcome())) {
            prunes.markAttempt(stale.getVersionId(), "SUCCEEDED", nvl(pruned.getError()));
            return;
        }
        prunes.markAttempt(stale.getVersionId(), "PENDING", nvl(pruned.getError()));
    }

    private void enqueuePrune(AgentRun run, WorkspaceVersion stale, String pruneWorkspaceId) {
        String rawLaneTag = run != null && run.getLaneTag() != null && !run.getLaneTag().isBlank()
                ? run.getLaneTag()
                : LaneScopeGateway.currentLaneTag();
        prunes.upsertPending(
                UUID.randomUUID().toString(),
                stale.getVersionId(),
                pruneWorkspaceId,
                blankToNull(stale.getLogicalWorkspaceId()),
                stale.getObjectKey(),
                run == null || run.getId() == null || run.getId().isBlank() ? null : run.getId(),
                LaneScopeGateway.normalizeLaneTag(rawLaneTag));
    }

    private static WorkspaceVersion toVersion(WorkspaceArchivePrune row) {
        WorkspaceVersion.Builder builder = WorkspaceVersion.newBuilder()
                .setVersionId(nvl(row.getVersionId()))
                .setObjectKey(nvl(row.getObjectKey()))
                .setWorkspaceId(nvl(row.getWorkspaceId()));
        if (row.getLogicalWorkspaceId() != null && !row.getLogicalWorkspaceId().isBlank()) {
            builder.setLogicalWorkspaceId(row.getLogicalWorkspaceId());
        }
        return builder.build();
    }

    private static boolean persistFinished(String status) {
        return status != null && PERSIST_FINISHED.contains(status);
    }

    long effectiveSignedUrlTtlSeconds() {
        return WorkspaceArchiveSignedUrlTtl.effective(
                signedUrlTtlSeconds, nacosMemoryConfigs, objectMapper);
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

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }

    OffsetDateTime completedAtOrThrow(AgentRun run) {
        return run.getCompletedAt();
    }

    private PersistLockEntry retainPersistLock(String runId) {
        return persistLocks.compute(runId, (ignored, existing) -> {
            PersistLockEntry entry = existing == null ? new PersistLockEntry() : existing;
            entry.refs++;
            return entry;
        });
    }

    private void releasePersistLock(String runId) {
        persistLocks.computeIfPresent(runId, (ignored, entry) -> {
            entry.refs--;
            return entry.refs == 0 ? null : entry;
        });
    }

    private PersistLockEntry tryLockPersistOrThrow(String runId) {
        PersistLockEntry entry = retainPersistLock(runId);
        boolean acquired;
        try {
            acquired = entry.lock.tryLock(Math.max(0L, deleteLockWaitSeconds), TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            releasePersistLock(runId);
            Thread.currentThread().interrupt();
            throw new IllegalStateException(DELETE_ARCHIVE_UNSETTLED_MESSAGE, interrupted);
        }
        if (!acquired) {
            releasePersistLock(runId);
            throw new IllegalStateException(DELETE_ARCHIVE_UNSETTLED_MESSAGE);
        }
        return entry;
    }

    private void unlockPersist(String runId, PersistLockEntry entry) {
        entry.lock.unlock();
        releasePersistLock(runId);
    }

    private static List<String> uniqueRunIds(Collection<String> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String runId : runIds) {
            if (runId != null && !runId.isBlank()) {
                unique.add(runId);
            }
        }
        return List.copyOf(unique);
    }

    /**
     * 删除流程持有的归档锁。关闭后才允许该运行再次建立归档快照。
     */
    public final class PersistLockLease implements AutoCloseable {
        private final List<HeldPersistLock> held = new ArrayList<>();
        private boolean closed;

        private void hold(String runId, PersistLockEntry entry) {
            held.add(new HeldPersistLock(runId, entry));
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            for (int index = held.size() - 1; index >= 0; index--) {
                HeldPersistLock item = held.get(index);
                unlockPersist(item.runId(), item.entry());
            }
            held.clear();
        }
    }

    private record HeldPersistLock(String runId, PersistLockEntry entry) {
    }

    static final class PersistLockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int refs;
    }
}

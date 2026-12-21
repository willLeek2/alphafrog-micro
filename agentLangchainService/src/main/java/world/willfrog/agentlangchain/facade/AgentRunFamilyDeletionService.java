package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchiveJobMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;

import java.util.ArrayList;
import java.util.List;

/** 把用户的一次删除扩展到已结清的整棵调用树，避免留下可见的孤立子 Run。 */
@Service
@RequiredArgsConstructor
public class AgentRunFamilyDeletionService {
    private static final ObjectMapper EXT_MAPPER = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final AgentRunMapper runs;
    private final ChildRunIntentStore children;
    private final WorkspaceArchiveJobMapper archiveJobs;

    /** 锁住可删除的调用树并返回当前行，不写删除标记。 */
    @Transactional
    public List<AgentRun> snapshotDeletableFamily(String rootRunId, String userId) {
        return lockDeletableFamily(rootRunId, userId);
    }

    /** 按归档结果与本地工作区存在性划分隐藏与物理删除。 */
    public DeletionClassification classify(List<AgentRun> family, LocalWorkspaceProbe probe) {
        List<String> hideRunIds = new ArrayList<>();
        List<String> physicalRunIds = new ArrayList<>();
        List<String> workspaceRunIds = new ArrayList<>();
        for (AgentRun run : family) {
            boolean archived = archiveJobs != null && archiveJobs.hasSucceeded(run.getId());
            boolean disabled = workspaceExplicitlyDisabled(run);
            if (!disabled && !archived && probe.hasCreatedLocalWorkspace(run.getId())) {
                hideRunIds.add(run.getId());
            } else {
                physicalRunIds.add(run.getId());
                if (!disabled) {
                    workspaceRunIds.add(run.getId());
                }
            }
        }
        return new DeletionClassification(
                family.stream().map(AgentRun::getId).toList(),
                hideRunIds,
                physicalRunIds,
                workspaceRunIds);
    }

    public boolean needsWorkspaceLookup(AgentRun run) {
        return !workspaceExplicitlyDisabled(run);
    }

    /** 只给将物理删除的 Run 写删除标记。隐藏路径不写 deletion_started_at。 */
    @Transactional
    public void beginPhysicalDeletion(String rootRunId, String userId, List<String> physicalRunIds) {
        List<AgentRun> family = lockDeletableFamily(rootRunId, userId);
        java.util.Set<String> allowed = family.stream().map(AgentRun::getId)
                .collect(java.util.stream.Collectors.toSet());
        for (String runId : physicalRunIds) {
            if (!allowed.contains(runId)) {
                throw new IllegalStateException("物理删除名单与当前调用树不一致：" + runId);
            }
            if (runs.markDeletionStarted(runId, userId) != 1) {
                throw new IllegalStateException("无法持久标记待删除 Run：" + runId);
            }
        }
    }

    @Transactional
    public void hideUnarchivedRuns(String userId, List<String> hideRunIds) {
        for (String runId : hideRunIds) {
            if (archiveJobs != null) {
                archiveJobs.markAbandonedIfUnfinished(runId, "deletion-requested");
            }
            if (runs.hideUnarchived(runId, userId, "workspace-not-archived") != 1) {
                throw new IllegalStateException("隐藏未归档 Run 时状态已变化：" + runId);
            }
        }
    }

    public record DeletionClassification(List<String> runIds,
                                         List<String> hideRunIds,
                                         List<String> physicalRunIds,
                                         List<String> workspaceRunIds) {
        public DeletionClassification {
            runIds = List.copyOf(runIds);
            hideRunIds = List.copyOf(hideRunIds);
            physicalRunIds = List.copyOf(physicalRunIds);
            workspaceRunIds = List.copyOf(workspaceRunIds);
        }
    }

    @FunctionalInterface
    public interface LocalWorkspaceProbe {
        boolean hasCreatedLocalWorkspace(String runId);
    }

    private static boolean workspaceExplicitlyDisabled(AgentRun run) {
        String ext = run.getExt();
        if (ext == null || ext.isBlank()) {
            return false;
        }
        try {
            JsonNode root = EXT_MAPPER.readTree(ext);
            JsonNode enabled = root == null || !root.isObject()
                    ? null : root.get("python_workspace_enabled");
            return enabled != null && enabled.isBoolean() && !enabled.booleanValue();
        } catch (Exception malformedExt) {
            // 配置损坏时不能断言此 Run 从未创建过工作区，继续要求沙箱确认。
            return false;
        }
    }

    /** 需要工作区确认的 Run 已经封口、查盘和删盘后，才允许物理删除这些行。 */
    @Transactional
    public List<String> finishDeletionAfterResourcesConfirmed(String rootRunId, String userId,
                                                               List<String> physicalRunIds) {
        List<AgentRun> family = lockDeletableFamily(rootRunId, userId);
        java.util.Set<String> familyIds = family.stream().map(AgentRun::getId)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        java.util.Set<String> physical = physicalRunIds == null
                ? java.util.Set.of()
                : new java.util.LinkedHashSet<>(physicalRunIds);
        if (!familyIds.containsAll(physical)) {
            throw new IllegalStateException("整棵调用树的删除计划与资源确认结果不一致");
        }
        for (AgentRun run : family) {
            boolean marked = runs.isDeletionStarted(run.getId());
            boolean expectedPhysical = physical.contains(run.getId());
            if (marked != expectedPhysical) {
                throw new IllegalStateException("Run 的持久删除标记与物理删除名单不一致：" + run.getId());
            }
        }
        // 子意图可能引用更深一层的子 Run：先删关系，再删 Run 主记录。
        runs.deleteChildIntentsByRoot(rootRunId);
        List<String> deleted = new ArrayList<>(physical.size());
        for (int i = 0; i < family.size() - 1; i++) {
            AgentRun child = family.get(i);
            if (!physical.contains(child.getId())) {
                continue;
            }
            finishOne(child, userId);
            deleted.add(child.getId());
        }
        runs.deleteEmptyTreeCapacityByRoot(rootRunId);
        AgentRun root = family.get(family.size() - 1);
        if (physical.contains(root.getId())) {
            finishOne(root, userId);
            deleted.add(rootRunId);
        }
        return List.copyOf(deleted);
    }

    private List<AgentRun> lockDeletableFamily(String rootRunId, String userId) {
        AgentRun root = runs.findByIdAndUserForUpdate(rootRunId, userId);
        if (root == null) {
            throw new IllegalArgumentException("run not found");
        }
        if (runs.isChildRun(rootRunId)) {
            throw new IllegalStateException("子代理是内部执行记录，请通过父 Run 管理");
        }
        if (running(root.getStatus())) {
            throw new IllegalStateException("run is running, cancel/pause first");
        }
        if (children.hasUnsettledDescendants(rootRunId)) {
            throw new IllegalStateException(
                    "run_delete_unsettled: 子代理或外部任务仍在收尾，稍后再删除父 Run");
        }

        List<AgentRun> childRuns = runs.listChildRunsByRootForUpdate(rootRunId);
        if (!childRuns.isEmpty() && !terminal(root.getStatus())) {
            throw new IllegalStateException("父 Run 尚未结束，请先取消后再删除父子记录");
        }
        for (AgentRun child : childRuns) {
            if (!userId.equals(child.getUserId()) || !terminal(child.getStatus())) {
                throw new IllegalStateException("子 Run 身份或终态尚未确认，不能删除父子记录");
            }
        }
        List<AgentRun> family = new ArrayList<>(childRuns.size() + 1);
        family.addAll(childRuns);
        family.add(root);
        return List.copyOf(family);
    }

    private void finishOne(AgentRun run, String userId) {
        if (runs.deleteMarkedByIdAndUser(run.getId(), userId) != 1) {
            throw new IllegalStateException("删除 Run 时状态已变化：" + run.getId());
        }
    }

    private static boolean terminal(AgentRunStatus status) {
        return status == AgentRunStatus.COMPLETED || status == AgentRunStatus.PARTIAL
                || status == AgentRunStatus.FAILED || status == AgentRunStatus.CANCELED
                || status == AgentRunStatus.EXPIRED;
    }

    private static boolean running(AgentRunStatus status) {
        return status == AgentRunStatus.RECEIVED || status == AgentRunStatus.PLANNING
                || status == AgentRunStatus.EXECUTING || status == AgentRunStatus.SUMMARIZING
                || status == AgentRunStatus.CANCELING || status == AgentRunStatus.WAITING_TOOL_JOB;
    }
}

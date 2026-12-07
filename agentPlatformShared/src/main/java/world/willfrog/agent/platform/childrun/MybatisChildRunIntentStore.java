package world.willfrog.agent.platform.childrun;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.agent.platform.mapper.ChildRunIntentMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 父节点挂起事务内预留身份、投递事实和根树名额。调用方控制事务边界，任何异常使整组写入回滚。
 * 领取后的子 Run 创建和受理确认也由调用方放进同一事务，不能先确认再异步另建 Run。
 */
@Service
@RequiredArgsConstructor
public class MybatisChildRunIntentStore implements ChildRunIntentStore {
    private final ChildRunIntentMapper mapper;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ChildRunReservation reserveInlineIntent(ChildRunInlineRequest request, int maxActiveChildren) {
        validateInline(request, maxActiveChildren);
        ChildRunParentSnapshot parent = requireParent(request.parentRunId());
        if (mapper.isParentDeletionStarted(request.parentRunId())) {
            throw new IllegalStateException("父 Run 正在删除，不能受理新的子 Run");
        }
        ChildRunIntentRow existing = mapper.findByChildRunId(request.childRunId());
        if (existing != null) {
            requireSameInlineRequest(existing, request);
            return reservation(existing, ChildRunReservation.Outcome.REPLAYED);
        }
        if (parentStopped(parent)
                || !"DUAL_POOL_V2".equals(parent.getSchedulerVersion())
                || !Objects.equals(parent.getPlanGeneration(), request.planGeneration())
                || !Objects.equals(parent.getRunControlVersion(), request.parentControlVersion())) {
            throw new IllegalStateException("父 Run 版本或状态与子 Run 创建请求不一致");
        }
        mapper.ensureTreeCapacity(request.rootRunId());
        if (mapper.reserveTreeCapacity(request.rootRunId(), maxActiveChildren) != 1) {
            mapper.ensureTreeCapacity(request.rootRunId());
            if (mapper.reserveTreeCapacity(request.rootRunId(), maxActiveChildren) != 1) {
                return ChildRunReservation.limitExceeded();
            }
        }
        Long intentId = mapper.insertInlineIntent(request);
        if (intentId == null) {
            // 并发的同一次父工具调用已经插入；归还本次多占的容量并读回原行。
            mapper.releaseTreeCapacity(request.rootRunId());
            mapper.pruneEmptyTreeCapacity(request.rootRunId());
            ChildRunIntentRow replay = mapper.findByChildRunId(request.childRunId());
            if (replay == null) {
                // 子运行标识的派生方式变了、或两次创建算出的编号不同但幂等键相同，
                // 冲突的是幂等索引而不是子运行编号；按幂等键读回第一次创建的账本。
                replay = mapper.findInlineByCallKey(request);
            }
            if (replay == null) {
                throw new IllegalStateException("子 Run 创建请求冲突但读不回原行: " + request.childRunId());
            }
            requireSameInlineRequest(replay, request);
            return reservation(replay, ChildRunReservation.Outcome.REPLAYED);
        }
        return new ChildRunReservation(ChildRunReservation.Outcome.CREATED, intentId,
                request.childRunId(), "child-run:" + request.childRunId(), null);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean cancelUnacceptedIfParentChanged(long intentId) {
        ChildRunIntentRow row = mapper.lockInlineIntent(intentId);
        if (row == null || !"PENDING".equals(row.getState())) {
            return false;
        }
        ChildRunParentSnapshot parent = requireParent(row.getParentRunId());
        if (!parentStopped(parent)
                && Objects.equals(parent.getRunControlVersion(), row.getParentControlVersion())
                && Objects.equals(parent.getPlanGeneration(), row.getPlanGeneration())) {
            return false;
        }
        if (mapper.cancelUnaccepted(intentId) != 1
                || mapper.releaseTreeCapacity(row.getRootRunId()) != 1) {
            throw new IllegalStateException("取消未受理子执行时未能完整归还预留");
        }
        mapper.pruneEmptyTreeCapacity(row.getRootRunId());
        return true;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean requestCancellation(String childRunId) {
        ChildRunIntentRow candidate = mapper.findByChildRunId(childRunId);
        if (candidate == null) {
            return false;
        }
        ChildRunParentSnapshot parent = requireParent(candidate.getParentRunId());
        ChildRunIntentRow row = lockIntentRow(candidate.getId());
        if (row == null || !"ACCEPTED".equals(row.getState())
                || (!parentStopped(parent)
                    && Objects.equals(parent.getRunControlVersion(), row.getParentControlVersion()))) {
            return false;
        }
        return mapper.requestCancellation(row.getId()) == 1;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markChildTerminal(String childRunId) {
        ChildRunIntentRow row = lockChild(childRunId);
        if (row == null || mapper.markChildTerminal(row.getId()) != 1) {
            return false;
        }
        releaseIfReady(row.getId(), row.getRootRunId());
        return true;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markPhysicalStopped(String childRunId) {
        ChildRunIntentRow row = lockChild(childRunId);
        if (row == null || mapper.markPhysicalStopped(row.getId()) != 1) {
            return false;
        }
        releaseIfReady(row.getId(), row.getRootRunId());
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> rootRunIdOf(String runId) {
        required(runId, "Run 编号");
        return Optional.ofNullable(mapper.rootRunIdOf(runId));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean hasUnsettledDescendants(String rootRunId) {
        required(rootRunId, "根 Run 编号");
        Boolean result = mapper.hasUnsettledDescendants(rootRunId);
        if (result == null) {
            throw new IllegalStateException("根调用树未结清状态查询没有返回结果");
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> listReservedRootRunIds(String afterRootRunId, int limit) {
        requirePageSize(limit);
        return List.copyOf(mapper.listReservedRootRunIds(afterRootRunId, limit));
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> listReservedRootRunIdsForDeployment(String afterRootRunId, int limit,
            String deploymentId, String laneTag) {
        requirePageSize(limit);
        required(deploymentId, "部署编号");
        return List.copyOf(mapper.listReservedRootRunIdsForDeployment(afterRootRunId, limit,
                deploymentId, laneTag));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ChildRunIntentView> listAcceptedChildrenNeedingLaunch(long afterIntentId, int limit) {
        requirePage(afterIntentId, limit);
        return mapper.listAcceptedChildrenNeedingLaunch(afterIntentId, limit).stream()
                .map(MybatisChildRunIntentStore::toView).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ChildRunIntentView> listAcceptedChildrenNeedingLaunchForDeployment(long afterIntentId,
            int limit, String deploymentId, String laneTag) {
        requirePage(afterIntentId, limit);
        required(deploymentId, "部署编号");
        return mapper.listAcceptedChildrenNeedingLaunchForDeployment(afterIntentId, limit,
                deploymentId, laneTag).stream().map(MybatisChildRunIntentStore::toView).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ChildRunIntentView> listUnsettledByParent(String parentRunId, long afterIntentId, int limit) {
        required(parentRunId, "父 Run 编号");
        requirePage(afterIntentId, limit);
        return mapper.listUnsettledByParent(parentRunId, afterIntentId, limit).stream()
                .map(MybatisChildRunIntentStore::toView).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ChildRunIntentView> listUnsettledByRoot(String rootRunId, long afterIntentId, int limit) {
        required(rootRunId, "根 Run 编号");
        requirePage(afterIntentId, limit);
        return mapper.listUnsettledByRoot(rootRunId, afterIntentId, limit).stream()
                .map(MybatisChildRunIntentStore::toView).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ChildRunIntentView> findByChildRunId(String childRunId) {
        required(childRunId, "子 Run 编号");
        return Optional.ofNullable(mapper.findByChildRunId(childRunId))
                .map(MybatisChildRunIntentStore::toView);
    }

    private ChildRunIntentRow lockChild(String childRunId) {
        required(childRunId, "子 Run 编号");
        ChildRunIntentRow candidate = mapper.findByChildRunId(childRunId);
        return candidate == null ? null : lockIntentRow(candidate.getId());
    }

    /** 内联账本没有投递行，只锁意图行本身。 */
    private ChildRunIntentRow lockIntentRow(long intentId) {
        return mapper.lockInlineIntent(intentId);
    }

    private void releaseIfReady(long intentId, String rootRunId) {
        if (mapper.releaseIntentCapacity(intentId) == 1 && mapper.releaseTreeCapacity(rootRunId) != 1) {
            throw new IllegalStateException("子执行已结清但根树容量计数无法归还");
        }
        mapper.pruneEmptyTreeCapacity(rootRunId);
    }

    private ChildRunParentSnapshot requireParent(String parentRunId) {
        ChildRunParentSnapshot parent = mapper.lockParentRun(parentRunId);
        if (parent == null) {
            throw new IllegalStateException("父 Run 不存在或不可锁定");
        }
        return parent;
    }

    private static boolean parentStopped(ChildRunParentSnapshot parent) {
        if (parent.getStatus() == null) {
            return true;
        }
        return switch (parent.getStatus()) {
            case "CANCELING", "CANCELED", "COMPLETED", "PARTIAL", "FAILED", "EXPIRED" -> true;
            default -> false;
        };
    }

    /**
     * 重放时必须确认「同一次创建」的语义没有变：只比编号不够，
     * 同一编号对应了不同目标或不同冻结配置时要报错，而不是把第一次的结果交给第二次。
     */
    private static void requireSameInlineRequest(ChildRunIntentRow row, ChildRunInlineRequest request) {
        boolean same = Objects.equals(row.getRootRunId(), request.rootRunId())
                && Objects.equals(row.getParentRunId(), request.parentRunId())
                && Objects.equals(row.getParentNodeId(), request.parentNodeId())
                && Objects.equals(row.getPlanGeneration(), request.planGeneration())
                && Objects.equals(row.getNodeAttempt(), request.nodeAttempt())
                && Objects.equals(row.getToolCallId(), request.toolCallId())
                && Objects.equals(row.getGoal(), request.goal())
                && Objects.equals(row.getContext(), request.context())
                && Objects.equals(row.getChildModelName(), request.childModelName())
                && Objects.equals(row.getChildEndpointName(), request.childEndpointName())
                && Objects.equals(row.getChildMaxSteps(), request.childMaxSteps())
                && Objects.equals(row.getParentConfigSnapshotDigest(), request.parentConfigSnapshotDigest())
                && Objects.equals(row.getParentControlVersion(), request.parentControlVersion());
        if (!same) {
            throw new IllegalStateException("同一父工具调用对应了不同的子执行创建内容");
        }
    }

    private static ChildRunReservation reservation(ChildRunIntentRow row, ChildRunReservation.Outcome outcome) {
        return new ChildRunReservation(outcome, row.getId(), row.getChildRunId(),
                row.getOperationId(), row.getOutboxId());
    }

    private static ChildRunIntentView toView(ChildRunIntentRow row) {
        return new ChildRunIntentView(row.getId(), row.getRootRunId(), row.getParentRunId(),
                row.getChildRunId(), row.getOperationId(), row.getParentWaitGroupId(),
                row.getParentMemberIdentity(), row.getToolCallId(), row.getPlanGeneration(),
                row.getNodeAttempt(), row.getParentControlVersion(), row.getState(),
                row.getChildRunStatus(), row.getParentMemberState(), row.getAcceptedAt(), row.getChildTerminalAt(),
                row.getPhysicalStoppedAt(), row.getCapacityReleasedAt());
    }

    private static void requirePage(long afterIntentId, int limit) {
        if (afterIntentId < 0) {
            throw new IllegalArgumentException("意图扫描起点不能为负数");
        }
        requirePageSize(limit);
    }

    private static void requirePageSize(int limit) {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("扫描批量必须在 1 到 1000 之间");
        }
    }

    private static void validateInline(ChildRunInlineRequest request, int maxActiveChildren) {
        if (request == null || request.planGeneration() < 0 || request.nodeAttempt() < 0
                || request.segmentSequence() < 0 || request.modelTurn() < 0 || request.memberSeq() < 0
                || request.parentControlVersion() < 0 || maxActiveChildren < 1) {
            throw new IllegalArgumentException("子 Run 内联创建请求缺少有效身份或容量上限");
        }
        required(request.rootRunId(), "根 Run 编号");
        required(request.parentRunId(), "父 Run 编号");
        required(request.childRunId(), "子 Run 编号");
        required(request.parentNodeId(), "父节点编号");
        required(request.toolCallId(), "工具调用编号");
        required(request.goal(), "子 Run 目标");
        required(request.parentConfigSnapshotDigest(), "父配置快照摘要");
        if (request.context() == null) {
            throw new IllegalArgumentException("子 Run 上下文不能为 null");
        }
        if (request.childMaxSteps() < 1 || request.childMaxSteps() > 12) {
            throw new IllegalArgumentException("子 Run 的冻结步骤上限必须在 1 到 12 之间");
        }
    }

    private static void required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }

}

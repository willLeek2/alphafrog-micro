package world.willfrog.agentlangchain.workspace;

import java.time.OffsetDateTime;
import java.util.List;

/** 沙箱网关的工作区到期查询和条件删除边界；所有方法只经网关访问沙箱。
 * 每次调用都沿用调用线程的可信泳道标签；候选查询只返回该泳道的记录。
 */
public interface PythonWorkspaceRetentionPort {

    /** 按工作区编号分页，不按创建它的 Agent 部署代际或旧到期时刻过滤。 */
    List<Workspace> listCandidates(String afterWorkspaceId, int limit);

    /** 按 Run 编号只读查盘及删除审计；查不到不能新建工作区。 */
    Lookup findByRun(String runId);

    /** Agent 已按本轮 Nacos 保留期核对到期；沙箱在状态锁中比较活动时间并核对容器。 */
    DeleteResult deleteIfUnchanged(Workspace workspace);

    /**
     * 分页列出 {@code expires_at} 已过期的归档版本。
     * 协调器应对每条：校验对象键前缀 {@code alphafrog-sandbox-v1/}，由编排器签发 DELETE，
     * 再调用沙箱 prune（先删对象再删行）；失败保留行下次重试。
     * 下一页必须使用返回的 {@code nextPageToken}，不能把已删行的 versionId 当作游标。
     * 沙箱 HTTP：{@code POST /workspaces/versions/expired}。
     */
    ExpiredArchivePage listExpiredArchives(String pageToken, int pageSize);

    record Workspace(String runId, String workspaceId, String workspaceGeneration,
                     OffsetDateTime lastActiveAt) { }

    record ArchiveVersion(String versionId, String workspaceId, String logicalWorkspaceId,
                          String objectKey) { }

    record ExpiredArchivePage(List<ArchiveVersion> versions, String nextPageToken) { }

    enum LookupState { FOUND, DELETED, NOT_FOUND }

    record Lookup(LookupState state, Workspace workspace) { }

    enum DeleteResult { DELETED, ACTIVITY_CHANGED, RETRYABLE_FAILURE }
}

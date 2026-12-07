package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.childrun.ChildRunIntentRow;
import world.willfrog.agent.platform.childrun.ChildRunParentSnapshot;
import world.willfrog.agent.platform.childrun.ChildRunInlineRequest;

import java.util.List;

/** 子 Run 创建意图、投递记录和根调用树名额的 PostgreSQL 操作。 */
@Mapper
public interface ChildRunIntentMapper {
    ChildRunParentSnapshot lockParentRun(@Param("runId") String runId);

    /** 父 Run 行锁取得之后检查删除标记，避免与整树删除交错。 */
    boolean isParentDeletionStarted(@Param("runId") String runId);

    ChildRunIntentRow findByChildRunId(@Param("childRunId") String childRunId);

    /** 内联路径按「父运行、计划代际、节点、节点尝试、工具调用编号」读回同一次创建。 */
    ChildRunIntentRow findInlineByCallKey(@Param("request") ChildRunInlineRequest request);

    /** 第五步内联账本没有投递行，只锁意图行本身。 */
    ChildRunIntentRow lockInlineIntent(@Param("intentId") long intentId);

    int ensureTreeCapacity(@Param("rootRunId") String rootRunId);

    int reserveTreeCapacity(@Param("rootRunId") String rootRunId, @Param("limit") int limit);

    int releaseTreeCapacity(@Param("rootRunId") String rootRunId);

    int pruneEmptyTreeCapacity(@Param("rootRunId") String rootRunId);

    Long insertInlineIntent(@Param("request") ChildRunInlineRequest request);

    int cancelUnaccepted(@Param("intentId") long intentId);

    int requestCancellation(@Param("intentId") long intentId);

    int markChildTerminal(@Param("intentId") long intentId);

    int markPhysicalStopped(@Param("intentId") long intentId);

    int releaseIntentCapacity(@Param("intentId") long intentId);

    String rootRunIdOf(@Param("runId") String runId);

    Boolean hasUnsettledDescendants(@Param("rootRunId") String rootRunId);

    List<String> listReservedRootRunIds(@Param("afterRootRunId") String afterRootRunId,
                                        @Param("limit") int limit);

    List<String> listReservedRootRunIdsForDeployment(@Param("afterRootRunId") String afterRootRunId,
                                        @Param("limit") int limit, @Param("deploymentId") String deploymentId,
                                        @Param("laneTag") String laneTag);

    List<ChildRunIntentRow> listAcceptedChildrenNeedingLaunch(@Param("afterIntentId") long afterIntentId,
                                                              @Param("limit") int limit);

    List<ChildRunIntentRow> listAcceptedChildrenNeedingLaunchForDeployment(
            @Param("afterIntentId") long afterIntentId, @Param("limit") int limit,
            @Param("deploymentId") String deploymentId, @Param("laneTag") String laneTag);

    List<ChildRunIntentRow> listUnsettledByParent(@Param("parentRunId") String parentRunId,
                                                   @Param("afterIntentId") long afterIntentId,
                                                   @Param("limit") int limit);

    List<ChildRunIntentRow> listUnsettledByRoot(@Param("rootRunId") String rootRunId,
                                                 @Param("afterIntentId") long afterIntentId,
                                                 @Param("limit") int limit);

}

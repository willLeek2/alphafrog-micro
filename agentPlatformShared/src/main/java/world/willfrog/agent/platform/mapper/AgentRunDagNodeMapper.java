package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.dag.*;

import java.util.List;

/**
 * DAG 并行计划节点子表 Mapper — D08 CAS 窄契约的全部 SQL 入口。
 * 所有 UPDATE 都使用 CAS 条件，返回 0 表示调用者失去所有权。
 */
@Mapper
public interface AgentRunDagNodeMapper {

    /** 服务重启整图重跑前清空旧 generation/frontier 展示状态。 */
    int clearFrontierForWorkflowRestart(@Param("runId") String runId);

    /** 服务重启整图重跑不复用旧节点行。 */
    int deleteByRunId(@Param("runId") String runId);

    // ===== Stage 1: 计划写入 =====

    /** 1a: CAS 写入 dag_frontier_json，同时推进 status=EXECUTING */
    int casWriteFrontier(@Param("runId") String runId,
                         @Param("frontierJson") String frontierJson,
                         @Param("oldGeneration") int oldGeneration);

    /** 1b: 批量插入子节点，返回实际插入的 node_id 数组 */
    List<String> batchInsertChildren(@Param("runId") String runId,
                                     @Param("newGeneration") int newGeneration,
                                     @Param("allNodeIdsJson") String allNodeIdsJson);

    // ===== Stage 2: per-node PREPARING =====

    /** 2a: DRAFT → PREPARING CAS，五要素身份验证 */
    int casDraftToPreparing(@Param("runId") String runId,
                            @Param("generation") int generation,
                            @Param("nodeId") String nodeId,
                            @Param("anchorJson") String anchorJson,
                            @Param("expectedNodeVersion") long expectedNodeVersion,
                            @Param("operationId") String operationId,
                            @Param("toolCallId") String toolCallId,
                            @Param("attempt") int attempt,
                            @Param("requestDigest") String requestDigest);

    /** 2b: frontier nodeStates 写入 SUSPENDING + frontierVersion+1 */
    int updateFrontierNodeSuspending(@Param("runId") String runId,
                                      @Param("generation") int generation,
                                      @Param("nodeId") String nodeId,
                                      @Param("expectedFrontierVersion") long expectedFrontierVersion);

    /** 2c: 诊断查询 — 2a 返回 0 时读取当前 anchor 判断重试策略 */
    String selectAnchorForDiagnostic(@Param("runId") String runId,
                                     @Param("generation") int generation,
                                     @Param("nodeId") String nodeId);

    /** 2d: 显式失败回退 — child 回到 DRAFT + frontier nodeStates 回到 PENDING */
    int revertPreparingToDraft(@Param("runId") String runId,
                                @Param("generation") int generation,
                                @Param("nodeId") String nodeId,
                                @Param("expectedNodeVersion") long expectedNodeVersion,
                                @Param("operationId") String operationId,
                                @Param("toolCallId") String toolCallId,
                                @Param("attempt") int attempt,
                                @Param("requestDigest") String requestDigest,
                                @Param("expectedFrontierVersion") long expectedFrontierVersion);

    // ===== Stage 3: 聚合 =====

    /** 3a: COMPLETED 聚合 — frontier 消费 FINALIZED child 的 resultJson */
    int aggregateCompleted(@Param("runId") String runId,
                           @Param("generation") int generation,
                           @Param("nodeId") String nodeId,
                           @Param("expectedFrontierVersion") long expectedFrontierVersion,
                           @Param("operationId") String operationId,
                           @Param("toolCallId") String toolCallId,
                           @Param("attempt") int attempt,
                           @Param("requestDigest") String requestDigest);

    /** 3b: FAILED 聚合 — frontier 消费 FINALIZED child 的 terminalError */
    int aggregateFailed(@Param("runId") String runId,
                         @Param("generation") int generation,
                         @Param("nodeId") String nodeId,
                         @Param("expectedFrontierVersion") long expectedFrontierVersion,
                         @Param("operationId") String operationId,
                         @Param("toolCallId") String toolCallId,
                         @Param("attempt") int attempt,
                         @Param("requestDigest") String requestDigest);

    // ===== Stage 4: 普通节点终态（ordinary node） =====

    int stage4CompleteFrontier(@Param("runId") String runId,
                               @Param("generation") int generation,
                               @Param("nodeId") String nodeId,
                               @Param("expectedFrontierVersion") long expectedFrontierVersion,
                               @Param("sharedContextPatch") String sharedContextPatch,
                               @Param("outputJson") String outputJson,
                               @Param("resumeToken") String resumeToken,
                               @Param("ownerId") String ownerId,
                               @Param("expectedResumeLeaseVersion") long expectedResumeLeaseVersion);

    int stage4CompleteChild(@Param("runId") String runId,
                            @Param("generation") int generation,
                            @Param("nodeId") String nodeId);

    int stage4FailedFrontier(@Param("runId") String runId,
                             @Param("generation") int generation,
                             @Param("nodeId") String nodeId,
                             @Param("expectedFrontierVersion") long expectedFrontierVersion,
                             @Param("sharedContextPatch") String sharedContextPatch,
                             @Param("errorJson") String errorJson,
                             @Param("resumeToken") String resumeToken,
                             @Param("ownerId") String ownerId,
                             @Param("expectedResumeLeaseVersion") long expectedResumeLeaseVersion);

    int stage4FailedChild(@Param("runId") String runId,
                           @Param("generation") int generation,
                           @Param("nodeId") String nodeId,
                           @Param("errorJson") String errorJson);

    int stage4SkippedFrontier(@Param("runId") String runId,
                               @Param("generation") int generation,
                               @Param("nodeId") String nodeId,
                               @Param("expectedFrontierVersion") long expectedFrontierVersion,
                               @Param("sharedContextPatch") String sharedContextPatch,
                               @Param("errorJson") String errorJson,
                               @Param("resumeToken") String resumeToken,
                               @Param("ownerId") String ownerId,
                               @Param("expectedResumeLeaseVersion") long expectedResumeLeaseVersion);

    int stage4SkippedChild(@Param("runId") String runId,
                            @Param("generation") int generation,
                            @Param("nodeId") String nodeId,
                            @Param("errorJson") String errorJson);

    // ===== Stage 5: 单节点处理 =====

    /** B2: PREPARING → CREATED，写入 taskId */
    int writeB2Created(@Param("runId") String runId,
                       @Param("generation") int generation,
                       @Param("nodeId") String nodeId,
                       @Param("expectedNodeVersion") long expectedNodeVersion,
                       @Param("operationId") String operationId,
                       @Param("toolCallId") String toolCallId,
                       @Param("attempt") int attempt,
                       @Param("requestDigest") String requestDigest,
                       @Param("taskId") String taskId);

    /** 5b: → TERMINAL，写入 outcome + terminalError */
    int write5bTerminal(@Param("runId") String runId,
                         @Param("generation") int generation,
                         @Param("nodeId") String nodeId,
                         @Param("expectedNodeVersion") long expectedNodeVersion,
                         @Param("operationId") String operationId,
                         @Param("toolCallId") String toolCallId,
                         @Param("attempt") int attempt,
                         @Param("requestDigest") String requestDigest,
                         @Param("outcome") String outcome,
                         @Param("terminalErrorJson") String terminalErrorJson);

    /** 5c: TERMINAL+COMPLETED → RESULT_VALIDATED */
    int write5cResultValidated(@Param("runId") String runId,
                                @Param("generation") int generation,
                                @Param("nodeId") String nodeId,
                                @Param("expectedNodeVersion") long expectedNodeVersion,
                                @Param("operationId") String operationId,
                                @Param("toolCallId") String toolCallId,
                                @Param("attempt") int attempt,
                                @Param("requestDigest") String requestDigest,
                                @Param("resultJson") String resultJson);

    /** 5d: → USAGE_RECORDED，包含 RESULT_LOST 分支 */
    int write5dUsageRecorded(@Param("runId") String runId,
                              @Param("generation") int generation,
                              @Param("nodeId") String nodeId,
                              @Param("expectedNodeVersion") long expectedNodeVersion,
                              @Param("operationId") String operationId,
                              @Param("toolCallId") String toolCallId,
                              @Param("attempt") int attempt,
                              @Param("requestDigest") String requestDigest,
                              @Param("usageRecordId") long usageRecordId,
                              @Param("payloadSha256") String payloadSha256);

    /** 5f: USAGE_RECORDED → RELEASED */
    int write5fReleased(@Param("runId") String runId,
                         @Param("generation") int generation,
                         @Param("nodeId") String nodeId,
                         @Param("expectedNodeVersion") long expectedNodeVersion,
                         @Param("operationId") String operationId,
                         @Param("toolCallId") String toolCallId,
                         @Param("attempt") int attempt,
                         @Param("requestDigest") String requestDigest);

    /** 5g: RELEASED → FINALIZED */
    int write5gFinalized(@Param("runId") String runId,
                          @Param("generation") int generation,
                          @Param("nodeId") String nodeId,
                          @Param("expectedNodeVersion") long expectedNodeVersion,
                          @Param("operationId") String operationId,
                          @Param("toolCallId") String toolCallId,
                          @Param("attempt") int attempt,
                          @Param("requestDigest") String requestDigest);

    /** 5h: 聚合 — 正常 COMPLETED */
    int aggregate5hCompleted(@Param("runId") String runId,
                              @Param("generation") int generation,
                              @Param("nodeId") String nodeId,
                              @Param("expectedFrontierVersion") long expectedFrontierVersion,
                              @Param("operationId") String operationId,
                              @Param("toolCallId") String toolCallId,
                              @Param("attempt") int attempt,
                              @Param("requestDigest") String requestDigest);

    /** 5h: 聚合 — 正常 FAILED */
    int aggregate5hFailed(@Param("runId") String runId,
                           @Param("generation") int generation,
                           @Param("nodeId") String nodeId,
                           @Param("expectedFrontierVersion") long expectedFrontierVersion,
                           @Param("operationId") String operationId,
                           @Param("toolCallId") String toolCallId,
                           @Param("attempt") int attempt,
                           @Param("requestDigest") String requestDigest);

    /** 5h: 聚合 — Cancel COMPLETED (phase=CANCELLING) */
    int aggregate5hCancelCompleted(@Param("runId") String runId,
                                    @Param("generation") int generation,
                                    @Param("nodeId") String nodeId,
                                    @Param("expectedFrontierVersion") long expectedFrontierVersion,
                                    @Param("operationId") String operationId,
                                    @Param("toolCallId") String toolCallId,
                                    @Param("attempt") int attempt,
                                    @Param("requestDigest") String requestDigest);

    /** 5h: 聚合 — Cancel FAILED (phase=CANCELLING) */
    int aggregate5hCancelFailed(@Param("runId") String runId,
                                 @Param("generation") int generation,
                                 @Param("nodeId") String nodeId,
                                 @Param("expectedFrontierVersion") long expectedFrontierVersion,
                                 @Param("operationId") String operationId,
                                 @Param("toolCallId") String toolCallId,
                                 @Param("attempt") int attempt,
                                 @Param("requestDigest") String requestDigest);

    /** 5h: 聚合 — Cancel CANCELED (phase=CANCELLING, tombstone child，校验四元身份与 writeChildFinalizedTombstone 一致) */
    int aggregate5hCancelCanceled(@Param("runId") String runId,
                                   @Param("generation") int generation,
                                   @Param("nodeId") String nodeId,
                                   @Param("expectedFrontierVersion") long expectedFrontierVersion,
                                   @Param("operationId") String operationId,
                                   @Param("toolCallId") String toolCallId,
                                   @Param("attempt") int attempt,
                                   @Param("requestDigest") String requestDigest);

    // ===== Usage 沉底 =====

    int insertUsageRecord(@Param("operationId") String operationId,
                           @Param("payload") String payload,
                           @Param("payloadSha256") String payloadSha256);
}

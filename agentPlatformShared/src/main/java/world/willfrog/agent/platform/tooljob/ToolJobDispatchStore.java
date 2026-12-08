package world.willfrog.agent.platform.tooljob;

import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;

/**
 * 长工具派发事实的语义接口，属于编排调度存储包。
 *
 * <p>本次改造之后异步工具的事实只存在任务表 {@code alphafrog_agent_async_tool_task} 上，
 * 不再有运行级锚点。工具层与结果接收层通过本接口读写这些事实，不自己拼 SQL，也不直接
 * 依赖运行表的内部结构。</p>
 *
 * <p>方法返回值表示数据库条件更新是否真正命中，不表示「调用没有抛异常」。调用方必须把
 * false 当成没有取得资格或事实已变化。</p>
 */
public interface ToolJobDispatchStore {

    /**
     * 当前 Run 是否必须在调用沙箱之前失败关闭。
     *
     * <p>双池运行的异步工具只在节点执行上下文完整时开放：缺少工作项身份、领取者或版本时，
     * 外部任务一旦创建就没有可恢复的所有者。调度器版本读不出来的运行同样失败关闭。</p>
     */
    boolean isInvocationBlocked(String runId);

    /**
     * executeQuery 成员的首次派发准备：用户级会话准入与成员完整请求必须在同一事务里提交。
     *
     * @return true 表示成员证明已提交；false 表示成员已不是待派发状态或身份对不上
     * @throws world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException
     *         已确认本会话已有另一条查询在途，调用方可以安全地不创建外部任务
     */
    boolean prepareExecuteQueryMember(String runId, long groupId, String memberIdentity,
                                      String toolName, WaitMemberDispatchProof proof);

    /**
     * 原样重放之前重新取得会话准入，并续占原查询成员。
     *
     * <p>只刷新任务行的活跃时刻；不写运行表，也不改变成员证明上的任何身份。</p>
     */
    boolean renewExecuteQueryReplayClaim(String runId, long groupId, String memberIdentity,
                                         String toolName, String operationId, String requestFingerprint,
                                         String createRequestJson, long planGeneration,
                                         long runControlVersion);
}

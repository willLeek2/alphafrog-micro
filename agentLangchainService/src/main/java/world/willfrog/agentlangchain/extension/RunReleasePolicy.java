package world.willfrog.agentlangchain.extension;

import java.util.List;

/**
 * 一条 Run 的结果放行策略会话，是 {@link ReleasePolicyExtension#forRun} 给出的不透明句柄。
 *
 * <p>它覆盖三处需要判断的地方：派发之前的整批核对（{@link #beginBatch}）、结果接收方每一轮对
 * 一条成员的处置（{@link #decideMember}）、以及规则命中与动作结果的登记。会话里保存的进程内状态
 * （压住计时、已经记过的命中）按 Run 走，进程重启会从零重新计时；持久事实全部在库里。</p>
 *
 * <p>普通 Run 没有会话：扩展返回空，调用方按原来的方式立刻收尾。</p>
 */
public interface RunReleasePolicy {

    /**
     * 为一个模型回合里的这一批工具调用建立批次，做派发前的核对。
     *
     * @param members 这一批成员的派发前现状
     * @return 批次；核对不通过时 {@link ReleaseBatch#rejectionReason()} 非空
     * @throws ReleasePolicyUnavailableException 策略这一侧读不出来或者写法有歧义
     */
    ReleaseBatch beginBatch(List<ReleaseMemberFacts> members);

    /**
     * 结果接收方这一轮对一条成员的处置。
     *
     * <p>需要同组成员的现状来判断「等的兄弟成员是不是都落终态了」。被压住时由实现把成员的下次
     * 查询时间推后；推后成功才把动作记进库里，成员已经不是执行中时那次不算压住。</p>
     *
     * @param member       这一条成员
     * @param groupMembers 同一个等待组里全部成员的现状
     * @return 这一轮的处置结论
     * @throws ReleasePolicyUnavailableException 策略这一侧读不出来或者写法有歧义
     */
    ReleaseDecision decideMember(ReleaseMemberFacts member, List<ReleaseMemberFacts> groupMembers);

    /** 一条被点名按失败收尾的成员终态真的落库之后，登记这条动作生效。 */
    void recordDesignatedFailureApplied(ReleaseMemberFacts member, List<ReleaseMemberFacts> groupMembers);

    /** 一个放行点是否已经被控制面标成已放行。 */
    boolean releasePointOpened(String releaseKey);

    /** 忘记一条成员的压住计时：成员被隔离、不会再进入放行判断时调用。 */
    void forgetMember(long groupId, String memberIdentity);

    /** 这个会话当前压住了几条成员。 */
    int heldCount();
}

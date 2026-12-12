package world.willfrog.agentlangchain.extension;

/**
 * 一个模型回合里同一批工具调用在放行策略眼里的上下文。
 *
 * <p>批次在派发之前建立：先核对这一批里点名的成员做不做得到（例如点名压住一个当场就出结果的工具
 * 没有可等的对象），核对不通过时 {@link #rejectionReason()} 给出原因，一个外部作业都还没建出来，
 * 预置数据写错了当场停住。等待组落库之后调用 {@link #attachGroup(long)} 把命中登记到组上；此后这一批
 * 成员当场得到结果时，用 {@link #immediateOutcome(ReleaseMemberFacts)} 取要不要改写成败。</p>
 *
 * <p>批次只在这一段执行线程里使用，不跨进程，也不作为持久真相源。</p>
 */
public interface ReleaseBatch {

    /** 派发前核对不通过时的原因；空表示这一批可以派发。 */
    String rejectionReason();

    /** 等待组已经建出来：把这一批里每条规则打中了谁登记到组上。 */
    void attachGroup(long groupId);

    /** 一条成员当场得到结果时，策略要不要改写它的成败。 */
    ImmediateOutcome immediateOutcome(ReleaseMemberFacts member);

    /** 成员终态真的落库之后，把「点名的动作有没有落到它身上」登记下来。 */
    void recordImmediateApplied(ReleaseMemberFacts member, ImmediateOutcome outcome);
}

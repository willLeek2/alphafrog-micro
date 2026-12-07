package world.willfrog.agentlangchain.extension;

/**
 * 一条等待组成员在扩展眼里的样子：组一级的身份、成员一级的身份、派发与结果两处都会用到的现状。
 *
 * <p>这是生产源码里的中立记录，不含任何验收类。派发还没有建组时 {@code groupId} 为 0、
 * {@code memberIdentity} 为 null、成员状态是待派发；结果接收方拿到的记录里这些字段都齐全。</p>
 *
 * @param groupId             等待组编号；建组之前为 0
 * @param memberIdentity      等待成员的稳定身份；建组之前为 null
 * @param planGeneration      计划代际
 * @param nodeId              节点编号
 * @param nodeAttempt         节点尝试次数
 * @param segmentSequence     分段序号
 * @param modelTurn           这一段里的第几次模型回合
 * @param memberSeq           组内序号
 * @param toolCallId          模型给的工具调用编号；模型没给就是 null
 * @param externalOperationId 外部作业身份；还没派发就是 null
 * @param toolName            工具名
 * @param argumentText        工具参数正文；结果接收方没有这份正文，为 null
 * @param stateName           成员状态名（{@code WaitMemberState} 的名字）
 * @param terminal            这条成员是不是已经落了终态
 * @param waitsInBackground   这条成员会不会转后台等待（当场出结果的工具为 false）
 */
public record ReleaseMemberFacts(long groupId,
                                 String memberIdentity,
                                 int planGeneration,
                                 String nodeId,
                                 int nodeAttempt,
                                 int segmentSequence,
                                 int modelTurn,
                                 int memberSeq,
                                 String toolCallId,
                                 String externalOperationId,
                                 String toolName,
                                 String argumentText,
                                 String stateName,
                                 boolean terminal,
                                 boolean waitsInBackground) {
}

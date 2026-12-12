package world.willfrog.agent.platform.childrun;

/**
 * 父工具成员的七字段身份：节点分段身份加模型回合，再加组内序号与工具调用编号。
 *
 * <p>生产源码里的中立类型，只描述「哪一次工具调用」，不含任何验收类。父请求为某个子 Run 绑定
 * 结果控制行时按这份身份精确匹配；普通请求没有绑定，这个类型只作为创建子运行的参数形状存在。</p>
 *
 * @param planGeneration  计划代际
 * @param nodeId          节点编号
 * @param nodeAttempt     节点尝试次数
 * @param segmentSequence 分段序号
 * @param modelTurn       这一段里的第几次模型回合
 * @param memberSeq       组内序号
 * @param toolCallId      工具调用编号
 */
public record ChildRunMemberIdentity(int planGeneration,
                                     String nodeId,
                                     int nodeAttempt,
                                     int segmentSequence,
                                     int modelTurn,
                                     int memberSeq,
                                     String toolCallId) {

    public ChildRunMemberIdentity {
        if (planGeneration < 0 || nodeAttempt < 0 || segmentSequence < 0 || modelTurn < 0
                || memberSeq < 0 || nodeId == null || nodeId.isBlank()
                || toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("子 Run 控制目标的父工具成员身份不完整");
        }
    }
}

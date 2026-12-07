package world.willfrog.agent.platform.childrun;

/** 子运行内联改造：创建调用当场开一个短事务直接创建一个子 Run 所需的稳定身份与账本字段。 */
public record ChildRunInlineRequest(
        String rootRunId,
        String parentRunId,
        String childRunId,
        String parentNodeId,
        String toolCallId,
        int planGeneration,
        int nodeAttempt,
        int segmentSequence,
        int modelTurn,
        int memberSeq,
        long parentControlVersion,
        String goal,
        String context,
        String childModelName,
        String childEndpointName,
        int childMaxSteps,
        String parentConfigSnapshotDigest) {
}

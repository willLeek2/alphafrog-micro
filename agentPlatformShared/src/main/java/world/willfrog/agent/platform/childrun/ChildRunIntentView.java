package world.willfrog.agent.platform.childrun;

import java.time.OffsetDateTime;

/**
 * 持久父子关系的只读视图；子 Run 状态为空表示受理记录与 Run 主记录不一致。
 *
 * <p>父等待组编号与父成员身份必须同时为空或同时有值：子运行内联改造内联路径的行两者都为空，
 * 旧投递路径的行两者都有值。读取时不能把父等待组编号按原始类型 long 拆箱，
 * 否则内联行一进列表查询就抛空指针，巡检、补投与取消通知整条链路停摆。</p>
 */
public record ChildRunIntentView(
        long intentId, String rootRunId, String parentRunId, String childRunId,
        String operationId, Long parentWaitGroupId, String parentMemberIdentity,
        String toolCallId, int planGeneration, int nodeAttempt, long parentControlVersion,
        String intentState, String childRunStatus, String parentMemberState, OffsetDateTime acceptedAt,
        OffsetDateTime childTerminalAt, OffsetDateTime physicalStoppedAt,
        OffsetDateTime capacityReleasedAt) {
}

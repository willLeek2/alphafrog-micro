package world.willfrog.agent.platform.orchestration;

import lombok.Data;

/** 取消事务开始时锁住并读到的运行事实。 */
@Data
public class CancelableRun {
    private String runId;
    private String userId;
    private String status;
    private String schedulerVersion;
    private Long runControlVersion;
}

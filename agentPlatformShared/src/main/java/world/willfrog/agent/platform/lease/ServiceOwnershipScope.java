package world.willfrog.agent.platform.lease;

/**
 * 续期和到期后强制接手时，运行主表必须对上的部署与泳道。
 *
 * <p>泳道为空表示主 Beta，对应运行主表 lane_tag 为空。部署代际不再参与归属判断，
 * 只作为观测字段继续写入运行主表，故不在本范围对象里。</p>
 */
public record ServiceOwnershipScope(
        String deploymentId,
        String laneTag) {
}

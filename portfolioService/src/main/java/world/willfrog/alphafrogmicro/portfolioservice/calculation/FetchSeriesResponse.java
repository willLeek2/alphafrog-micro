package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 按决策时点取数响应。未接入数据快照时 {@code dataSnapshotId} 为空字符串，原因写在 {@code dataSnapshotReason}。无数据时 {@code noDataReason} 写「无数据」。
 */
@Data
@Builder
public class FetchSeriesResponse {
    private String objectType;
    private String objectId;
    private String decisionTime;
    private String timezone;
    private String dataSnapshotId;
    /** 快照标识为空时的原因；接入前固定为「数据快照服务尚未接入」。 */
    private String dataSnapshotReason;
    private String dataCutoffDate;
    private List<FieldSeries> series;
    private String noDataReason;
}

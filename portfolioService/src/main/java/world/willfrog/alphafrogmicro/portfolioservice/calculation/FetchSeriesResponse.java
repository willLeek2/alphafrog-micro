package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 按决策时点取数响应。未接入数据快照时 {@code dataSnapshotId} 为空字符串，并在 {@code noDataReason} 写明原因。
 */
@Data
@Builder
public class FetchSeriesResponse {
    private String objectType;
    private String objectId;
    private String decisionTime;
    private String timezone;
    private String dataSnapshotId;
    private String dataCutoffDate;
    private List<FieldSeries> series;
    private String noDataReason;
}

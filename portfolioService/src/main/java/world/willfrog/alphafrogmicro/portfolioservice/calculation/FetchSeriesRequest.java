package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 按决策时点取数请求。{@code decisionTime} 必须是带时区偏移的 ISO-8601。
 */
@Data
@Builder
public class FetchSeriesRequest {
    private String objectType;
    private String objectId;
    private String symbolType;
    private List<String> fields;
    private String fromDate;
    private String toDate;
    private String decisionTime;
    private String timezone;
}

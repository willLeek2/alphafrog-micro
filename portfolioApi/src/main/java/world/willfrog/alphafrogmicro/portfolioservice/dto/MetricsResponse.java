package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.util.Map;

@Data
@Builder
public class MetricsResponse {
    private String returnPct;
    private String volatility;
    private String maxDrawdown;
    private String cashRatio;
    private String positionRatio;
    private String daysSinceLastRebalance;
    private String fromDate;
    private String toDate;
    private String note;
    private Map<String, String> fieldReasons;
}

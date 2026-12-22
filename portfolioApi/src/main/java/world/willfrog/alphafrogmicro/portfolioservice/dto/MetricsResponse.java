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
    /** 期初净值、期末净值、收益额：由组合 01 按分仓账本填值；多币种或期初缺失时为空字符串。 */
    private String beginNetValue;
    private String endNetValue;
    private String profit;
    private String fromDate;
    private String toDate;
    private String note;
    private Map<String, String> fieldReasons;
}

package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.springframework.stereotype.Component;

/**
 * 回测成本默认值。手数与涨跌停比例由平台给出，创建请求不能覆盖。
 */
@Component
public class DefaultBacktestCostSettings {
    public String getSlippage() {
        return "0";
    }

    public String getTaxRate() {
        return "0";
    }

    public String getPriceChoice() {
        return "MID_HL";
    }

    public String getAshareLotSize() {
        return "100";
    }

    public String getAshareLotStep() {
        return "100";
    }

    public String getStarLotSize() {
        return "200";
    }

    public String getStarLotStep() {
        return "1";
    }

    public String getAshareLimitPct() {
        return "0.1";
    }

    public String getStarLimitPct() {
        return "0.2";
    }
}

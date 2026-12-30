package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeFeeCalculationService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Set;

/**
 * 规则分仓回测费用的默认实现。滑点、印花税、场外申赎一律计 0。
 * 股票或场内基金填写正的场内佣金比例时，费用 = 数量 × 价格 × 比例，四舍五入到分，不设单笔最低佣金。
 */
@Service
public class DefaultTradeFeeCalculationService implements TradeFeeCalculationService {

    private static final BigDecimal ZERO_FEN = new BigDecimal("0.00");
    private static final Set<String> LISTED_KINDS = Set.of("stock", "etf", "listed_fund");
    private static final Set<String> ZERO_FEE_KINDS = Set.of(
            "slippage",
            "stamp",
            "stamp_tax",
            "otc",
            "fund",
            "otc_fund",
            "otc_subscription",
            "otc_redemption",
            "subscription",
            "redemption");

    @Override
    public BigDecimal calculate(String side,
                                String instrumentKind,
                                BigDecimal quantity,
                                BigDecimal price,
                                BigDecimal listedCommissionRate) {
        requireBuyOrSell(side);
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "成交数量必须为正数");
        }
        if (price == null || price.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "成交价格必须为正数");
        }
        if (listedCommissionRate != null && listedCommissionRate.compareTo(BigDecimal.ZERO) < 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "场内佣金比例不能为负数");
        }
        String kind = normalizeKind(instrumentKind);
        if (ZERO_FEE_KINDS.contains(kind) || !LISTED_KINDS.contains(kind)) {
            return ZERO_FEN;
        }
        if (listedCommissionRate == null || listedCommissionRate.compareTo(BigDecimal.ZERO) <= 0) {
            return ZERO_FEN;
        }
        return quantity.multiply(price).multiply(listedCommissionRate).setScale(2, RoundingMode.HALF_UP);
    }

    private static void requireBuyOrSell(String side) {
        if (side == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, "买卖方向只支持 BUY 或 SELL");
        }
        String value = side.trim();
        if (!"BUY".equalsIgnoreCase(value) && !"SELL".equalsIgnoreCase(value)) {
            throw new BizException(ResponseCode.PARAM_ERROR, "买卖方向只支持 BUY 或 SELL");
        }
    }

    private static String normalizeKind(String instrumentKind) {
        if (instrumentKind == null) {
            return "";
        }
        return instrumentKind.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }
}

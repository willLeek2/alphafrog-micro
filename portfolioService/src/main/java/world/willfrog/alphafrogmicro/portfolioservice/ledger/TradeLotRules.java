package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.apache.commons.lang3.StringUtils;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.Set;

/**
 * 手工买卖的交易单位规则：场内资产（stock、etf、us_stock）买卖两个方向都按手，数量不低于 100 且是 100 的整数倍；
 * 境内场外基金（fund）按份买卖、不取整；指数不能作为交易标的；其他类别这一版不纳入手工买卖。
 */
public final class TradeLotRules {
    public static final String MESSAGE_LOT = "场内资产按手买卖，数量必须是 100 的整数倍且不低于 100";
    public static final String MESSAGE_UNSUPPORTED = "该类别这一版不支持手工买卖";
    private static final BigDecimal LOT = new BigDecimal("100");
    private static final Set<String> LOT_TYPES = Set.of("stock", "etf", "us_stock");
    private static final Set<String> FUND_TYPES = Set.of("fund");

    private TradeLotRules() {
    }

    /** 数量不合规时抛 400；数量为空或不大于 0 由调用方先校验，这里只管交易单位。 */
    public static void validate(String symbolType, BigDecimal quantity) {
        violation(symbolType, quantity).ifPresent(message -> {
            throw new BizException(ResponseCode.PARAM_ERROR, message);
        });
    }

    /** 返回不合规的说明；合规时为空。批量录入用它逐行收集错误，不在第一笔就中断。 */
    public static Optional<String> violation(String symbolType, BigDecimal quantity) {
        String type = StringUtils.trimToEmpty(symbolType);
        if ("index".equals(type)) {
            return Optional.of(PortfolioConstants.MESSAGE_INDEX_NOT_TRADABLE);
        }
        if (LOT_TYPES.contains(type)) {
            if (quantity == null || quantity.signum() <= 0 || quantity.remainder(LOT).signum() != 0) {
                return Optional.of(MESSAGE_LOT + "（当前 " + plain(quantity) + "）");
            }
            return Optional.empty();
        }
        if (FUND_TYPES.contains(type)) {
            return Optional.empty();
        }
        return Optional.of(MESSAGE_UNSUPPORTED + "：" + type);
    }

    private static String plain(BigDecimal value) {
        return value == null ? "空" : value.stripTrailingZeros().toPlainString();
    }
}

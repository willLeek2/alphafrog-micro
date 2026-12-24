package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.MetricCalculationService;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.MetricServiceUnavailableException;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 组合指标。波动率、最大回撤、距上次调仓天数仍由组合 03 的计算服务给（目前是占位）；
 * 期初净值、期末净值、收益额、收益率、现金占比、仓位占比由组合 01 按分仓账本在这里填值。
 * from、to 两个日期各估一次值；多币种或期初为 0 时相应字段为空并说明原因。
 */
@Service
public class PortfolioMetricsServiceImpl implements PortfolioMetricsService {

    public static final String DATE_FORMAT_MESSAGE = "日期格式应为 yyyy-MM-dd";
    public static final String RANGE_ORDER_MESSAGE = "结束日期不得早于开始日期";
    public static final String NOT_FOUND_MESSAGE = "组合不存在或不属于当前用户";
    public static final String UNAVAILABLE_MESSAGE = "行情服务或计算服务不可用";
    public static final String UNAUTHORIZED_MESSAGE = "未登录或用户不存在";
    public static final String LEDGER_NOTE = "收益按期初净值与期末净值计算，净值 = 持仓市值 + 现金；交易费用不计，未做汇率换算";
    public static final String REASON_BEGIN_ZERO = "期初净值为 0，无法计算收益率";
    public static final String REASON_MULTI_CURRENCY = "多币种不换算，分币种金额见估值接口的 currencyTotals";
    public static final String REASON_NET_VALUE_ZERO = "期末净值为 0，无法计算占比";

    public static final String FIELD_RETURN_PCT = "return_pct";
    public static final String FIELD_CASH_RATIO = "cash_ratio";
    public static final String FIELD_POSITION_RATIO = "position_ratio";
    public static final String FIELD_BEGIN = "begin_net_value";
    public static final String FIELD_END = "end_net_value";
    public static final String FIELD_PROFIT = "profit";

    private static final int RATIO_SCALE = 4;
    private static final Logger log = LoggerFactory.getLogger(PortfolioMetricsServiceImpl.class);

    private final PortfolioMapper portfolioMapper;
    private final MetricCalculationService metricCalculationService;
    private final ValuationService valuationService;

    public PortfolioMetricsServiceImpl(PortfolioMapper portfolioMapper,
                                       MetricCalculationService metricCalculationService,
                                       ValuationService valuationService) {
        this.portfolioMapper = portfolioMapper;
        this.metricCalculationService = metricCalculationService;
        this.valuationService = valuationService;
    }

    @Override
    public MetricsResponse metrics(Long portfolioId, String userId, String from, String to, String silo) {
        if (userId == null || userId.isBlank()) {
            throw new BizException(ResponseCode.UNAUTHORIZED, UNAUTHORIZED_MESSAGE);
        }
        LocalDate fromDate = parseRequiredDate(from);
        LocalDate toDate = parseRequiredDate(to);
        if (toDate.isBefore(fromDate)) {
            throw new BizException(ResponseCode.PARAM_ERROR, RANGE_ORDER_MESSAGE);
        }
        String siloValue = PortfolioSiloService.normalizeOptionalSilo(silo);
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        if (portfolio == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, NOT_FOUND_MESSAGE);
        }
        MetricsResponse base;
        try {
            base = metricCalculationService.firstStepPortfolioMetrics(fromDate, toDate);
        } catch (MetricServiceUnavailableException ex) {
            log.warn("Metric calculation unavailable: portfolioId={}", portfolioId, ex);
            throw new BizException(ResponseCode.SERVICE_UNAVAILABLE, UNAVAILABLE_MESSAGE);
        }
        ValuationResponse begin = valuationService.valuate(portfolioId, userId, fromDate.toString(), siloValue);
        ValuationResponse end = valuationService.valuate(portfolioId, userId, toDate.toString(), siloValue);
        return fill(base, begin, end);
    }

    /** 按期初、期末两次估值填账本字段；base 来自组合 03 的计算服务，保留它的波动、回撤、交易天数和说明。 */
    static MetricsResponse fill(MetricsResponse base, ValuationResponse begin, ValuationResponse end) {
        Map<String, String> reasons = new LinkedHashMap<>();
        if (base.getFieldReasons() != null) {
            reasons.putAll(base.getFieldReasons());
        }
        BigDecimal beginValue = begin.getNetValue();
        BigDecimal endValue = end.getNetValue();
        BigDecimal profit = beginValue == null || endValue == null ? null : endValue.subtract(beginValue);
        BigDecimal cash = end.getCashBalance();
        BigDecimal market = end.getTotalValue();

        String returnPct = "";
        reasons.remove(FIELD_RETURN_PCT);
        if (profit == null) {
            reasons.put(FIELD_RETURN_PCT, REASON_MULTI_CURRENCY);
        } else if (beginValue.signum() == 0) {
            reasons.put(FIELD_RETURN_PCT, REASON_BEGIN_ZERO);
        } else {
            returnPct = ratio(profit, beginValue);
        }
        String cashRatio = "";
        String positionRatio = "";
        reasons.remove(FIELD_CASH_RATIO);
        reasons.remove(FIELD_POSITION_RATIO);
        if (endValue == null || cash == null || market == null) {
            reasons.put(FIELD_CASH_RATIO, REASON_MULTI_CURRENCY);
            reasons.put(FIELD_POSITION_RATIO, REASON_MULTI_CURRENCY);
        } else if (endValue.signum() == 0) {
            reasons.put(FIELD_CASH_RATIO, REASON_NET_VALUE_ZERO);
            reasons.put(FIELD_POSITION_RATIO, REASON_NET_VALUE_ZERO);
        } else {
            cashRatio = ratio(cash, endValue);
            positionRatio = ratio(market, endValue);
        }
        putIfEmpty(reasons, FIELD_BEGIN, beginValue, REASON_MULTI_CURRENCY);
        putIfEmpty(reasons, FIELD_END, endValue, REASON_MULTI_CURRENCY);
        putIfEmpty(reasons, FIELD_PROFIT, profit, REASON_MULTI_CURRENCY);

        return MetricsResponse.builder()
                .returnPct(returnPct)
                .volatility(base.getVolatility())
                .maxDrawdown(base.getMaxDrawdown())
                .cashRatio(cashRatio)
                .positionRatio(positionRatio)
                .daysSinceLastRebalance(base.getDaysSinceLastRebalance())
                .beginNetValue(money(beginValue))
                .endNetValue(money(endValue))
                .profit(money(profit))
                .fromDate(base.getFromDate())
                .toDate(base.getToDate())
                .note(StringUtils.isBlank(base.getNote()) ? LEDGER_NOTE : base.getNote() + "。" + LEDGER_NOTE)
                .fieldReasons(reasons)
                .build();
    }

    private static void putIfEmpty(Map<String, String> reasons, String field, BigDecimal value, String reason) {
        if (value == null) {
            reasons.put(field, reason);
        } else {
            reasons.remove(field);
        }
    }

    private static String money(BigDecimal value) {
        return value == null ? "" : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String ratio(BigDecimal part, BigDecimal whole) {
        return part.divide(whole, RATIO_SCALE, RoundingMode.HALF_UP).toPlainString();
    }

    private static LocalDate parseRequiredDate(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ResponseCode.PARAM_ERROR, DATE_FORMAT_MESSAGE);
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, DATE_FORMAT_MESSAGE);
        }
    }
}

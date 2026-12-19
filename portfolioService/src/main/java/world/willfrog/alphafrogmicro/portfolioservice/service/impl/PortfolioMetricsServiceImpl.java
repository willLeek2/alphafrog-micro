package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.MetricCalculationService;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.MetricServiceUnavailableException;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

@Service
public class PortfolioMetricsServiceImpl implements PortfolioMetricsService {

    public static final String DATE_FORMAT_MESSAGE = "日期格式应为 yyyy-MM-dd";
    public static final String RANGE_ORDER_MESSAGE = "结束日期不得早于开始日期";
    public static final String NOT_FOUND_MESSAGE = "组合不存在或不属于当前用户";
    public static final String UNAVAILABLE_MESSAGE = "行情服务或计算服务不可用";
    public static final String UNAUTHORIZED_MESSAGE = "未登录或用户不存在";

    private static final Logger log = LoggerFactory.getLogger(PortfolioMetricsServiceImpl.class);

    private final PortfolioMapper portfolioMapper;
    private final MetricCalculationService metricCalculationService;

    public PortfolioMetricsServiceImpl(PortfolioMapper portfolioMapper,
                                       MetricCalculationService metricCalculationService) {
        this.portfolioMapper = portfolioMapper;
        this.metricCalculationService = metricCalculationService;
    }

    @Override
    public MetricsResponse metrics(Long portfolioId, String userId, String from, String to) {
        if (userId == null || userId.isBlank()) {
            throw new BizException(ResponseCode.UNAUTHORIZED, UNAUTHORIZED_MESSAGE);
        }
        LocalDate fromDate = parseRequiredDate(from);
        LocalDate toDate = parseRequiredDate(to);
        if (toDate.isBefore(fromDate)) {
            throw new BizException(ResponseCode.PARAM_ERROR, RANGE_ORDER_MESSAGE);
        }
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        if (portfolio == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, NOT_FOUND_MESSAGE);
        }
        try {
            return metricCalculationService.firstStepPortfolioMetrics(fromDate, toDate);
        } catch (MetricServiceUnavailableException ex) {
            log.warn("Metric calculation unavailable: portfolioId={}", portfolioId, ex);
            throw new BizException(ResponseCode.SERVICE_UNAVAILABLE, UNAVAILABLE_MESSAGE);
        }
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

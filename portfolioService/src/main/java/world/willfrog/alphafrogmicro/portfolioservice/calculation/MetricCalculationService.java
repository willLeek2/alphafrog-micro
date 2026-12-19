package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;

import java.time.LocalDate;

/**
 * 组合级指标计算。组合 03 第一步与组合 04 共用这一接口和同一组字段名。
 */
public interface MetricCalculationService {

    MetricsResponse firstStepPortfolioMetrics(LocalDate from, LocalDate to);
}

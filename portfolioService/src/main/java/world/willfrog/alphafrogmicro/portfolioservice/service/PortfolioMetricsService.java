package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;

public interface PortfolioMetricsService {
    /** from、to 必填；silo 可选，省略按两个分仓合计。 */
    MetricsResponse metrics(Long portfolioId, String userId, String from, String to, String silo);
}

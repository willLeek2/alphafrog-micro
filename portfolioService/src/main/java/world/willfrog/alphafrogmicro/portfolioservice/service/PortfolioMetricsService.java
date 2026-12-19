package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;

public interface PortfolioMetricsService {

    MetricsResponse metrics(Long portfolioId, String userId, String from, String to);
}

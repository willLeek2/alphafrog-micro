package world.willfrog.alphafrogmicro.portfolioservice.service;

import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;

public interface ValuationService {
    ValuationResponse valuate(Long portfolioId, String userId, String dateText);
}

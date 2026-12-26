package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.time.OffsetDateTime;

@Data
public class PortfolioInputVersionPo {
    private Long id;
    private Long portfolioId;
    private String userId;
    private Integer versionNo;
    private String inputHash;
    private OffsetDateTime createdAt;
}

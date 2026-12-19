package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDate;
import java.time.OffsetDateTime;

@Data
@Builder
public class StrategyBacktestRunResponse {
    private Long id;
    private Long strategyId;
    private OffsetDateTime runTime;
    private LocalDate startDate;
    private LocalDate endDate;
    private String status;
    private OffsetDateTime decisionAt;
    private String decisionTimezone;
    private String engineVersion;
    private String dataSnapshotId;
    private OffsetDateTime dataCutoffAt;
    private String inputVersion;
    private Integer attemptNo;
    private String resultHash;
}

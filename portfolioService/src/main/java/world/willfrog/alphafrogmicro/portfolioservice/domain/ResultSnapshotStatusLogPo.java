package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.time.OffsetDateTime;

@Data
public class ResultSnapshotStatusLogPo {
    private Long id;
    private Long snapshotId;
    private String userId;
    private String fromStatus;
    private String toStatus;
    private String reason;
    private OffsetDateTime createdAt;
}

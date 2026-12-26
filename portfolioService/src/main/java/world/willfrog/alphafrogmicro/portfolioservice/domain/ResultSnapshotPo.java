package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.time.OffsetDateTime;

@Data
public class ResultSnapshotPo {
    private Long id;
    private String userId;
    private Long portfolioId;
    private String resultNo;
    private String resultCategory;
    private String resultKind;
    private String versionChainId;
    private Integer versionSeq;
    private String status;
    private OffsetDateTime statusChangedAt;
    private Integer attemptNo;
    private Integer portfolioVersion;
    private String portfolioInputHash;
    private String contentCanonical;
    private String contentSha256;
    private String idempotencyKey;
    private Long supersededBySnapshotId;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}

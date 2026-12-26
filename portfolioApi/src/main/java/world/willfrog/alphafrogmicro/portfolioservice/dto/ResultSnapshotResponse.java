package world.willfrog.alphafrogmicro.portfolioservice.dto;

import lombok.Builder;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@Builder
public class ResultSnapshotResponse {
    private Long id;
    private Long portfolioId;
    private String resultNo;
    private String status;
    private Integer versionSeq;
    private Integer portfolioVersion;
    private String dataCutoffAt;
    private String contentSha256;
    private String portfolioInputHash;
    private String silo;
    private OffsetDateTime createdAt;
    private Boolean integrityOk;
    /** 详情与保存成功时返回冻结原文；列表不返回。 */
    private String contentCanonical;
    /** 哈希核对通过后再解析得到的 JSON 对象；列表不返回。 */
    private Object content;
}

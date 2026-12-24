package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 分仓记录。每个组合固定两条：MANUAL 手动分仓、DISCIPLINE 纪律分仓。
 * 对外只暴露 silo 取值，不暴露主键；流水和持仓表用 silo_id 引用这里的 id。
 */
@Data
public class PortfolioSiloPo {
    private Long id;
    private Long portfolioId;
    private String userId;
    private String silo;
    private String payloadJson;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}

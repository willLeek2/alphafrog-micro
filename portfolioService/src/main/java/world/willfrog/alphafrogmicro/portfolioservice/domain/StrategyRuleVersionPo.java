package world.willfrog.alphafrogmicro.portfolioservice.domain;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 规则版本快照。每次保存插入一行，插入后不再修改；旧策略没有结构化版本时不补伪造行。
 */
@Data
public class StrategyRuleVersionPo {
    private Long id;
    private Long strategyId;
    private Integer versionNo;
    private String snapshotJson;
    private String userId;
    private OffsetDateTime createdAt;
}

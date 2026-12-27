package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 在已有组合的纪律分仓上新建、修改、启用规则，并整组调整名次。
 * 保存时校验结构化 JSON 与目标比例，写入定义字段、插入不可改版本快照、把当前版本指针指到新行，同一事务提交。
 * 不为旧的非结构化策略伪造版本。
 */
public interface DisciplineRuleService {

    String MESSAGE_RANK_DUPLICATE = "同一个纪律分仓里的规则名次不能重复";
    String MESSAGE_RESAVE = "请重新保存规则";
    String MESSAGE_CONFLICT = "数据冲突";

    record TargetInput(String symbol, String symbolType, BigDecimal targetWeight, String targetGroup) {
    }

    record SaveRequest(
            String name,
            String description,
            String ruleJson,
            Integer rank,
            Boolean enabled,
            List<TargetInput> targets
    ) {
    }

    record TargetView(
            Long id,
            String symbol,
            String symbolType,
            BigDecimal targetWeight,
            String targetGroup
    ) {
    }

    record RuleView(
            Long id,
            Long portfolioId,
            Long siloId,
            String userId,
            String name,
            String description,
            String ruleJson,
            Integer rank,
            Boolean enabled,
            Long currentVersionId,
            List<TargetView> targets,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    record VersionView(
            Long id,
            Long strategyId,
            Integer versionNo,
            String snapshotJson,
            OffsetDateTime createdAt
    ) {
    }

    List<RuleView> list(Long portfolioId, String userId);

    RuleView get(Long id, String userId);

    RuleView create(Long portfolioId, String userId, SaveRequest request);

    RuleView update(Long id, String userId, SaveRequest request);

    RuleView setEnabled(Long id, String userId, boolean enabled);

    List<RuleView> updateRanks(Long portfolioId, String userId, Map<Long, Integer> ranks);

    List<VersionView> listVersions(Long id, String userId);

    VersionView getVersion(Long id, String userId, int versionNo);
}

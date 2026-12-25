package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineConflicts;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleJson;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyDefinitionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyRuleVersionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTargetPo;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyDefinitionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyRuleVersionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTargetMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class DisciplineRuleServiceImpl implements DisciplineRuleService {

    private static final Set<String> SYMBOL_TYPES = Set.of("stock", "etf", "fund");
    private static final Set<String> TARGET_GROUPS = Set.of("DEFAULT", "ON_TRUE", "ON_FALSE");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final StrategyDefinitionMapper strategyDefinitionMapper;
    private final StrategyTargetMapper strategyTargetMapper;
    private final StrategyRuleVersionMapper strategyRuleVersionMapper;
    private final PortfolioSiloService siloService;

    public DisciplineRuleServiceImpl(StrategyDefinitionMapper strategyDefinitionMapper,
                                     StrategyTargetMapper strategyTargetMapper,
                                     StrategyRuleVersionMapper strategyRuleVersionMapper,
                                     PortfolioSiloService siloService) {
        this.strategyDefinitionMapper = strategyDefinitionMapper;
        this.strategyTargetMapper = strategyTargetMapper;
        this.strategyRuleVersionMapper = strategyRuleVersionMapper;
        this.siloService = siloService;
    }

    @Override
    public List<RuleView> list(Long portfolioId, String userId) {
        PortfolioSiloPo silo = requireDisciplineSilo(portfolioId, userId);
        List<StrategyDefinitionPo> rules = strategyDefinitionMapper.listBySiloId(silo.getId());
        List<RuleView> views = new ArrayList<>(rules.size());
        for (StrategyDefinitionPo rule : rules) {
            views.add(toView(rule, strategyTargetMapper.listByStrategy(rule.getId(), userId)));
        }
        return views;
    }

    @Override
    public RuleView get(Long id, String userId) {
        StrategyDefinitionPo rule = requireRule(id, userId);
        return toView(rule, strategyTargetMapper.listByStrategy(id, userId));
    }

    @Override
    @Transactional
    public RuleView create(Long portfolioId, String userId, SaveRequest request) {
        PortfolioSiloPo silo = requireDisciplineSilo(portfolioId, userId);
        DisciplineRuleJson parsed = requireParsedRule(request);
        List<StrategyTargetPo> targets = validateAndBuildTargets(null, userId, parsed, request.targets());
        int rank = resolveCreateRank(silo.getId(), request.rank());
        boolean enabled = request.enabled() == null || request.enabled();

        StrategyDefinitionPo po = new StrategyDefinitionPo();
        po.setPortfolioId(portfolioId);
        po.setUserId(userId);
        po.setName(requireName(request.name()));
        po.setDescription(request.description());
        po.setRuleJson(request.ruleJson());
        po.setCapitalBase(BigDecimal.ZERO);
        po.setStatus(PortfolioConstants.DEFAULT_STATUS);
        po.setExtJson("{}");
        po.setSiloId(silo.getId());
        po.setRank(rank);
        po.setEnabled(enabled);
        try {
            strategyDefinitionMapper.insert(po);
            attachTargets(po.getId(), targets);
            insertVersionAndPoint(po, userId, parsed, targets);
        } catch (DuplicateKeyException ex) {
            throw DisciplineConflicts.mapDuplicate(ex);
        }

        OffsetDateTime now = OffsetDateTime.now();
        po.setCreatedAt(now);
        po.setUpdatedAt(now);
        return toView(po, targets);
    }

    @Override
    @Transactional
    public RuleView update(Long id, String userId, SaveRequest request) {
        StrategyDefinitionPo po = requireRule(id, userId);
        PortfolioSiloPo silo = requireDisciplineSilo(po.getPortfolioId(), userId);
        DisciplineRuleJson parsed = requireParsedRule(request);
        List<StrategyTargetPo> targets = validateAndBuildTargets(id, userId, parsed, request.targets());

        if (StringUtils.isNotBlank(request.name())) {
            po.setName(request.name().trim());
        }
        if (request.description() != null) {
            po.setDescription(request.description());
        }
        po.setRuleJson(request.ruleJson());
        po.setSiloId(silo.getId());
        if (po.getRank() == null) {
            po.setRank(nextRank(silo.getId()));
        }
        if (request.enabled() != null) {
            po.setEnabled(request.enabled());
        }
        try {
            strategyDefinitionMapper.updateDisciplineFields(po);
            strategyTargetMapper.deleteByStrategyId(id, userId);
            attachTargets(id, targets);
            insertVersionAndPoint(po, userId, parsed, targets);
        } catch (DuplicateKeyException ex) {
            throw DisciplineConflicts.mapDuplicate(ex);
        }

        po.setUpdatedAt(OffsetDateTime.now());
        return toView(po, targets);
    }

    @Override
    @Transactional
    public RuleView setEnabled(Long id, String userId, boolean enabled) {
        StrategyDefinitionPo po = requireRule(id, userId);
        po.setEnabled(enabled);
        strategyDefinitionMapper.updateDisciplineFields(po);
        po.setUpdatedAt(OffsetDateTime.now());
        return toView(po, strategyTargetMapper.listByStrategy(id, userId));
    }

    @Override
    @Transactional
    public List<RuleView> updateRanks(Long portfolioId, String userId, Map<Long, Integer> ranks) {
        PortfolioSiloPo silo = requireDisciplineSilo(portfolioId, userId);
        List<StrategyDefinitionPo> rules = strategyDefinitionMapper.listBySiloId(silo.getId());
        Map<Long, Integer> rankMap = ranks == null ? Map.of() : ranks;
        validateWholeGroupRanks(rules, rankMap);

        try {
            int temp = -1;
            for (StrategyDefinitionPo rule : rules) {
                strategyDefinitionMapper.updateRank(rule.getId(), userId, temp);
                temp--;
            }
            for (StrategyDefinitionPo rule : rules) {
                Integer rank = rankMap.get(rule.getId());
                if (strategyDefinitionMapper.countBySiloIdAndRank(silo.getId(), rank, null) > 0) {
                    throw rankDuplicate();
                }
                strategyDefinitionMapper.updateRank(rule.getId(), userId, rank);
                rule.setRank(rank);
            }
        } catch (DuplicateKeyException ex) {
            throw DisciplineConflicts.mapDuplicate(ex);
        }

        List<RuleView> views = new ArrayList<>(rules.size());
        for (StrategyDefinitionPo rule : rules) {
            views.add(toView(rule, strategyTargetMapper.listByStrategy(rule.getId(), userId)));
        }
        views.sort((left, right) -> {
            int rankCmp = Integer.compare(
                    left.rank() == null ? Integer.MAX_VALUE : left.rank(),
                    right.rank() == null ? Integer.MAX_VALUE : right.rank());
            if (rankCmp != 0) {
                return rankCmp;
            }
            return Long.compare(left.id(), right.id());
        });
        return views;
    }

    @Override
    public List<VersionView> listVersions(Long id, String userId) {
        requireRule(id, userId);
        List<StrategyRuleVersionPo> versions = strategyRuleVersionMapper.listByStrategy(id, userId);
        List<VersionView> views = new ArrayList<>(versions.size());
        for (StrategyRuleVersionPo version : versions) {
            views.add(toVersionView(version));
        }
        return views;
    }

    @Override
    public VersionView getVersion(Long id, String userId, int versionNo) {
        requireRule(id, userId);
        Integer maxVersion = strategyRuleVersionMapper.maxVersionNo(id);
        if (maxVersion == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, MESSAGE_RESAVE);
        }
        StrategyRuleVersionPo version = strategyRuleVersionMapper.findByStrategyAndVersion(id, versionNo, userId);
        if (version == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "版本不存在");
        }
        return toVersionView(version);
    }

    private PortfolioSiloPo requireDisciplineSilo(Long portfolioId, String userId) {
        return siloService.requireSiloForUser(portfolioId, userId, PortfolioConstants.SILO_DISCIPLINE);
    }

    private StrategyDefinitionPo requireRule(Long id, String userId) {
        StrategyDefinitionPo po = strategyDefinitionMapper.findByIdAndUser(id, userId);
        if (po == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }
        PortfolioSiloPo silo = requireDisciplineSilo(po.getPortfolioId(), userId);
        if (po.getSiloId() == null || !silo.getId().equals(po.getSiloId())) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }
        return po;
    }

    private DisciplineRuleJson requireParsedRule(SaveRequest request) {
        if (request == null || StringUtils.isBlank(request.ruleJson())) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
        }
        return DisciplineRuleJson.parse(request.ruleJson());
    }

    private String requireName(String name) {
        String value = StringUtils.trimToNull(name);
        if (value == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
        }
        return value;
    }

    private int resolveCreateRank(Long siloId, Integer requested) {
        if (requested == null) {
            return nextRank(siloId);
        }
        if (requested <= 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
        }
        if (strategyDefinitionMapper.countBySiloIdAndRank(siloId, requested, null) > 0) {
            throw rankDuplicate();
        }
        return requested;
    }

    private int nextRank(Long siloId) {
        Integer max = strategyDefinitionMapper.maxRankBySiloId(siloId);
        return max == null ? 1 : max + 1;
    }

    private void validateWholeGroupRanks(List<StrategyDefinitionPo> rules, Map<Long, Integer> ranks) {
        Set<Long> existing = new HashSet<>();
        for (StrategyDefinitionPo rule : rules) {
            existing.add(rule.getId());
        }
        for (Long id : ranks.keySet()) {
            if (!existing.contains(id)) {
                throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
            }
        }
        if (ranks.size() != existing.size()) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
        }
        Set<Integer> seen = new HashSet<>();
        for (Integer rank : ranks.values()) {
            if (rank == null || rank <= 0) {
                throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
            }
            if (!seen.add(rank)) {
                throw rankDuplicate();
            }
        }
    }

    private List<StrategyTargetPo> validateAndBuildTargets(Long strategyId,
                                                           String userId,
                                                           DisciplineRuleJson parsed,
                                                           List<TargetInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_TARGET_SUM);
        }
        Set<String> requiredGroups = parsed.conditions().isEmpty()
                ? Set.of("DEFAULT")
                : Set.of("ON_TRUE", "ON_FALSE");
        Map<String, List<BigDecimal>> weightsByGroup = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        List<StrategyTargetPo> targets = new ArrayList<>(inputs.size());
        for (TargetInput item : inputs) {
            if (item == null || StringUtils.isBlank(item.symbol()) || item.targetWeight() == null
                    || StringUtils.isBlank(item.symbolType())) {
                throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
            }
            if (!SYMBOL_TYPES.contains(item.symbolType())) {
                throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_INDEX_NOT_TRADABLE);
            }
            if (item.targetWeight().signum() < 0 || item.targetWeight().scale() > 6) {
                throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
            }
            String group = normalizeTargetGroup(item.targetGroup());
            if (!requiredGroups.contains(group)) {
                throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
            }
            String uniqueKey = group + '\0' + item.symbol().trim();
            if (!seen.add(uniqueKey)) {
                throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
            }
            weightsByGroup.computeIfAbsent(group, key -> new ArrayList<>()).add(item.targetWeight());

            StrategyTargetPo target = new StrategyTargetPo();
            target.setStrategyId(strategyId);
            target.setUserId(userId);
            target.setSymbol(item.symbol().trim());
            target.setSymbolType(item.symbolType());
            target.setTargetWeight(item.targetWeight());
            target.setTargetGroup(group);
            target.setExtJson("{}");
            targets.add(target);
        }
        for (String group : requiredGroups) {
            DisciplineRuleJson.validateTargetPercents(weightsByGroup.get(group));
        }
        return targets;
    }

    private String normalizeTargetGroup(String targetGroup) {
        String value = StringUtils.trimToNull(targetGroup);
        if (value == null) {
            return "DEFAULT";
        }
        if (!TARGET_GROUPS.contains(value)) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
        }
        return value;
    }

    private void attachTargets(Long strategyId, List<StrategyTargetPo> targets) {
        for (StrategyTargetPo target : targets) {
            target.setStrategyId(strategyId);
        }
        strategyTargetMapper.insertBatch(targets);
    }

    private void insertVersionAndPoint(StrategyDefinitionPo po,
                                       String userId,
                                       DisciplineRuleJson parsed,
                                       List<StrategyTargetPo> targets) {
        Integer maxVersion = strategyRuleVersionMapper.maxVersionNo(po.getId());
        int versionNo = maxVersion == null ? 1 : maxVersion + 1;
        StrategyRuleVersionPo version = new StrategyRuleVersionPo();
        version.setStrategyId(po.getId());
        version.setVersionNo(versionNo);
        version.setSnapshotJson(writeSnapshot(po, parsed, targets));
        version.setUserId(userId);
        strategyRuleVersionMapper.insert(version);
        po.setCurrentVersionId(version.getId());
        strategyDefinitionMapper.updateCurrentVersion(po.getId(), userId, version.getId());
    }

    private String writeSnapshot(StrategyDefinitionPo po,
                                 DisciplineRuleJson parsed,
                                 List<StrategyTargetPo> targets) {
        try {
            ObjectNode root = OBJECT_MAPPER.createObjectNode();
            JsonNode ruleNode = OBJECT_MAPPER.readTree(po.getRuleJson());
            root.set("rule", ruleNode);
            root.put("name", po.getName());
            root.put("rank", po.getRank());
            root.put("enabled", Boolean.TRUE.equals(po.getEnabled()));
            root.put("triggerMode", parsed.triggerMode().name());
            ArrayNode targetNode = root.putArray("targets");
            for (StrategyTargetPo target : targets) {
                ObjectNode item = targetNode.addObject();
                item.put("symbol", target.getSymbol());
                item.put("symbolType", target.getSymbolType());
                item.put("targetWeight", target.getTargetWeight());
                item.put("targetGroup", target.getTargetGroup());
            }
            return OBJECT_MAPPER.writeValueAsString(root);
        } catch (Exception ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
        }
    }

    private RuleView toView(StrategyDefinitionPo po, List<StrategyTargetPo> targets) {
        List<TargetView> targetViews = new ArrayList<>();
        if (targets != null) {
            for (StrategyTargetPo target : targets) {
                targetViews.add(new TargetView(
                        target.getId(),
                        target.getSymbol(),
                        target.getSymbolType(),
                        target.getTargetWeight(),
                        target.getTargetGroup()));
            }
        }
        return new RuleView(
                po.getId(),
                po.getPortfolioId(),
                po.getSiloId(),
                po.getUserId(),
                po.getName(),
                po.getDescription(),
                po.getRuleJson(),
                po.getRank(),
                po.getEnabled(),
                po.getCurrentVersionId(),
                List.copyOf(targetViews),
                po.getCreatedAt(),
                po.getUpdatedAt());
    }

    private VersionView toVersionView(StrategyRuleVersionPo version) {
        return new VersionView(
                version.getId(),
                version.getStrategyId(),
                version.getVersionNo(),
                version.getSnapshotJson(),
                version.getCreatedAt());
    }

    private static BizException rankDuplicate() {
        return new BizException(ResponseCode.DATA_EXIST, MESSAGE_RANK_DUPLICATE);
    }
}

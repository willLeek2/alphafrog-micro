package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.RuleView;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.SaveRequest;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.TargetInput;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.VersionView;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineCheckOnceResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleRankUpdateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleSaveRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleTargetRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleTargetResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleVersionResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineTriggerEventResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class DisciplineRuleApiMapper {

    private DisciplineRuleApiMapper() {
    }

    public static SaveRequest toSaveRequest(DisciplineRuleSaveRequest request) {
        if (request == null) {
            return new SaveRequest(null, null, null, null, null, List.of());
        }
        List<TargetInput> targets = new ArrayList<>();
        if (request.getTargets() != null) {
            for (DisciplineRuleTargetRequest item : request.getTargets()) {
                if (item == null) {
                    targets.add(null);
                    continue;
                }
                targets.add(new TargetInput(
                        item.getSymbol(), item.getSymbolType(), item.getTargetWeight(), item.getTargetGroup()));
            }
        }
        return new SaveRequest(
                request.getName(),
                request.getDescription(),
                request.getRuleJson(),
                request.getRank(),
                request.getEnabled(),
                targets);
    }

    public static Map<Long, Integer> toRankMap(DisciplineRuleRankUpdateRequest request) {
        Map<Long, Integer> ranks = new LinkedHashMap<>();
        if (request == null || request.getItems() == null) {
            return ranks;
        }
        for (DisciplineRuleRankUpdateRequest.Item item : request.getItems()) {
            if (item == null) {
                continue;
            }
            ranks.put(item.getId(), item.getRank());
        }
        return ranks;
    }

    public static DisciplineRuleResponse toResponse(RuleView view) {
        List<DisciplineRuleTargetResponse> targets = new ArrayList<>();
        if (view.targets() != null) {
            for (DisciplineRuleService.TargetView target : view.targets()) {
                targets.add(DisciplineRuleTargetResponse.builder()
                        .id(target.id())
                        .symbol(target.symbol())
                        .symbolType(target.symbolType())
                        .targetWeight(target.targetWeight())
                        .targetGroup(target.targetGroup())
                        .build());
            }
        }
        return DisciplineRuleResponse.builder()
                .id(view.id())
                .portfolioId(view.portfolioId())
                .siloId(view.siloId())
                .userId(view.userId())
                .name(view.name())
                .description(view.description())
                .ruleJson(view.ruleJson())
                .rank(view.rank())
                .enabled(view.enabled())
                .currentVersionId(view.currentVersionId())
                .targets(List.copyOf(targets))
                .createdAt(view.createdAt())
                .updatedAt(view.updatedAt())
                .build();
    }

    public static List<DisciplineRuleResponse> toResponses(List<RuleView> views) {
        List<DisciplineRuleResponse> result = new ArrayList<>();
        if (views == null) {
            return result;
        }
        for (RuleView view : views) {
            result.add(toResponse(view));
        }
        return result;
    }

    public static DisciplineRuleVersionResponse toVersion(VersionView view) {
        return DisciplineRuleVersionResponse.builder()
                .id(view.id())
                .strategyId(view.strategyId())
                .versionNo(view.versionNo())
                .snapshotJson(view.snapshotJson())
                .createdAt(view.createdAt())
                .build();
    }

    public static List<DisciplineRuleVersionResponse> toVersions(List<VersionView> views) {
        List<DisciplineRuleVersionResponse> result = new ArrayList<>();
        if (views == null) {
            return result;
        }
        for (VersionView view : views) {
            result.add(toVersion(view));
        }
        return result;
    }

    public static DisciplineCheckOnceResponse toCheckResponse(DisciplineCheckResult result) {
        List<DisciplineTriggerEventResponse> events = new ArrayList<>();
        if (result.events() != null) {
            for (StrategyTriggerEventPo event : result.events()) {
                events.add(toEvent(event));
            }
        }
        return DisciplineCheckOnceResponse.builder()
                .checkBatchId(result.checkBatchId())
                .events(List.copyOf(events))
                .after(result.after())
                .build();
    }

    private static DisciplineTriggerEventResponse toEvent(StrategyTriggerEventPo event) {
        return DisciplineTriggerEventResponse.builder()
                .id(event.getId())
                .checkBatchId(event.getCheckBatchId())
                .portfolioId(event.getPortfolioId())
                .siloId(event.getSiloId())
                .strategyId(event.getStrategyId())
                .ruleVersionId(event.getRuleVersionId())
                .rank(event.getRank())
                .checkedAt(event.getCheckedAt())
                .triggerMode(event.getTriggerMode())
                .fired(event.getFired())
                .targetGroupUsed(event.getTargetGroupUsed())
                .reasonCode(event.getReasonCode())
                .reasonText(event.getReasonText())
                .priceStatus(event.getPriceStatus())
                .targetWeightsJson(event.getTargetWeightsJson())
                .orderSummaryJson(event.getOrderSummaryJson())
                .ruleSnapshotJson(event.getRuleSnapshotJson())
                .build();
    }
}

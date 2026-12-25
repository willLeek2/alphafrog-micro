package world.willfrog.alphafrogmicro.portfolioservice.controller;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleApiMapper;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.RuleView;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineCheckOnceResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleEnabledRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleRankUpdateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleSaveRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleVersionResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineTriggerEventResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

import java.util.List;

@RestController
@RequestMapping("/api/portfolios")
public class DisciplineRuleController {

    private final DisciplineRuleService ruleService;
    private final DisciplineCheckService checkService;

    public DisciplineRuleController(DisciplineRuleService ruleService, DisciplineCheckService checkService) {
        this.ruleService = ruleService;
        this.checkService = checkService;
    }

    @GetMapping("/{id}/discipline-rules")
    public ResponseWrapper<List<DisciplineRuleResponse>> list(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId) {
        return ResponseWrapper.success(DisciplineRuleApiMapper.toResponses(ruleService.list(portfolioId, userId)));
    }

    @PostMapping("/{id}/discipline-rules")
    public ResponseWrapper<DisciplineRuleResponse> create(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @Valid @RequestBody DisciplineRuleSaveRequest request) {
        return ResponseWrapper.success(DisciplineRuleApiMapper.toResponse(
                ruleService.create(portfolioId, userId, DisciplineRuleApiMapper.toSaveRequest(request))));
    }

    @GetMapping("/{id}/discipline-rules/{ruleId}")
    public ResponseWrapper<DisciplineRuleResponse> get(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("ruleId") Long ruleId) {
        return ResponseWrapper.success(DisciplineRuleApiMapper.toResponse(
                requireRuleInPortfolio(portfolioId, ruleService.get(ruleId, userId))));
    }

    @PatchMapping("/{id}/discipline-rules/{ruleId}")
    public ResponseWrapper<DisciplineRuleResponse> update(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("ruleId") Long ruleId,
            @Valid @RequestBody DisciplineRuleSaveRequest request) {
        requireRuleInPortfolio(portfolioId, ruleService.get(ruleId, userId));
        return ResponseWrapper.success(DisciplineRuleApiMapper.toResponse(
                ruleService.update(ruleId, userId, DisciplineRuleApiMapper.toSaveRequest(request))));
    }

    @PatchMapping("/{id}/discipline-rules/{ruleId}/enabled")
    public ResponseWrapper<DisciplineRuleResponse> setEnabled(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("ruleId") Long ruleId,
            @RequestBody DisciplineRuleEnabledRequest request) {
        requireRuleInPortfolio(portfolioId, ruleService.get(ruleId, userId));
        if (request == null || request.getEnabled() == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, "请填写启用状态");
        }
        return ResponseWrapper.success(DisciplineRuleApiMapper.toResponse(
                ruleService.setEnabled(ruleId, userId, request.getEnabled())));
    }

    @PutMapping("/{id}/discipline-rules:ranks")
    public ResponseWrapper<List<DisciplineRuleResponse>> updateRanks(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @Valid @RequestBody DisciplineRuleRankUpdateRequest request) {
        return ResponseWrapper.success(DisciplineRuleApiMapper.toResponses(
                ruleService.updateRanks(portfolioId, userId, DisciplineRuleApiMapper.toRankMap(request))));
    }

    @GetMapping("/{id}/discipline-rules/{ruleId}/versions")
    public ResponseWrapper<List<DisciplineRuleVersionResponse>> listVersions(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("ruleId") Long ruleId) {
        requireRuleInPortfolio(portfolioId, ruleService.get(ruleId, userId));
        return ResponseWrapper.success(DisciplineRuleApiMapper.toVersions(ruleService.listVersions(ruleId, userId)));
    }

    @GetMapping("/{id}/discipline-rules/{ruleId}/versions/{versionNo}")
    public ResponseWrapper<DisciplineRuleVersionResponse> getVersion(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("ruleId") Long ruleId,
            @PathVariable("versionNo") int versionNo) {
        requireRuleInPortfolio(portfolioId, ruleService.get(ruleId, userId));
        return ResponseWrapper.success(DisciplineRuleApiMapper.toVersion(
                ruleService.getVersion(ruleId, userId, versionNo)));
    }

    @PostMapping("/{id}/discipline-rules:check-once")
    public ResponseWrapper<DisciplineCheckOnceResponse> checkOnce(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId) {
        return ResponseWrapper.success(DisciplineRuleApiMapper.toCheckResponse(
                checkService.checkOnce(portfolioId, userId)));
    }

    @GetMapping("/{id}/discipline-rules:trigger-events")
    public ResponseWrapper<PageResult<DisciplineTriggerEventResponse>> listTriggerEvents(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        PageResult<StrategyTriggerEventPo> result = checkService.listTriggerEvents(portfolioId, userId, page, size);
        List<DisciplineTriggerEventResponse> items = new java.util.ArrayList<>();
        if (result.getItems() != null) {
            for (StrategyTriggerEventPo event : result.getItems()) {
                items.add(DisciplineRuleApiMapper.toEvent(event));
            }
        }
        return ResponseWrapper.success(PageResult.<DisciplineTriggerEventResponse>builder()
                .items(items)
                .total(result.getTotal())
                .page(result.getPage())
                .size(result.getSize())
                .build());
    }

    private static RuleView requireRuleInPortfolio(Long portfolioId, RuleView view) {
        if (portfolioId == null || view == null || !portfolioId.equals(view.portfolioId())) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }
        return view;
    }
}

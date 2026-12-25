package world.willfrog.alphafrogmicro.frontend.controller.portfolio;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.portfolio.idl.CreateDisciplineRuleRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.DisciplineCheckOnceRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.DisciplineRuleMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.DisciplineRuleRankItem;
import world.willfrog.alphafrogmicro.portfolio.idl.DisciplineRuleTargetInput;
import world.willfrog.alphafrogmicro.portfolio.idl.DisciplineRuleTargetMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.DisciplineRuleVersionMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.DisciplineTriggerEventMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.GetDisciplineRuleRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.GetDisciplineRuleVersionRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListDisciplineRuleVersionsRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListDisciplineRulesRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListDisciplineTriggerEventsRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioDubboService;
import world.willfrog.alphafrogmicro.portfolio.idl.SetDisciplineRuleEnabledRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.SiloMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdateDisciplineRuleRanksRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdateDisciplineRuleRequest;
import world.willfrog.alphafrogmicro.portfolioservice.PortfolioRpcMarkers;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineCheckOnceResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleEnabledRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleRankUpdateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleSaveRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleTargetRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleTargetResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleVersionResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineTriggerEventResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/api/portfolios")
@RequiredArgsConstructor
@Slf4j
public class DisciplineRuleController {

    @DubboReference(timeout = 30000)
    private PortfolioDubboService portfolioDubboService;

    private final AuthService authService;

    @GetMapping("/{id}/discipline-rules")
    public ResponseWrapper<List<DisciplineRuleResponse>> list(Authentication authentication,
                                                              @PathVariable("id") Long portfolioId) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListDisciplineRulesRequest req = ListDisciplineRulesRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .build();
            List<DisciplineRuleResponse> items = new ArrayList<>();
            portfolioDubboService.listDisciplineRules(req).getItemsList().forEach(msg -> items.add(toRule(msg)));
            return ResponseWrapper.success(items);
        } catch (RpcException e) {
            return handleRpcError(e, "列出纪律规则");
        } catch (Exception e) {
            return handleError(e, "列出纪律规则");
        }
    }

    @PostMapping("/{id}/discipline-rules")
    public ResponseWrapper<DisciplineRuleResponse> create(Authentication authentication,
                                                          @PathVariable("id") Long portfolioId,
                                                          @RequestBody DisciplineRuleSaveRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            return ResponseWrapper.success(toRule(portfolioDubboService.createDisciplineRule(
                    toCreateRequest(userId, portfolioId, request))));
        } catch (RpcException e) {
            return handleRpcError(e, "保存纪律规则");
        } catch (Exception e) {
            return handleError(e, "保存纪律规则");
        }
    }

    @GetMapping("/{id}/discipline-rules/{ruleId}")
    public ResponseWrapper<DisciplineRuleResponse> get(Authentication authentication,
                                                       @PathVariable("id") Long portfolioId,
                                                       @PathVariable("ruleId") Long ruleId) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            GetDisciplineRuleRequest req = GetDisciplineRuleRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setRuleId(ruleId)
                    .build();
            return ResponseWrapper.success(toRule(portfolioDubboService.getDisciplineRule(req)));
        } catch (RpcException e) {
            return handleRpcError(e, "读取纪律规则");
        } catch (Exception e) {
            return handleError(e, "读取纪律规则");
        }
    }

    @PatchMapping("/{id}/discipline-rules/{ruleId}")
    public ResponseWrapper<DisciplineRuleResponse> update(Authentication authentication,
                                                          @PathVariable("id") Long portfolioId,
                                                          @PathVariable("ruleId") Long ruleId,
                                                          @RequestBody DisciplineRuleSaveRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            return ResponseWrapper.success(toRule(portfolioDubboService.updateDisciplineRule(
                    toUpdateRequest(userId, portfolioId, ruleId, request))));
        } catch (RpcException e) {
            return handleRpcError(e, "更新纪律规则");
        } catch (Exception e) {
            return handleError(e, "更新纪律规则");
        }
    }

    @PatchMapping("/{id}/discipline-rules/{ruleId}/enabled")
    public ResponseWrapper<DisciplineRuleResponse> setEnabled(Authentication authentication,
                                                              @PathVariable("id") Long portfolioId,
                                                              @PathVariable("ruleId") Long ruleId,
                                                              @RequestBody DisciplineRuleEnabledRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (request == null || request.getEnabled() == null) {
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "请填写启用状态");
        }
        try {
            SetDisciplineRuleEnabledRequest req = SetDisciplineRuleEnabledRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setRuleId(ruleId)
                    .setEnabled(request.getEnabled())
                    .build();
            return ResponseWrapper.success(toRule(portfolioDubboService.setDisciplineRuleEnabled(req)));
        } catch (RpcException e) {
            return handleRpcError(e, "启用纪律规则");
        } catch (Exception e) {
            return handleError(e, "启用纪律规则");
        }
    }

    @PutMapping("/{id}/discipline-rules:ranks")
    public ResponseWrapper<List<DisciplineRuleResponse>> updateRanks(Authentication authentication,
                                                                     @PathVariable("id") Long portfolioId,
                                                                     @RequestBody DisciplineRuleRankUpdateRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            UpdateDisciplineRuleRanksRequest.Builder builder = UpdateDisciplineRuleRanksRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId);
            if (request != null && request.getItems() != null) {
                for (DisciplineRuleRankUpdateRequest.Item item : request.getItems()) {
                    if (item == null) {
                        continue;
                    }
                    builder.addItems(DisciplineRuleRankItem.newBuilder()
                            .setId(item.getId() == null ? 0L : item.getId())
                            .setRank(item.getRank() == null ? 0 : item.getRank())
                            .build());
                }
            }
            List<DisciplineRuleResponse> items = new ArrayList<>();
            portfolioDubboService.updateDisciplineRuleRanks(builder.build()).getItemsList()
                    .forEach(msg -> items.add(toRule(msg)));
            return ResponseWrapper.success(items);
        } catch (RpcException e) {
            return handleRpcError(e, "调整纪律规则名次");
        } catch (Exception e) {
            return handleError(e, "调整纪律规则名次");
        }
    }

    @GetMapping("/{id}/discipline-rules/{ruleId}/versions")
    public ResponseWrapper<List<DisciplineRuleVersionResponse>> listVersions(Authentication authentication,
                                                                             @PathVariable("id") Long portfolioId,
                                                                             @PathVariable("ruleId") Long ruleId) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListDisciplineRuleVersionsRequest req = ListDisciplineRuleVersionsRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setRuleId(ruleId)
                    .build();
            List<DisciplineRuleVersionResponse> items = new ArrayList<>();
            portfolioDubboService.listDisciplineRuleVersions(req).getItemsList()
                    .forEach(msg -> items.add(toVersion(msg)));
            return ResponseWrapper.success(items);
        } catch (RpcException e) {
            return handleRpcError(e, "列出规则版本");
        } catch (Exception e) {
            return handleError(e, "列出规则版本");
        }
    }

    @GetMapping("/{id}/discipline-rules/{ruleId}/versions/{versionNo}")
    public ResponseWrapper<DisciplineRuleVersionResponse> getVersion(Authentication authentication,
                                                                     @PathVariable("id") Long portfolioId,
                                                                     @PathVariable("ruleId") Long ruleId,
                                                                     @PathVariable("versionNo") int versionNo) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            GetDisciplineRuleVersionRequest req = GetDisciplineRuleVersionRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setRuleId(ruleId)
                    .setVersionNo(versionNo)
                    .build();
            return ResponseWrapper.success(toVersion(portfolioDubboService.getDisciplineRuleVersion(req)));
        } catch (RpcException e) {
            return handleRpcError(e, "读取规则版本");
        } catch (Exception e) {
            return handleError(e, "读取规则版本");
        }
    }

    @PostMapping("/{id}/discipline-rules:check-once")
    public ResponseWrapper<DisciplineCheckOnceResponse> checkOnce(Authentication authentication,
                                                                  @PathVariable("id") Long portfolioId) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            DisciplineCheckOnceRequest req = DisciplineCheckOnceRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .build();
            return ResponseWrapper.success(toCheck(portfolioDubboService.disciplineCheckOnce(req)));
        } catch (RpcException e) {
            return handleRpcError(e, "检查一次");
        } catch (Exception e) {
            return handleError(e, "检查一次");
        }
    }

    @GetMapping("/{id}/discipline-rules:trigger-events")
    public ResponseWrapper<PageResult<DisciplineTriggerEventResponse>> listTriggerEvents(
            Authentication authentication,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListDisciplineTriggerEventsRequest req = ListDisciplineTriggerEventsRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setPage(page)
                    .setSize(size)
                    .build();
            var response = portfolioDubboService.listDisciplineTriggerEvents(req);
            List<DisciplineTriggerEventResponse> items = new ArrayList<>();
            response.getItemsList().forEach(event -> items.add(toEvent(event)));
            return ResponseWrapper.success(PageResult.<DisciplineTriggerEventResponse>builder()
                    .items(items)
                    .total(response.getTotal())
                    .page(response.getPage())
                    .size(response.getSize())
                    .build());
        } catch (RpcException e) {
            return handleRpcError(e, "读取触发事件");
        } catch (Exception e) {
            return handleError(e, "读取触发事件");
        }
    }

    private CreateDisciplineRuleRequest toCreateRequest(String userId, Long portfolioId, DisciplineRuleSaveRequest request) {
        CreateDisciplineRuleRequest.Builder builder = CreateDisciplineRuleRequest.newBuilder()
                .setUserId(nvl(userId))
                .setPortfolioId(portfolioId == null ? 0L : portfolioId);
        if (request != null) {
            builder.setName(nvl(request.getName()))
                    .setDescription(nvl(request.getDescription()))
                    .setRuleJson(nvl(request.getRuleJson()));
            if (request.getRank() != null) {
                builder.setRank(request.getRank());
            }
            if (request.getEnabled() != null) {
                builder.setEnabled(request.getEnabled());
            }
            addTargets(builder, request.getTargets());
        }
        return builder.build();
    }

    private void addTargets(CreateDisciplineRuleRequest.Builder builder, List<DisciplineRuleTargetRequest> targets) {
        if (targets == null) {
            return;
        }
        for (DisciplineRuleTargetRequest target : targets) {
            if (target == null) {
                continue;
            }
            builder.addTargets(DisciplineRuleTargetInput.newBuilder()
                    .setSymbol(nvl(target.getSymbol()))
                    .setSymbolType(nvl(target.getSymbolType()))
                    .setTargetWeight(toStr(target.getTargetWeight()))
                    .setTargetGroup(nvl(target.getTargetGroup()))
                    .build());
        }
    }

    private UpdateDisciplineRuleRequest toUpdateRequest(String userId, Long portfolioId, Long ruleId,
                                                        DisciplineRuleSaveRequest request) {
        UpdateDisciplineRuleRequest.Builder builder = UpdateDisciplineRuleRequest.newBuilder()
                .setUserId(nvl(userId))
                .setPortfolioId(portfolioId == null ? 0L : portfolioId)
                .setRuleId(ruleId == null ? 0L : ruleId);
        if (request != null) {
            builder.setName(nvl(request.getName()))
                    .setDescription(nvl(request.getDescription()))
                    .setRuleJson(nvl(request.getRuleJson()));
            if (request.getEnabled() != null) {
                builder.setEnabled(request.getEnabled());
            }
            if (request.getTargets() != null) {
                for (DisciplineRuleTargetRequest target : request.getTargets()) {
                    if (target == null) {
                        continue;
                    }
                    builder.addTargets(DisciplineRuleTargetInput.newBuilder()
                            .setSymbol(nvl(target.getSymbol()))
                            .setSymbolType(nvl(target.getSymbolType()))
                            .setTargetWeight(toStr(target.getTargetWeight()))
                            .setTargetGroup(nvl(target.getTargetGroup()))
                            .build());
                }
            }
        }
        return builder.build();
    }

    private DisciplineRuleResponse toRule(DisciplineRuleMessage msg) {
        List<DisciplineRuleTargetResponse> targets = new ArrayList<>();
        for (DisciplineRuleTargetMessage target : msg.getTargetsList()) {
            targets.add(DisciplineRuleTargetResponse.builder()
                    .id(zeroToNull(target.getId()))
                    .symbol(emptyToNull(target.getSymbol()))
                    .symbolType(emptyToNull(target.getSymbolType()))
                    .targetWeight(toDecimal(target.getTargetWeight()))
                    .targetGroup(emptyToNull(target.getTargetGroup()))
                    .build());
        }
        return DisciplineRuleResponse.builder()
                .id(zeroToNull(msg.getId()))
                .portfolioId(zeroToNull(msg.getPortfolioId()))
                .siloId(zeroToNull(msg.getSiloId()))
                .userId(emptyToNull(msg.getUserId()))
                .name(emptyToNull(msg.getName()))
                .description(emptyToNull(msg.getDescription()))
                .ruleJson(emptyToNull(msg.getRuleJson()))
                .rank(msg.getRank() == 0 ? null : msg.getRank())
                .enabled(msg.getEnabled())
                .currentVersionId(zeroToNull(msg.getCurrentVersionId()))
                .targets(targets)
                .createdAt(parseTime(msg.getCreatedAt()))
                .updatedAt(parseTime(msg.getUpdatedAt()))
                .build();
    }

    private DisciplineRuleVersionResponse toVersion(DisciplineRuleVersionMessage msg) {
        return DisciplineRuleVersionResponse.builder()
                .id(zeroToNull(msg.getId()))
                .strategyId(zeroToNull(msg.getStrategyId()))
                .versionNo(msg.getVersionNo() == 0 ? null : msg.getVersionNo())
                .snapshotJson(emptyToNull(msg.getSnapshotJson()))
                .createdAt(parseTime(msg.getCreatedAt()))
                .build();
    }

    private DisciplineCheckOnceResponse toCheck(
            world.willfrog.alphafrogmicro.portfolio.idl.DisciplineCheckOnceResponse msg) {
        List<DisciplineTriggerEventResponse> events = new ArrayList<>();
        for (DisciplineTriggerEventMessage event : msg.getEventsList()) {
            events.add(toEvent(event));
        }
        return DisciplineCheckOnceResponse.builder()
                .checkBatchId(emptyToNull(msg.getCheckBatchId()))
                .events(events)
                .after(msg.hasAfter() ? toSilo(msg.getAfter()) : null)
                .build();
    }

    private DisciplineTriggerEventResponse toEvent(DisciplineTriggerEventMessage event) {
        return DisciplineTriggerEventResponse.builder()
                .id(zeroToNull(event.getId()))
                .checkBatchId(emptyToNull(event.getCheckBatchId()))
                .portfolioId(zeroToNull(event.getPortfolioId()))
                .siloId(zeroToNull(event.getSiloId()))
                .strategyId(zeroToNull(event.getStrategyId()))
                .ruleVersionId(zeroToNull(event.getRuleVersionId()))
                .rank(event.getRank() == 0 ? null : event.getRank())
                .checkedAt(parseTime(event.getCheckedAt()))
                .triggerMode(emptyToNull(event.getTriggerMode()))
                .fired(event.getFired())
                .targetGroupUsed(emptyToNull(event.getTargetGroupUsed()))
                .reasonCode(emptyToNull(event.getReasonCode()))
                .reasonText(emptyToNull(event.getReasonText()))
                .priceStatus(emptyToNull(event.getPriceStatus()))
                .targetWeightsJson(emptyToNull(event.getTargetWeightsJson()))
                .orderSummaryJson(emptyToNull(event.getOrderSummaryJson()))
                .ruleSnapshotJson(emptyToNull(event.getRuleSnapshotJson()))
                .build();
    }

    private SiloSnapshot toSilo(SiloMessage msg) {
        List<ValuationResponse.ValuationPosition> positions = new ArrayList<>();
        for (world.willfrog.alphafrogmicro.portfolio.idl.ValuationPositionMessage position : msg.getPositionsList()) {
            positions.add(ValuationResponse.ValuationPosition.builder()
                    .silo(emptyToNull(position.getSilo()))
                    .symbol(emptyToNull(position.getSymbol()))
                    .symbolName(emptyToNull(position.getSymbolName()))
                    .symbolType(emptyToNull(position.getSymbolType()))
                    .currency(emptyToNull(position.getCurrency()))
                    .quantity(toDecimal(position.getQuantity()))
                    .avgCost(toDecimal(position.getAvgCost()))
                    .lastPrice(toDecimal(position.getLastPrice()))
                    .priceDate(emptyToNull(position.getPriceDate()))
                    .priceStatus(emptyToNull(position.getPriceStatus()))
                    .marketValue(toDecimal(position.getMarketValue()))
                    .unrealizedPnl(toDecimal(position.getUnrealizedPnl()))
                    .unrealizedPnlPct(toDecimal(position.getUnrealizedPnlPct()))
                    .build());
        }
        return SiloSnapshot.builder()
                .portfolioId(zeroToNull(msg.getPortfolioId()))
                .silo(emptyToNull(msg.getSilo()))
                .currency(emptyToNull(msg.getCurrency()))
                .cashBalance(toDecimal(msg.getCashBalance()))
                .marketValue(toDecimal(msg.getMarketValue()))
                .netValue(toDecimal(msg.getNetValue()))
                .valuationDate(emptyToNull(msg.getValuationDate()))
                .multiCurrencyMixed(msg.getMultiCurrencyMixed())
                .positions(positions)
                .build();
    }

    private String resolveUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        User user = authService.getUserByUsername(authentication.getName());
        if (user == null || user.getUserId() == null) {
            return null;
        }
        return String.valueOf(user.getUserId());
    }

    private <T> ResponseWrapper<T> handleRpcError(RpcException e, String action) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        String[] payload = PortfolioRpcMarkers.parseBizPayload(message);
        if (payload != null) {
            try {
                int code = Integer.parseInt(payload[0]);
                return ResponseWrapper.error(ResponseCode.getByCode(code), payload[1]);
            } catch (NumberFormatException ignored) {
                log.error("{}失败: {}", action, e.getMessage());
                return ResponseWrapper.error(ResponseCode.EXTERNAL_SERVICE_ERROR, action + "失败");
            }
        }
        log.error("{}失败: {}", action, e.getMessage());
        return ResponseWrapper.error(ResponseCode.EXTERNAL_SERVICE_ERROR, action + "失败");
    }

    private <T> ResponseWrapper<T> handleError(Exception e, String action) {
        log.error("{}失败", action, e);
        return ResponseWrapper.error(ResponseCode.SYSTEM_ERROR, action + "失败");
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }

    private String emptyToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }

    private Long zeroToNull(long value) {
        return value == 0L ? null : value;
    }

    private BigDecimal toDecimal(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return new BigDecimal(value);
    }

    private String toStr(BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }

    private OffsetDateTime parseTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return OffsetDateTime.parse(value);
    }
}

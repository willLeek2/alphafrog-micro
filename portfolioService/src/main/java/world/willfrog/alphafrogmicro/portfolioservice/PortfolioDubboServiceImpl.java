package world.willfrog.alphafrogmicro.portfolioservice;

import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.rpc.RpcException;
import world.willfrog.alphafrogmicro.portfolio.idl.*;
import world.willfrog.alphafrogmicro.portfolioservice.dto.*;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.PortfolioRpcMarkers;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleApiMapper;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.RuleView;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.SaveRequest;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.TargetInput;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleService.VersionView;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleTargetResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineRuleVersionResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineTriggerEventResponse;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeBatchImportService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.CreateResultSnapshotCommand;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotFreezeSupport;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Dubbo gRPC 入口，面向 frontend。
 */
@DubboService
public class PortfolioDubboServiceImpl extends DubboPortfolioDubboServiceTriple.PortfolioDubboServiceImplBase {

    private final PortfolioService portfolioService;
    private final HoldingService holdingService;
    private final TradeService tradeService;
    private final ValuationService valuationService;
    private final PortfolioMetricsService portfolioMetricsService;
    private final MarketQuotePort marketQuotePort;
    private final PortfolioSiloService siloService;
    private final CashFlowService cashFlowService;
    private final TradeBatchImportService tradeBatchImportService;
    private final DisciplineRuleService disciplineRuleService;
    private final DisciplineCheckService disciplineCheckService;
    private final ResultSnapshotService resultSnapshotService;
    private final ResultSnapshotFreezeSupport freezeSupport;

    public PortfolioDubboServiceImpl(PortfolioService portfolioService,
                                     HoldingService holdingService,
                                     TradeService tradeService,
                                     ValuationService valuationService,
                                     PortfolioMetricsService portfolioMetricsService,
                                     MarketQuotePort marketQuotePort,
                                     PortfolioSiloService siloService,
                                     CashFlowService cashFlowService,
                                     TradeBatchImportService tradeBatchImportService,
                                     DisciplineRuleService disciplineRuleService,
                                     DisciplineCheckService disciplineCheckService,
                                     ResultSnapshotService resultSnapshotService,
                                     ResultSnapshotFreezeSupport freezeSupport) {
        this.portfolioService = portfolioService;
        this.holdingService = holdingService;
        this.tradeService = tradeService;
        this.valuationService = valuationService;
        this.portfolioMetricsService = portfolioMetricsService;
        this.marketQuotePort = marketQuotePort;
        this.siloService = siloService;
        this.cashFlowService = cashFlowService;
        this.tradeBatchImportService = tradeBatchImportService;
        this.disciplineRuleService = disciplineRuleService;
        this.disciplineCheckService = disciplineCheckService;
        this.resultSnapshotService = resultSnapshotService;
        this.freezeSupport = freezeSupport;
    }

    @Override
    public PortfolioMessage createPortfolio(CreatePortfolioRequest request) {
        return call(() -> {
            PortfolioCreateRequest dto = new PortfolioCreateRequest();
            dto.setName(request.getName());
            dto.setVisibility(request.getVisibility());
            dto.setTags(request.getTagsList());
            dto.setTimezone(request.getTimezone());
            dto.setPortfolioType(request.getPortfolioType());
            dto.setBaseCurrency(request.getBaseCurrency());
            dto.setBenchmarkSymbol(request.getBenchmarkSymbol());
            return toProto(portfolioService.create(request.getUserId(), dto));
        });
    }

    @Override
    public PortfolioMessage updatePortfolio(UpdatePortfolioRequest request) {
        return call(() -> {
            PortfolioUpdateRequest dto = new PortfolioUpdateRequest();
            dto.setName(request.getName());
            dto.setVisibility(request.getVisibility());
            if (request.getTagsPresent()) {
                dto.setTags(request.getTagsList());
            }
            dto.setStatus(request.getStatus());
            dto.setPortfolioType(request.getPortfolioType());
            dto.setBaseCurrency(request.getBaseCurrency());
            dto.setBenchmarkSymbol(request.getBenchmarkSymbol());
            return toProto(portfolioService.update(request.getId(), request.getUserId(), dto));
        });
    }

    @Override
    public PortfolioEmpty archivePortfolio(ArchivePortfolioRequest request) {
        return call(() -> {
            portfolioService.archive(request.getId(), request.getUserId());
            return PortfolioEmpty.newBuilder().build();
        });
    }

    @Override
    public PortfolioMessage getPortfolio(GetPortfolioRequest request) {
        return call(() -> toProto(portfolioService.getById(request.getId(), request.getUserId())));
    }

    @Override
    public ListPortfolioResponse listPortfolio(ListPortfolioRequest request) {
        return call(() -> {
            PageResult<PortfolioResponse> page = portfolioService.list(
                    request.getUserId(),
                    request.getStatus(),
                    request.getKeyword(),
                    request.getPage(),
                    request.getSize()
            );
            ListPortfolioResponse.Builder b = ListPortfolioResponse.newBuilder()
                    .setTotal(page.getTotal())
                    .setPage(page.getPage())
                    .setSize(page.getSize());
            page.getItems().forEach(item -> b.addItems(toProto(item)));
            return b.build();
        });
    }

    @Override
    public HoldingsListResponse holdingsBulkUpsert(HoldingsBulkUpsertRequest request) {
        return call(() -> {
            HoldingUpsertRequest dto = new HoldingUpsertRequest();
            dto.setItems(request.getItemsList().stream().map(this::toHoldingItem).collect(Collectors.toList()));
            List<HoldingResponse> list = holdingService.upsertHoldings(request.getPortfolioId(), request.getUserId(), dto);
            return toHoldingsProto(list);
        });
    }

    @Override
    public HoldingsListResponse holdingsList(HoldingsListRequest request) {
        return call(() -> toHoldingsProto(
                holdingService.listHoldings(request.getPortfolioId(), request.getUserId(), request.getSilo())));
    }

    @Override
    public TradesCreateResponse tradesCreate(TradesCreateRequest request) {
        return call(() -> {
            TradeCreateRequest dto = new TradeCreateRequest();
            dto.setSilo(request.getSilo());
            dto.setItems(request.getItemsList().stream().map(this::toTradeItem).collect(Collectors.toList()));
            TradesCreateResponse.Builder builder = TradesCreateResponse.newBuilder();
            tradeService.createTrades(request.getPortfolioId(), request.getUserId(), dto)
                    .forEach(item -> builder.addItems(toTradeMessage(item)));
            return builder.build();
        });
    }

    @Override
    public TradesListResponse tradesList(TradesListRequest request) {
        return call(() -> {
            PageResult<TradeResponse> page = tradeService.listTrades(
                    request.getPortfolioId(),
                    request.getUserId(),
                    request.getFrom(),
                    request.getTo(),
                    request.getEventType(),
                    request.getSymbol(),
                    request.getSilo(),
                    request.getPage(),
                    request.getSize()
            );
            TradesListResponse.Builder b = TradesListResponse.newBuilder()
                    .setTotal(page.getTotal())
                    .setPage(page.getPage())
                    .setSize(page.getSize());
            page.getItems().forEach(item -> b.addItems(toTradeMessage(item)));
            return b.build();
        });
    }

    @Override
    public TradeMessage getTrade(GetTradeRequest request) {
        return call(() -> toTradeMessage(tradeService.getTrade(
                request.getPortfolioId(), request.getUserId(), request.getTradeId())));
    }

    @Override
    public TradeMessage updateTrade(UpdateTradeRequest request) {
        return call(() -> toTradeMessage(tradeService.updateTrade(
                request.getPortfolioId(), request.getUserId(), request.getTradeId(), toTradeItem(request.getItem()))));
    }

    @Override
    public PortfolioEmpty deleteTrade(DeleteTradeRequest request) {
        return call(() -> {
            tradeService.deleteTrade(request.getPortfolioId(), request.getUserId(), request.getTradeId());
            return PortfolioEmpty.newBuilder().build();
        });
    }

    @Override
    public SearchPortfolioAssetsResponse searchPortfolioAssets(SearchPortfolioAssetsRequest request) {
        return call(() -> {
            List<String> types = request.getAssetTypes().isBlank()
                    ? List.of()
                    : Arrays.asList(request.getAssetTypes().split(","));
            SearchPortfolioAssetsResponse.Builder builder = SearchPortfolioAssetsResponse.newBuilder();
            marketQuotePort.search(request.getKeyword(), types, request.getMarketScope(), request.getLimit(),
                            request.getIncludeNoQuoteIndices())
                    .forEach(hit -> builder.addItems(PortfolioAssetItem.newBuilder()
                            .setTsCode(nvl(hit.tsCode()))
                            .setName(nvl(hit.name()))
                            .setSymbolType(nvl(hit.symbolType()))
                            .setExchange(nvl(hit.exchange()))
                            .setCurrency(nvl(hit.currency()))
                            .setListStatus(nvl(hit.listStatus()))
                            .setAvailable(hit.available())
                            .build()));
            return builder.build();
        });
    }

    @Override
    public world.willfrog.alphafrogmicro.portfolio.idl.AssetDayQuoteResponse getAssetDayQuote(AssetDayQuoteRequest request) {
        return call(() -> {
            LocalDate tradeDate;
            try {
                tradeDate = LocalDate.parse(request.getTradeDate());
            } catch (java.time.format.DateTimeParseException ex) {
                throw new BizException(ResponseCode.PARAM_ERROR, "日期格式应为 yyyy-MM-dd");
            }
            MarketQuotePort.DayQuoteView quote = marketQuotePort.dayQuote(
                    request.getSymbol(), request.getSymbolType(), tradeDate);
            return world.willfrog.alphafrogmicro.portfolio.idl.AssetDayQuoteResponse.newBuilder()
                    .setIsTradingDay(quote.tradingDay())
                    .setCalendarRecordFound(quote.calendarRecordFound())
                    .setNearestTradingDate(nvl(quote.nearestTradingDate()))
                    .setHasValidQuote(quote.hasValidQuote())
                    .setOpen(toStr(quote.open()))
                    .setHigh(toStr(quote.high()))
                    .setLow(toStr(quote.low()))
                    .setClose(toStr(quote.close()))
                    .setUnitNav(toStr(quote.unitNav()))
                    .setCurrency(nvl(quote.currency()))
                    .setReasonCode(nvl(quote.reasonCode()))
                    .setMessage(nvl(quote.message()))
                    .build();
        });
    }

    @Override
    public world.willfrog.alphafrogmicro.portfolio.idl.ValuationResponse valuation(ValuationRequest request) {
        return call(() -> {
            String silo = PortfolioSiloService.normalizeOptionalSilo(request.getSilo());
            if (PortfolioConstants.SILO_MANUAL.equals(silo)) {
                ValuationService.ManualLedger ledger = valuationService.valuateManual(
                        request.getPortfolioId(), request.getUserId(), request.getDate());
                freezeSupport.attachViewHash(ledger);
                return toValuationProto(ledger.response());
            }
            return toValuationProto(valuationService.valuate(
                    request.getPortfolioId(), request.getUserId(), request.getDate(), request.getSilo()));
        });
    }

    @Override
    public world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse metrics(MetricsRequest request) {
        return call(() -> toMetricsProto(portfolioMetricsService.metrics(
                request.getPortfolioId(), request.getUserId(), request.getFrom(), request.getTo(), request.getSilo())));
    }

    @Override
    public ListPortfolioSilosResponse listPortfolioSilos(ListPortfolioSilosRequest request) {
        return call(() -> {
            ListPortfolioSilosResponse.Builder builder = ListPortfolioSilosResponse.newBuilder();
            siloService.snapshots(request.getPortfolioId(), request.getUserId(), request.getDate())
                    .forEach(snapshot -> builder.addItems(toSiloProto(snapshot)));
            return builder.build();
        });
    }

    @Override
    public CashFlowMessage createCashFlow(CreateCashFlowRequest request) {
        return call(() -> {
            CashFlowCreateRequest dto = new CashFlowCreateRequest();
            dto.setSilo(request.getSilo());
            dto.setAmount(toDecimal(request.getAmount()));
            dto.setCurrency(request.getCurrency());
            dto.setBusinessDate(request.getBusinessDate());
            dto.setNote(request.getNote());
            CashFlowResponse created = cashFlowService.createDeposit(request.getPortfolioId(), request.getUserId(), dto);
            return CashFlowMessage.newBuilder()
                    .setId(nvl(created.getId()))
                    .setPortfolioId(nvl(created.getPortfolioId()))
                    .setSilo(nvl(created.getSilo()))
                    .setDirection(nvl(created.getDirection()))
                    .setAmount(toStr(created.getAmount()))
                    .setCurrency(nvl(created.getCurrency()))
                    .setBusinessDate(nvl(created.getBusinessDate()))
                    .setTradeId(nvl(created.getTradeId()))
                    .setSource(nvl(created.getSource()))
                    .setNote(nvl(created.getNote()))
                    .setCreatedAt(created.getCreatedAt() != null ? created.getCreatedAt().toString() : "")
                    .build();
        });
    }

    @Override
    public TradesBatchCreateResponse tradesBatchCreate(TradesBatchCreateRequest request) {
        return call(() -> {
            TradeBatchCreateRequest dto = new TradeBatchCreateRequest();
            dto.setSilo(request.getSilo());
            dto.setItems(request.getItemsList().stream().map(this::toTradeItem).collect(Collectors.toList()));
            TradeBatchCreateResponse result = tradeBatchImportService.importBatch(
                    request.getPortfolioId(), request.getUserId(), dto);
            TradesBatchCreateResponse.Builder builder = TradesBatchCreateResponse.newBuilder()
                    .setBatchId(nvl(result.getBatchId()))
                    .setCashBalance(toStr(result.getCashBalance()))
                    .setNetValue(toStr(result.getNetValue()));
            if (result.getItems() != null) {
                result.getItems().forEach(item -> builder.addItems(TradeBatchItemMessage.newBuilder()
                        .setRow(item.getRow() == null ? 0 : item.getRow())
                        .setTrade(toTradeMessage(item.getTrade()))
                        .setCashAfter(toStr(item.getCashAfter()))
                        .setQuantityAfter(toStr(item.getQuantityAfter()))
                        .build()));
            }
            if (result.getPositions() != null) {
                result.getPositions().forEach(position -> builder.addPositions(toValuationPosition(position)));
            }
            return builder.build();
        });
    }

    @Override
    public ResultSnapshotMessage createResultSnapshot(CreateResultSnapshotRequest request) {
        return call(() -> toSnapshotProto(resultSnapshotService.create(new CreateResultSnapshotCommand(
                request.getPortfolioId(),
                request.getUserId(),
                emptyToNull(request.getDate()),
                emptyToNull(request.getSilo()),
                emptyToNull(request.getExpectedContentSha256()),
                emptyToNull(request.getIdempotencyKey()))), true));
    }

    @Override
    public ListResultSnapshotsResponse listResultSnapshots(ListResultSnapshotsRequest request) {
        return call(() -> {
            PageResult<ResultSnapshotResponse> page = resultSnapshotService.list(
                    request.getPortfolioId(), request.getUserId(), request.getPage(), request.getSize());
            ListResultSnapshotsResponse.Builder builder = ListResultSnapshotsResponse.newBuilder()
                    .setTotal(page.getTotal())
                    .setPage(page.getPage())
                    .setSize(page.getSize());
            if (page.getItems() != null) {
                page.getItems().forEach(item -> builder.addItems(toSnapshotProto(item, false)));
            }
            return builder.build();
        });
    }

    @Override
    public ResultSnapshotMessage getResultSnapshot(GetResultSnapshotRequest request) {
        return call(() -> toSnapshotProto(resultSnapshotService.get(
                request.getPortfolioId(), request.getUserId(), request.getSnapshotId()), true));
    }

    @Override
    public ListDisciplineRulesResponse listDisciplineRules(ListDisciplineRulesRequest request) {
        return call(() -> {
            ListDisciplineRulesResponse.Builder builder = ListDisciplineRulesResponse.newBuilder();
            disciplineRuleService.list(request.getPortfolioId(), request.getUserId())
                    .forEach(view -> builder.addItems(toRuleProto(view)));
            return builder.build();
        });
    }

    @Override
    public DisciplineRuleMessage getDisciplineRule(GetDisciplineRuleRequest request) {
        return call(() -> toRuleProto(requireRuleInPortfolio(
                request.getPortfolioId(), disciplineRuleService.get(request.getRuleId(), request.getUserId()))));
    }

    @Override
    public DisciplineRuleMessage createDisciplineRule(CreateDisciplineRuleRequest request) {
        return call(() -> toRuleProto(disciplineRuleService.create(
                request.getPortfolioId(), request.getUserId(), toSaveRequest(request))));
    }

    @Override
    public DisciplineRuleMessage updateDisciplineRule(UpdateDisciplineRuleRequest request) {
        return call(() -> {
            requireRuleInPortfolio(
                    request.getPortfolioId(), disciplineRuleService.get(request.getRuleId(), request.getUserId()));
            return toRuleProto(disciplineRuleService.update(
                    request.getRuleId(), request.getUserId(), toSaveRequest(request)));
        });
    }

    @Override
    public DisciplineRuleMessage setDisciplineRuleEnabled(SetDisciplineRuleEnabledRequest request) {
        return call(() -> {
            requireRuleInPortfolio(
                    request.getPortfolioId(), disciplineRuleService.get(request.getRuleId(), request.getUserId()));
            return toRuleProto(disciplineRuleService.setEnabled(
                    request.getRuleId(), request.getUserId(), request.getEnabled()));
        });
    }

    @Override
    public ListDisciplineRulesResponse updateDisciplineRuleRanks(UpdateDisciplineRuleRanksRequest request) {
        return call(() -> {
            Map<Long, Integer> ranks = new LinkedHashMap<>();
            for (DisciplineRuleRankItem item : request.getItemsList()) {
                ranks.put(item.getId(), item.getRank());
            }
            ListDisciplineRulesResponse.Builder builder = ListDisciplineRulesResponse.newBuilder();
            disciplineRuleService.updateRanks(request.getPortfolioId(), request.getUserId(), ranks)
                    .forEach(view -> builder.addItems(toRuleProto(view)));
            return builder.build();
        });
    }

    @Override
    public ListDisciplineRuleVersionsResponse listDisciplineRuleVersions(ListDisciplineRuleVersionsRequest request) {
        return call(() -> {
            requireRuleInPortfolio(
                    request.getPortfolioId(), disciplineRuleService.get(request.getRuleId(), request.getUserId()));
            ListDisciplineRuleVersionsResponse.Builder builder = ListDisciplineRuleVersionsResponse.newBuilder();
            disciplineRuleService.listVersions(request.getRuleId(), request.getUserId())
                    .forEach(view -> builder.addItems(toVersionProto(view)));
            return builder.build();
        });
    }

    @Override
    public DisciplineRuleVersionMessage getDisciplineRuleVersion(GetDisciplineRuleVersionRequest request) {
        return call(() -> {
            requireRuleInPortfolio(
                    request.getPortfolioId(), disciplineRuleService.get(request.getRuleId(), request.getUserId()));
            return toVersionProto(disciplineRuleService.getVersion(
                    request.getRuleId(), request.getUserId(), request.getVersionNo()));
        });
    }

    @Override
    public world.willfrog.alphafrogmicro.portfolio.idl.DisciplineCheckOnceResponse disciplineCheckOnce(
            DisciplineCheckOnceRequest request) {
        return call(() -> toCheckProto(disciplineCheckService.checkOnce(
                request.getPortfolioId(), request.getUserId())));
    }

    @Override
    public ListDisciplineTriggerEventsResponse listDisciplineTriggerEvents(
            ListDisciplineTriggerEventsRequest request) {
        return call(() -> {
            PageResult<world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo> page =
                    disciplineCheckService.listTriggerEvents(
                            request.getPortfolioId(), request.getUserId(), request.getPage(), request.getSize());
            ListDisciplineTriggerEventsResponse.Builder builder = ListDisciplineTriggerEventsResponse.newBuilder()
                    .setTotal(page.getTotal())
                    .setPage(page.getPage())
                    .setSize(page.getSize());
            if (page.getItems() != null) {
                for (world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo event : page.getItems()) {
                    builder.addItems(toTriggerEventMessage(DisciplineRuleApiMapper.toEvent(event)));
                }
            }
            return builder.build();
        });
    }

    private SaveRequest toSaveRequest(CreateDisciplineRuleRequest request) {
        List<TargetInput> targets = new ArrayList<>();
        for (DisciplineRuleTargetInput item : request.getTargetsList()) {
            targets.add(new TargetInput(
                    emptyToNull(item.getSymbol()),
                    emptyToNull(item.getSymbolType()),
                    toDecimal(item.getTargetWeight()),
                    emptyToNull(item.getTargetGroup())));
        }
        return new SaveRequest(
                emptyToNull(request.getName()),
                emptyToNull(request.getDescription()),
                emptyToNull(request.getRuleJson()),
                request.hasRank() ? request.getRank() : null,
                request.hasEnabled() ? request.getEnabled() : null,
                targets);
    }

    private SaveRequest toSaveRequest(UpdateDisciplineRuleRequest request) {
        List<TargetInput> targets = new ArrayList<>();
        for (DisciplineRuleTargetInput item : request.getTargetsList()) {
            targets.add(new TargetInput(
                    emptyToNull(item.getSymbol()),
                    emptyToNull(item.getSymbolType()),
                    toDecimal(item.getTargetWeight()),
                    emptyToNull(item.getTargetGroup())));
        }
        return new SaveRequest(
                emptyToNull(request.getName()),
                emptyToNull(request.getDescription()),
                emptyToNull(request.getRuleJson()),
                null,
                request.hasEnabled() ? request.getEnabled() : null,
                targets);
    }

    private RuleView requireRuleInPortfolio(long portfolioId, RuleView view) {
        if (view == null || view.portfolioId() == null || view.portfolioId() != portfolioId) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }
        return view;
    }

    private DisciplineRuleMessage toRuleProto(RuleView view) {
        DisciplineRuleResponse dto = DisciplineRuleApiMapper.toResponse(view);
        DisciplineRuleMessage.Builder builder = DisciplineRuleMessage.newBuilder()
                .setId(nvl(dto.getId()))
                .setPortfolioId(nvl(dto.getPortfolioId()))
                .setSiloId(nvl(dto.getSiloId()))
                .setUserId(nvl(dto.getUserId()))
                .setName(nvl(dto.getName()))
                .setDescription(nvl(dto.getDescription()))
                .setRuleJson(nvl(dto.getRuleJson()))
                .setRank(dto.getRank() == null ? 0 : dto.getRank())
                .setEnabled(Boolean.TRUE.equals(dto.getEnabled()))
                .setCurrentVersionId(nvl(dto.getCurrentVersionId()))
                .setCreatedAt(dto.getCreatedAt() != null ? dto.getCreatedAt().toString() : "")
                .setUpdatedAt(dto.getUpdatedAt() != null ? dto.getUpdatedAt().toString() : "");
        if (dto.getTargets() != null) {
            for (DisciplineRuleTargetResponse target : dto.getTargets()) {
                builder.addTargets(DisciplineRuleTargetMessage.newBuilder()
                        .setId(nvl(target.getId()))
                        .setSymbol(nvl(target.getSymbol()))
                        .setSymbolType(nvl(target.getSymbolType()))
                        .setTargetWeight(toStr(target.getTargetWeight()))
                        .setTargetGroup(nvl(target.getTargetGroup()))
                        .build());
            }
        }
        return builder.build();
    }

    private DisciplineRuleVersionMessage toVersionProto(VersionView view) {
        DisciplineRuleVersionResponse dto = DisciplineRuleApiMapper.toVersion(view);
        return DisciplineRuleVersionMessage.newBuilder()
                .setId(nvl(dto.getId()))
                .setStrategyId(nvl(dto.getStrategyId()))
                .setVersionNo(dto.getVersionNo() == null ? 0 : dto.getVersionNo())
                .setSnapshotJson(nvl(dto.getSnapshotJson()))
                .setCreatedAt(dto.getCreatedAt() != null ? dto.getCreatedAt().toString() : "")
                .build();
    }

    private world.willfrog.alphafrogmicro.portfolio.idl.DisciplineCheckOnceResponse toCheckProto(
            DisciplineCheckResult result) {
        world.willfrog.alphafrogmicro.portfolioservice.dto.DisciplineCheckOnceResponse dto =
                DisciplineRuleApiMapper.toCheckResponse(result);
        world.willfrog.alphafrogmicro.portfolio.idl.DisciplineCheckOnceResponse.Builder builder =
                world.willfrog.alphafrogmicro.portfolio.idl.DisciplineCheckOnceResponse.newBuilder()
                        .setCheckBatchId(nvl(dto.getCheckBatchId()));
        if (dto.getEvents() != null) {
            for (DisciplineTriggerEventResponse event : dto.getEvents()) {
                builder.addEvents(toTriggerEventMessage(event));
            }
        }
        if (dto.getAfter() != null) {
            builder.setAfter(toSiloProto(dto.getAfter()));
        }
        return builder.build();
    }

    private DisciplineTriggerEventMessage toTriggerEventMessage(DisciplineTriggerEventResponse event) {
        return DisciplineTriggerEventMessage.newBuilder()
                .setId(nvl(event.getId()))
                .setCheckBatchId(nvl(event.getCheckBatchId()))
                .setPortfolioId(nvl(event.getPortfolioId()))
                .setSiloId(nvl(event.getSiloId()))
                .setStrategyId(nvl(event.getStrategyId()))
                .setRuleVersionId(nvl(event.getRuleVersionId()))
                .setRank(event.getRank() == null ? 0 : event.getRank())
                .setCheckedAt(event.getCheckedAt() != null ? event.getCheckedAt().toString() : "")
                .setTriggerMode(nvl(event.getTriggerMode()))
                .setFired(Boolean.TRUE.equals(event.getFired()))
                .setTargetGroupUsed(nvl(event.getTargetGroupUsed()))
                .setReasonCode(nvl(event.getReasonCode()))
                .setReasonText(nvl(event.getReasonText()))
                .setPriceStatus(nvl(event.getPriceStatus()))
                .setTargetWeightsJson(nvl(event.getTargetWeightsJson()))
                .setOrderSummaryJson(nvl(event.getOrderSummaryJson()))
                .setRuleSnapshotJson(nvl(event.getRuleSnapshotJson()))
                .build();
    }

    private String emptyToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }

    private SiloMessage toSiloProto(SiloSnapshot snapshot) {
        SiloMessage.Builder builder = SiloMessage.newBuilder()
                .setPortfolioId(nvl(snapshot.getPortfolioId()))
                .setSilo(nvl(snapshot.getSilo()))
                .setCurrency(nvl(snapshot.getCurrency()))
                .setCashBalance(toStr(snapshot.getCashBalance()))
                .setMarketValue(toStr(snapshot.getMarketValue()))
                .setNetValue(toStr(snapshot.getNetValue()))
                .setValuationDate(nvl(snapshot.getValuationDate()))
                .setMultiCurrencyMixed(Boolean.TRUE.equals(snapshot.getMultiCurrencyMixed()));
        if (snapshot.getCurrencyTotals() != null) {
            snapshot.getCurrencyTotals().forEach(total -> builder.addCurrencyTotals(toCurrencyTotal(total)));
        }
        if (snapshot.getPositions() != null) {
            snapshot.getPositions().forEach(position -> builder.addPositions(toValuationPosition(position)));
        }
        return builder.build();
    }

    private CurrencyValuationTotal toCurrencyTotal(world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse.CurrencyTotal total) {
        return CurrencyValuationTotal.newBuilder()
                .setCurrency(nvl(total.getCurrency()))
                .setTotalMarketValue(toStr(total.getTotalMarketValue()))
                .setTotalCost(toStr(total.getTotalCost()))
                .setUnrealizedPnl(toStr(total.getUnrealizedPnl()))
                .setUnrealizedPnlPct(toStr(total.getUnrealizedPnlPct()))
                .setCashBalance(toStr(total.getCashBalance()))
                .setNetValue(toStr(total.getNetValue()))
                .build();
    }

    private ValuationPositionMessage toValuationPosition(world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse.ValuationPosition position) {
        return ValuationPositionMessage.newBuilder()
                .setSilo(nvl(position.getSilo()))
                .setSymbol(nvl(position.getSymbol()))
                .setSymbolName(nvl(position.getSymbolName()))
                .setSymbolType(nvl(position.getSymbolType()))
                .setCurrency(nvl(position.getCurrency()))
                .setQuantity(toStr(position.getQuantity()))
                .setAvgCost(toStr(position.getAvgCost()))
                .setLastPrice(toStr(position.getLastPrice()))
                .setPriceDate(nvl(position.getPriceDate()))
                .setPriceStatus(nvl(position.getPriceStatus()))
                .setMarketValue(toStr(position.getMarketValue()))
                .setUnrealizedPnl(toStr(position.getUnrealizedPnl()))
                .setUnrealizedPnlPct(toStr(position.getUnrealizedPnlPct()))
                .build();
    }

    private PortfolioMessage toProto(PortfolioResponse resp) {
        PortfolioMessage.Builder b = PortfolioMessage.newBuilder()
                .setId(resp.getId())
                .setUserId(nvl(resp.getUserId()))
                .setName(nvl(resp.getName()))
                .setVisibility(nvl(resp.getVisibility()))
                .setStatus(nvl(resp.getStatus()))
                .setTimezone(nvl(resp.getTimezone()))
                .setPortfolioType(nvl(resp.getPortfolioType()))
                .setBaseCurrency(nvl(resp.getBaseCurrency()))
                .setBenchmarkSymbol(nvl(resp.getBenchmarkSymbol()))
                .setCreatedAt(resp.getCreatedAt() != null ? resp.getCreatedAt().toString() : "")
                .setUpdatedAt(resp.getUpdatedAt() != null ? resp.getUpdatedAt().toString() : "");
        if (resp.getTags() != null) {
            b.addAllTags(resp.getTags());
        }
        return b.build();
    }

    private HoldingsListResponse toHoldingsProto(List<HoldingResponse> list) {
        HoldingsListResponse.Builder b = HoldingsListResponse.newBuilder();
        list.forEach(h -> b.addItems(
                HoldingMessage.newBuilder()
                        .setSilo(nvl(h.getSilo()))
                        .setId(nvl(h.getId()))
                        .setPortfolioId(nvl(h.getPortfolioId()))
                        .setSymbol(nvl(h.getSymbol()))
                        .setSymbolType(nvl(h.getSymbolType()))
                        .setExchange(nvl(h.getExchange()))
                        .setPositionSide(nvl(h.getPositionSide()))
                        .setQuantity(toStr(h.getQuantity()))
                        .setAvgCost(toStr(h.getAvgCost()))
                        .setCurrency(nvl(h.getCurrency()))
                        .setUpdatedAt(h.getUpdatedAt() != null ? h.getUpdatedAt().toString() : "")
                        .build()
        ));
        return b.build();
    }

    private HoldingUpsertItem toHoldingItem(HoldingMessage msg) {
        HoldingUpsertItem item = new HoldingUpsertItem();
        item.setSymbol(msg.getSymbol());
        item.setSymbolType(msg.getSymbolType());
        item.setExchange(msg.getExchange());
        item.setPositionSide(msg.getPositionSide());
        item.setQuantity(toDecimal(msg.getQuantity()));
        item.setAvgCost(toDecimal(msg.getAvgCost()));
        return item;
    }

    private TradeCreateItem toTradeItem(TradeMessage msg) {
        TradeCreateItem item = new TradeCreateItem();
        item.setSymbol(msg.getSymbol());
        item.setSymbolType(msg.getSymbolType());
        item.setEventType(msg.getEventType());
        item.setQuantity(toDecimal(msg.getQuantity()));
        item.setPrice(toDecimal(msg.getPrice()));
        item.setFee(toDecimal(msg.getFee()));
        item.setSlippage(toDecimal(msg.getSlippage()));
        item.setTradeDate(msg.getTradeDate());
        item.setTradeTime(parseTime(msg.getTradeTime()));
        item.setSettleDate(parseTime(msg.getSettleDate()));
        item.setNote(msg.getNote());
        item.setPayloadJson(msg.getPayloadJson());
        item.setSilo(msg.getSilo());
        return item;
    }

    private TradeMessage toTradeMessage(TradeResponse resp) {
        TradeMessage.Builder builder = TradeMessage.newBuilder()
                .setSilo(nvl(resp.getSilo()))
                .setId(nvl(resp.getId()))
                .setPortfolioId(nvl(resp.getPortfolioId()))
                .setSymbol(nvl(resp.getSymbol()))
                .setSymbolType(nvl(resp.getSymbolType()))
                .setCurrency(nvl(resp.getCurrency()))
                .setEventType(nvl(resp.getEventType()))
                .setQuantity(toStr(resp.getQuantity()))
                .setPrice(toStr(resp.getPrice()))
                .setFee(toStr(resp.getFee()))
                .setSlippage(toStr(resp.getSlippage()))
                .setTradeDate(nvl(resp.getTradeDate()))
                .setTradeTime(resp.getTradeTime() != null ? resp.getTradeTime().toString() : "")
                .setSettleDate(resp.getSettleDate() != null ? resp.getSettleDate().toString() : "")
                .setNote(nvl(resp.getNote()));
        // 自动补记的入金只随保存接口的返回带；没有补记时整段不设，网站网关据此返回空。
        if (resp.getAutoDeposit() != null) {
            builder.setAutoDeposit(AutoDepositMessage.newBuilder()
                    .setAmount(toStr(resp.getAutoDeposit().getAmount()))
                    .setCurrency(nvl(resp.getAutoDeposit().getCurrency()))
                    .setFlowId(nvl(resp.getAutoDeposit().getFlowId()))
                    .build());
        }
        return builder.build();
    }

    private String toStr(BigDecimal d) {
        return d == null ? "" : d.toPlainString();
    }

    private BigDecimal toDecimal(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        return new BigDecimal(s);
    }

    private OffsetDateTime parseTime(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        return OffsetDateTime.parse(s);
    }

    private String nvl(String s) {
        return s == null ? "" : s;
    }

    private long nvl(Long v) {
        return v == null ? 0L : v;
    }

    private <T> T call(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (ResultSnapshotException ex) {
            throw new RpcException(RpcException.BIZ_EXCEPTION,
                    PortfolioRpcMarkers.formatBizPayload(ex.getCode().getCode(), ex.getErrorCode(), ex.getMessage()));
        } catch (BizException ex) {
            // 前缀定义在 PortfolioRpcMarkers.BIZ_PREFIX，网关 handleRpcError 按同一常量解析。
            throw new RpcException(RpcException.BIZ_EXCEPTION,
                    PortfolioRpcMarkers.formatBizPayload(ex.getCode().getCode(), ex.getMessage()));
        }
    }

    private world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse toMetricsProto(
            world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse dto) {
        world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse.Builder builder =
                world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse.newBuilder()
                        .setReturnPct(nvl(dto.getReturnPct()))
                        .setVolatility(nvl(dto.getVolatility()))
                        .setMaxDrawdown(nvl(dto.getMaxDrawdown()))
                        .setCashRatio(nvl(dto.getCashRatio()))
                        .setPositionRatio(nvl(dto.getPositionRatio()))
                        .setDaysSinceLastRebalance(nvl(dto.getDaysSinceLastRebalance()))
                        .setNote(nvl(dto.getNote()))
                        .setBeginNetValue(nvl(dto.getBeginNetValue()))
                        .setEndNetValue(nvl(dto.getEndNetValue()))
                        .setProfit(nvl(dto.getProfit()))
                        .setFrom(nvl(dto.getFromDate()))
                        .setTo(nvl(dto.getToDate()));
        if (dto.getFieldReasons() != null) {
            builder.putAllFieldReasons(dto.getFieldReasons());
        }
        return builder.build();
    }

    private world.willfrog.alphafrogmicro.portfolio.idl.ValuationResponse toValuationProto(
            world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse dto) {
        boolean mixed = Boolean.TRUE.equals(dto.getMultiCurrencyMixed());
        world.willfrog.alphafrogmicro.portfolio.idl.ValuationResponse.Builder builder =
                world.willfrog.alphafrogmicro.portfolio.idl.ValuationResponse.newBuilder()
                        .setValuationDate(nvl(dto.getValuationDate()))
                        .setMultiCurrencyMixed(mixed)
                        .setCurrency(nvl(dto.getCurrency()))
                        .setTotalValue(mixed ? "" : toStr(dto.getTotalValue()))
                        .setPnlAbs(mixed ? "" : toStr(dto.getPnlAbs()))
                        .setPnlPct(mixed ? "" : toStr(dto.getPnlPct()))
                        .setSilo(nvl(dto.getSilo()))
                        .setCashBalance(mixed ? "" : toStr(dto.getCashBalance()))
                        .setNetValue(mixed ? "" : toStr(dto.getNetValue()));
        if (dto.getCurrencyTotals() != null) {
            dto.getCurrencyTotals().forEach(total -> builder.addCurrencyTotals(toCurrencyTotal(total)));
        }
        if (dto.getPositions() != null) {
            dto.getPositions().forEach(position -> builder.addPositions(toValuationPosition(position)));
        }
        if (dto.getViewContentSha256() != null && !dto.getViewContentSha256().isBlank()) {
            builder.setViewContentSha256(dto.getViewContentSha256());
        }
        return builder.build();
    }

    private ResultSnapshotMessage toSnapshotProto(ResultSnapshotResponse dto, boolean includeContent) {
        ResultSnapshotMessage.Builder builder = ResultSnapshotMessage.newBuilder()
                .setId(nvl(dto.getId()))
                .setPortfolioId(nvl(dto.getPortfolioId()))
                .setResultNo(nvl(dto.getResultNo()))
                .setStatus(nvl(dto.getStatus()))
                .setVersionSeq(dto.getVersionSeq() == null ? 0 : dto.getVersionSeq())
                .setPortfolioVersion(dto.getPortfolioVersion() == null ? 0 : dto.getPortfolioVersion())
                .setDataCutoffAt(nvl(dto.getDataCutoffAt()))
                .setContentSha256(nvl(dto.getContentSha256()))
                .setCreatedAt(dto.getCreatedAt() == null ? "" : dto.getCreatedAt().toString())
                .setPortfolioInputHash(nvl(dto.getPortfolioInputHash()))
                .setIntegrityOk(Boolean.TRUE.equals(dto.getIntegrityOk()))
                .setSilo(nvl(dto.getSilo()));
        if (includeContent) {
            builder.setContentCanonical(nvl(dto.getContentCanonical()));
        }
        return builder.build();
    }
}

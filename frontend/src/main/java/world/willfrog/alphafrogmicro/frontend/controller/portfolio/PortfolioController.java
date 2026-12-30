package world.willfrog.alphafrogmicro.frontend.controller.portfolio;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.common.dto.compact.CompactApiResponse;
import world.willfrog.alphafrogmicro.common.dto.compact.CompactMeta;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.utils.compact.CompactJsonConverter;
import world.willfrog.alphafrogmicro.portfolio.idl.ArchivePortfolioRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.AssetDayQuoteRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.CashFlowMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.CreateCashFlowRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.CreatePortfolioRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.DeleteTradeRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.GetPortfolioRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.GetTradeRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.HoldingMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.HoldingsBulkUpsertRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.HoldingsListRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.HoldingsListResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.MetricsRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioAssetItem;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioDubboService;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.SiloMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.SearchPortfolioAssetsRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.SearchPortfolioAssetsResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.TradeMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesCreateRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.TradeBatchItemMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesBatchCreateRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesBatchCreateResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesCreateResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesListRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.TradesListResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdatePortfolioRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdateTradeRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.CreateResultSnapshotRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.GetResultSnapshotRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListResultSnapshotsRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.ListResultSnapshotsResponse;
import world.willfrog.alphafrogmicro.portfolio.idl.ResultSnapshotMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.ValuationPositionMessage;
import world.willfrog.alphafrogmicro.portfolio.idl.ValuationRequest;
import world.willfrog.alphafrogmicro.portfolioservice.PortfolioRpcMarkers;
import world.willfrog.alphafrogmicro.portfolioservice.dto.AssetDayQuoteResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.AssetSearchHit;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingUpsertItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.HoldingUpsertRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PortfolioCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PortfolioResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PortfolioUpdateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchItemResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeAutoDeposit;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ResultSnapshotCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ResultSnapshotResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.frontend.portfolio.ResultSnapshotIntegrity;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/portfolios")
@RequiredArgsConstructor
@Slf4j
public class PortfolioController {
    private static final ObjectMapper SNAPSHOT_MAPPER = new ObjectMapper();

    @DubboReference(timeout = 30000)
    private PortfolioDubboService portfolioDubboService;

    private final AuthService authService;

    @PostMapping
    public ResponseWrapper<PortfolioResponse> create(Authentication authentication,
                                                     @RequestBody PortfolioCreateRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            PortfolioMessage response = portfolioDubboService.createPortfolio(toCreateRequest(userId, request));
            return ResponseWrapper.success(toPortfolioResponse(response));
        } catch (RpcException e) {
            return handleRpcError(e, "创建组合");
        } catch (Exception e) {
            return handleError(e, "创建组合");
        }
    }

    @GetMapping
    public ResponseWrapper<?> list(Authentication authentication,
                                   @RequestParam(value = "status", required = false) String status,
                                   @RequestParam(value = "keyword", required = false) String keyword,
                                   @RequestParam(value = "page", defaultValue = "1") int page,
                                   @RequestParam(value = "size", defaultValue = "20") int size,
                                   @RequestParam(value = "format", required = false, defaultValue = "compact") String format) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListPortfolioRequest req = ListPortfolioRequest.newBuilder()
                    .setUserId(userId)
                    .setStatus(nvl(status))
                    .setKeyword(nvl(keyword))
                    .setPage(page)
                    .setSize(size)
                    .build();
            ListPortfolioResponse response = portfolioDubboService.listPortfolio(req);
            if (isCompact(format)) {
                CompactMeta meta = CompactJsonConverter.extractPageMetaFromResponse(response, response.getPage(), response.getSize());
                CompactApiResponse compact = CompactJsonConverter.convert(response, null, meta);
                return ResponseWrapper.success(compact);
            }
            return ResponseWrapper.success(toPortfolioPage(response));
        } catch (RpcException e) {
            return handleRpcError(e, "查询组合列表");
        } catch (Exception e) {
            return handleError(e, "查询组合列表");
        }
    }

    @GetMapping("/{id}")
    public ResponseWrapper<PortfolioResponse> getById(Authentication authentication,
                                                      @PathVariable("id") Long id) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            GetPortfolioRequest req = GetPortfolioRequest.newBuilder()
                    .setUserId(userId)
                    .setId(id)
                    .build();
            PortfolioMessage response = portfolioDubboService.getPortfolio(req);
            return ResponseWrapper.success(toPortfolioResponse(response));
        } catch (RpcException e) {
            return handleRpcError(e, "查询组合");
        } catch (Exception e) {
            return handleError(e, "查询组合");
        }
    }

    @PatchMapping("/{id}")
    public ResponseWrapper<PortfolioResponse> update(Authentication authentication,
                                                     @PathVariable("id") Long id,
                                                     @RequestBody PortfolioUpdateRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            UpdatePortfolioRequest req = toUpdateRequest(userId, id, request);
            PortfolioMessage response = portfolioDubboService.updatePortfolio(req);
            return ResponseWrapper.success(toPortfolioResponse(response));
        } catch (RpcException e) {
            return handleRpcError(e, "更新组合");
        } catch (Exception e) {
            return handleError(e, "更新组合");
        }
    }

    @DeleteMapping("/{id}")
    public ResponseWrapper<Void> archive(Authentication authentication,
                                         @PathVariable("id") Long id) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ArchivePortfolioRequest req = ArchivePortfolioRequest.newBuilder()
                    .setUserId(userId)
                    .setId(id)
                    .build();
            portfolioDubboService.archivePortfolio(req);
            return ResponseWrapper.success(null);
        } catch (RpcException e) {
            return handleRpcError(e, "归档组合");
        } catch (Exception e) {
            return handleError(e, "归档组合");
        }
    }

    @PostMapping("/{id}/holdings:bulk-upsert")
    public ResponseWrapper<List<HoldingResponse>> upsertHoldings(Authentication authentication,
                                                                 @PathVariable("id") Long portfolioId,
                                                                 @RequestBody HoldingUpsertRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            HoldingsBulkUpsertRequest req = toHoldingsUpsertRequest(userId, portfolioId, request);
            HoldingsListResponse response = portfolioDubboService.holdingsBulkUpsert(req);
            return ResponseWrapper.success(toHoldingList(response));
        } catch (RpcException e) {
            return handleRpcError(e, "更新持仓");
        } catch (Exception e) {
            return handleError(e, "更新持仓");
        }
    }

    @GetMapping("/{id}/holdings")
    public ResponseWrapper<?> listHoldings(Authentication authentication,
                                           @PathVariable("id") Long portfolioId,
                                           @RequestParam(value = "silo", required = false) String silo,
                                           @RequestParam(value = "format", required = false, defaultValue = "compact") String format) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            HoldingsListRequest req = HoldingsListRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setSilo(nvl(silo))
                    .build();
            HoldingsListResponse response = portfolioDubboService.holdingsList(req);
            if (isCompact(format)) {
                CompactApiResponse compact = CompactJsonConverter.convert(response, null, null);
                return ResponseWrapper.success(compact);
            }
            return ResponseWrapper.success(toHoldingList(response));
        } catch (RpcException e) {
            return handleRpcError(e, "查询持仓");
        } catch (Exception e) {
            return handleError(e, "查询持仓");
        }
    }

    @GetMapping("/assets/search")
    public ResponseWrapper<List<AssetSearchHit>> searchAssets(Authentication authentication,
                                                              @RequestParam("keyword") String keyword,
                                                              @RequestParam(value = "assetTypes", required = false) String assetTypes,
                                                              @RequestParam(value = "marketScope", required = false, defaultValue = "all") String marketScope,
                                                              @RequestParam(value = "limit", defaultValue = "20") int limit,
                                                              @RequestParam(value = "includeNoQuoteIndices", defaultValue = "false") boolean includeNoQuoteIndices) {
        if (resolveUserId(authentication) == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            SearchPortfolioAssetsResponse response = portfolioDubboService.searchPortfolioAssets(
                    SearchPortfolioAssetsRequest.newBuilder()
                            .setKeyword(nvl(keyword))
                            .setAssetTypes(nvl(assetTypes))
                            .setMarketScope(nvl(marketScope))
                            .setLimit(limit)
                            .setIncludeNoQuoteIndices(includeNoQuoteIndices)
                            .build());
            List<AssetSearchHit> hits = new ArrayList<>();
            for (PortfolioAssetItem item : response.getItemsList()) {
                hits.add(AssetSearchHit.builder()
                        .tsCode(emptyToNull(item.getTsCode()))
                        .name(emptyToNull(item.getName()))
                        .symbolType(emptyToNull(item.getSymbolType()))
                        .exchange(emptyToNull(item.getExchange()))
                        .currency(emptyToNull(item.getCurrency()))
                        .listStatus(emptyToNull(item.getListStatus()))
                        .available(item.getAvailable())
                        .build());
            }
            return ResponseWrapper.success(hits);
        } catch (RpcException e) {
            return handleRpcError(e, "搜索可记账资产");
        } catch (Exception e) {
            return handleError(e, "搜索可记账资产");
        }
    }

    @GetMapping("/assets/day-quote")
    public ResponseWrapper<AssetDayQuoteResponse> dayQuote(Authentication authentication,
                                                           @RequestParam("symbol") String symbol,
                                                           @RequestParam("symbolType") String symbolType,
                                                           @RequestParam("tradeDate") String tradeDate) {
        if (resolveUserId(authentication) == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            world.willfrog.alphafrogmicro.portfolio.idl.AssetDayQuoteResponse response =
                    portfolioDubboService.getAssetDayQuote(AssetDayQuoteRequest.newBuilder()
                            .setSymbol(nvl(symbol))
                            .setSymbolType(nvl(symbolType))
                            .setTradeDate(nvl(tradeDate))
                            .build());
            return ResponseWrapper.success(AssetDayQuoteResponse.builder()
                    .tradingDay(response.getIsTradingDay())
                    .calendarRecordFound(response.getCalendarRecordFound())
                    .nearestTradingDate(emptyToNull(response.getNearestTradingDate()))
                    .hasValidQuote(response.getHasValidQuote())
                    .open(toDecimal(response.getOpen()))
                    .high(toDecimal(response.getHigh()))
                    .low(toDecimal(response.getLow()))
                    .close(toDecimal(response.getClose()))
                    .unitNav(toDecimal(response.getUnitNav()))
                    .currency(emptyToNull(response.getCurrency()))
                    .reasonCode(emptyToNull(response.getReasonCode()))
                    .message(emptyToNull(response.getMessage()))
                    .build());
        } catch (RpcException e) {
            return handleRpcError(e, "查询参考行情");
        } catch (Exception e) {
            return handleError(e, "查询参考行情");
        }
    }

    @PostMapping("/{id}/trades")
    public ResponseWrapper<List<TradeResponse>> createTrades(Authentication authentication,
                                              @PathVariable("id") Long portfolioId,
                                              @RequestBody TradeCreateRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (request.getItems() == null || request.getItems().isEmpty()) {
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "items 不能为空");
        }
        try {
            TradesCreateRequest req = toTradesCreateRequest(userId, portfolioId, request);
            TradesCreateResponse response = portfolioDubboService.tradesCreate(req);
            List<TradeResponse> created = new ArrayList<>();
            for (TradeMessage message : response.getItemsList()) {
                created.add(toTradeResponse(message));
            }
            return ResponseWrapper.success(created);
        } catch (RpcException e) {
            return handleRpcError(e, "新增交易流水");
        } catch (Exception e) {
            return handleError(e, "新增交易流水");
        }
    }

    /** 两个分仓各自的现金、持仓市值、净值与持仓明细（可选日期）。 */
    @GetMapping("/{id}/silos")
    public ResponseWrapper<?> listSilos(Authentication authentication,
                                        @PathVariable("id") Long portfolioId,
                                        @RequestParam(value = "date", required = false) String date,
                                        @RequestParam(value = "format", required = false, defaultValue = "compact") String format) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListPortfolioSilosResponse response = portfolioDubboService.listPortfolioSilos(ListPortfolioSilosRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setDate(nvl(date))
                    .build());
            if (isCompact(format)) {
                return ResponseWrapper.success(CompactJsonConverter.convert(response, null, null));
            }
            return ResponseWrapper.success(toSiloSnapshots(response));
        } catch (RpcException e) {
            return handleRpcError(e, "查询分仓");
        } catch (Exception e) {
            return handleError(e, "查询分仓");
        }
    }

    /** 新增资金：必须指定分仓，这一版只收入金。 */
    @PostMapping("/{id}/cash-flows")
    public ResponseWrapper<CashFlowResponse> createCashFlow(Authentication authentication,
                                                            @PathVariable("id") Long portfolioId,
                                                            @RequestBody CashFlowCreateRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            CreateCashFlowRequest req = CreateCashFlowRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setSilo(nvl(request.getSilo()))
                    .setAmount(toStr(request.getAmount()))
                    .setCurrency(nvl(request.getCurrency()))
                    .setBusinessDate(nvl(request.getBusinessDate()))
                    .setNote(nvl(request.getNote()))
                    .build();
            return ResponseWrapper.success(toCashFlowResponse(portfolioDubboService.createCashFlow(req)));
        } catch (RpcException e) {
            return handleRpcError(e, "新增资金");
        } catch (Exception e) {
            return handleError(e, "新增资金");
        }
    }

    /** 手动分仓一次补录多笔历史操作：整批校验，有一笔不通过就整批不入账并逐笔报错。 */
    @PostMapping("/{id}/trades:batch")
    public ResponseWrapper<TradeBatchCreateResponse> importTradesBatch(Authentication authentication,
                                                                      @PathVariable("id") Long portfolioId,
                                                                      @RequestBody world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        if (request.getItems() == null || request.getItems().isEmpty()) {
            return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "请填写至少一笔交易");
        }
        try {
            TradesBatchCreateRequest.Builder builder = TradesBatchCreateRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setSilo(nvl(request.getSilo()));
            for (TradeCreateItem item : request.getItems()) {
                builder.addItems(toTradeMessage(item));
            }
            TradesBatchCreateResponse response = portfolioDubboService.tradesBatchCreate(builder.build());
            List<TradeBatchItemResult> items = new ArrayList<>();
            for (TradeBatchItemMessage item : response.getItemsList()) {
                items.add(TradeBatchItemResult.builder()
                        .row(item.getRow())
                        .trade(toTradeResponse(item.getTrade()))
                        .cashAfter(toDecimal(item.getCashAfter()))
                        .quantityAfter(toDecimal(item.getQuantityAfter()))
                        .build());
            }
            return ResponseWrapper.success(TradeBatchCreateResponse.builder()
                    .batchId(emptyToNull(response.getBatchId()))
                    .items(items)
                    .cashBalance(toDecimal(response.getCashBalance()))
                    .netValue(toDecimal(response.getNetValue()))
                    .positions(toValuationPositions(response.getPositionsList()))
                    .build());
        } catch (RpcException e) {
            return handleRpcError(e, "批量录入");
        } catch (Exception e) {
            return handleError(e, "批量录入");
        }
    }

    @GetMapping("/{id}/trades")
    public ResponseWrapper<?> listTrades(Authentication authentication,
                                         @PathVariable("id") Long portfolioId,
                                         @RequestParam(value = "from", required = false) String from,
                                         @RequestParam(value = "to", required = false) String to,
                                         @RequestParam(value = "event_type", required = false) String eventType,
                                         @RequestParam(value = "symbol", required = false) String symbol,
                                         @RequestParam(value = "silo", required = false) String silo,
                                         @RequestParam(value = "page", defaultValue = "1") int page,
                                         @RequestParam(value = "size", defaultValue = "20") int size,
                                         @RequestParam(value = "format", required = false, defaultValue = "compact") String format) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            TradesListRequest req = TradesListRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setFrom(nvl(from))
                    .setTo(nvl(to))
                    .setEventType(nvl(eventType))
                    .setSymbol(nvl(symbol))
                    .setSilo(nvl(silo))
                    .setPage(page)
                    .setSize(size)
                    .build();
            TradesListResponse response = portfolioDubboService.tradesList(req);
            if (isCompact(format)) {
                CompactMeta meta = CompactJsonConverter.extractPageMetaFromResponse(response, response.getPage(), response.getSize());
                CompactApiResponse compact = CompactJsonConverter.convert(response, null, meta);
                return ResponseWrapper.success(compact);
            }
            return ResponseWrapper.success(toTradePage(response));
        } catch (RpcException e) {
            return handleRpcError(e, "查询交易流水");
        } catch (Exception e) {
            return handleError(e, "查询交易流水");
        }
    }

    @GetMapping("/{id}/trades/{tradeId}")
    public ResponseWrapper<TradeResponse> getTrade(Authentication authentication,
                                                   @PathVariable("id") Long portfolioId,
                                                   @PathVariable("tradeId") Long tradeId) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            TradeMessage response = portfolioDubboService.getTrade(GetTradeRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setTradeId(tradeId)
                    .build());
            return ResponseWrapper.success(toTradeResponse(response));
        } catch (RpcException e) {
            return handleRpcError(e, "查询交易明细");
        } catch (Exception e) {
            return handleError(e, "查询交易明细");
        }
    }

    @PatchMapping("/{id}/trades/{tradeId}")
    public ResponseWrapper<TradeResponse> updateTrade(Authentication authentication,
                                                      @PathVariable("id") Long portfolioId,
                                                      @PathVariable("tradeId") Long tradeId,
                                                      @RequestBody TradeCreateItem item) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            TradeMessage response = portfolioDubboService.updateTrade(UpdateTradeRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setTradeId(tradeId)
                    .setItem(toTradeMessage(item))
                    .build());
            return ResponseWrapper.success(toTradeResponse(response));
        } catch (RpcException e) {
            return handleRpcError(e, "修改交易");
        } catch (Exception e) {
            return handleError(e, "修改交易");
        }
    }

    @DeleteMapping("/{id}/trades/{tradeId}")
    public ResponseWrapper<Void> deleteTrade(Authentication authentication,
                                             @PathVariable("id") Long portfolioId,
                                             @PathVariable("tradeId") Long tradeId) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            portfolioDubboService.deleteTrade(DeleteTradeRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setTradeId(tradeId)
                    .build());
            return ResponseWrapper.success(null);
        } catch (RpcException e) {
            return handleRpcError(e, "删除交易");
        } catch (Exception e) {
            return handleError(e, "删除交易");
        }
    }

    @GetMapping("/{id}/valuation")
    public ResponseWrapper<ValuationResponse> valuation(Authentication authentication,
                                                        @PathVariable("id") Long portfolioId,
                                                        @RequestParam(value = "date", required = false) String date,
                                                        @RequestParam(value = "silo", required = false) String silo) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ValuationRequest req = ValuationRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setDate(nvl(date))
                    .setSilo(nvl(silo))
                    .build();
            world.willfrog.alphafrogmicro.portfolio.idl.ValuationResponse response = portfolioDubboService.valuation(req);
            return ResponseWrapper.success(toValuationResponse(response, silo));
        } catch (RpcException e) {
            return handleRpcError(e, "估值");
        } catch (Exception e) {
            return handleError(e, "估值");
        }
    }

    @GetMapping("/{id}/metrics")
    public ResponseWrapper<MetricsResponse> metrics(Authentication authentication,
                                                    @PathVariable("id") Long portfolioId,
                                                    @RequestParam(value = "from", required = false) String from,
                                                    @RequestParam(value = "to", required = false) String to,
                                                    @RequestParam(value = "silo", required = false) String silo) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            MetricsRequest req = MetricsRequest.newBuilder()
                    .setUserId(userId)
                    .setPortfolioId(portfolioId)
                    .setFrom(nvl(from))
                    .setTo(nvl(to))
                    .setSilo(nvl(silo))
                    .build();
            world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse response = portfolioDubboService.metrics(req);
            return ResponseWrapper.success(toMetricsResponse(response));
        } catch (RpcException e) {
            return handleMetricsRpcError(e);
        } catch (Exception e) {
            return handleError(e, "收益指标");
        }
    }

    @PostMapping("/{id}/result-snapshots")
    public ResponseWrapper<ResultSnapshotResponse> createResultSnapshot(
            Authentication authentication,
            @PathVariable("id") Long portfolioId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ResultSnapshotCreateRequest request) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        ResultSnapshotCreateRequest body = request == null ? new ResultSnapshotCreateRequest() : request;
        try {
            ResultSnapshotMessage response = portfolioDubboService.createResultSnapshot(
                    CreateResultSnapshotRequest.newBuilder()
                            .setUserId(userId)
                            .setPortfolioId(portfolioId)
                            .setDate(nvl(body.getDate()))
                            .setSilo(nvl(body.getSilo()))
                            .setExpectedContentSha256(nvl(body.getExpectedContentSha256()))
                            .setIdempotencyKey(nvl(idempotencyKey))
                            .build());
            return toVerifiedSnapshot(response);
        } catch (RpcException e) {
            return handleRpcError(e, "保存结果");
        } catch (Exception e) {
            return handleError(e, "保存结果");
        }
    }

    @GetMapping("/{id}/result-snapshots")
    public ResponseWrapper<PageResult<ResultSnapshotResponse>> listResultSnapshots(
            Authentication authentication,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ListResultSnapshotsResponse response = portfolioDubboService.listResultSnapshots(
                    ListResultSnapshotsRequest.newBuilder()
                            .setUserId(userId)
                            .setPortfolioId(portfolioId)
                            .setPage(page)
                            .setSize(size)
                            .build());
            List<ResultSnapshotResponse> items = new ArrayList<>();
            for (ResultSnapshotMessage item : response.getItemsList()) {
                items.add(toSnapshotListItem(item));
            }
            return ResponseWrapper.success(PageResult.<ResultSnapshotResponse>builder()
                    .items(items)
                    .total(response.getTotal())
                    .page(response.getPage())
                    .size(response.getSize())
                    .build());
        } catch (RpcException e) {
            return handleRpcError(e, "查询已保存结果");
        } catch (Exception e) {
            return handleError(e, "查询已保存结果");
        }
    }

    @GetMapping("/{id}/result-snapshots/{snapshotId}")
    public ResponseWrapper<ResultSnapshotResponse> getResultSnapshot(
            Authentication authentication,
            @PathVariable("id") Long portfolioId,
            @PathVariable("snapshotId") Long snapshotId) {
        String userId = resolveUserId(authentication);
        if (userId == null) {
            return ResponseWrapper.error(ResponseCode.UNAUTHORIZED, "未登录或用户不存在");
        }
        try {
            ResultSnapshotMessage response = portfolioDubboService.getResultSnapshot(
                    GetResultSnapshotRequest.newBuilder()
                            .setUserId(userId)
                            .setPortfolioId(portfolioId)
                            .setSnapshotId(snapshotId)
                            .build());
            return toVerifiedSnapshot(response);
        } catch (RpcException e) {
            return handleRpcError(e, "打开已保存结果");
        } catch (Exception e) {
            return handleError(e, "打开已保存结果");
        }
    }

    private CreatePortfolioRequest toCreateRequest(String userId, PortfolioCreateRequest request) {
        CreatePortfolioRequest.Builder builder = CreatePortfolioRequest.newBuilder()
                .setUserId(userId)
                .setName(nvl(request.getName()))
                .setVisibility(nvl(request.getVisibility()))
                .setTimezone(nvl(request.getTimezone()))
                .setPortfolioType(nvl(request.getPortfolioType()))
                .setBaseCurrency(nvl(request.getBaseCurrency()))
                .setBenchmarkSymbol(nvl(request.getBenchmarkSymbol()));
        if (request.getTags() != null) {
            builder.addAllTags(request.getTags());
        }
        return builder.build();
    }

    private UpdatePortfolioRequest toUpdateRequest(String userId, Long id, PortfolioUpdateRequest request) {
        UpdatePortfolioRequest.Builder builder = UpdatePortfolioRequest.newBuilder()
                .setUserId(userId)
                .setId(id)
                .setName(nvl(request.getName()))
                .setVisibility(nvl(request.getVisibility()))
                .setStatus(nvl(request.getStatus()))
                .setPortfolioType(nvl(request.getPortfolioType()))
                .setBaseCurrency(nvl(request.getBaseCurrency()))
                .setBenchmarkSymbol(nvl(request.getBenchmarkSymbol()));
        if (request.getTags() != null) {
            builder.addAllTags(request.getTags());
            builder.setTagsPresent(true);
        }
        return builder.build();
    }

    private HoldingsBulkUpsertRequest toHoldingsUpsertRequest(String userId, Long portfolioId, HoldingUpsertRequest request) {
        HoldingsBulkUpsertRequest.Builder builder = HoldingsBulkUpsertRequest.newBuilder()
                .setUserId(userId)
                .setPortfolioId(portfolioId);
        if (request.getItems() != null) {
            for (HoldingUpsertItem item : request.getItems()) {
                builder.addItems(HoldingMessage.newBuilder()
                        .setSymbol(nvl(item.getSymbol()))
                        .setSymbolType(nvl(item.getSymbolType()))
                        .setExchange(nvl(item.getExchange()))
                        .setPositionSide(nvl(item.getPositionSide()))
                        .setQuantity(toStr(item.getQuantity()))
                        .setAvgCost(toStr(item.getAvgCost()))
                        .build());
            }
        }
        return builder.build();
    }

    private TradeMessage toTradeMessage(TradeCreateItem item) {
        return TradeMessage.newBuilder()
                .setSymbol(nvl(item.getSymbol()))
                .setSymbolType(nvl(item.getSymbolType()))
                .setEventType(nvl(item.getEventType()))
                .setQuantity(toStr(item.getQuantity()))
                .setPrice(toStr(item.getPrice()))
                .setFee(toStr(item.getFee()))
                .setSlippage(toStr(item.getSlippage()))
                .setTradeDate(nvl(item.getTradeDate()))
                .setTradeTime(item.getTradeTime() != null ? item.getTradeTime().toString() : "")
                .setSettleDate(item.getSettleDate() != null ? item.getSettleDate().toString() : "")
                .setSilo(nvl(item.getSilo()))
                .setNote(nvl(item.getNote()))
                .setPayloadJson(nvl(item.getPayloadJson()))
                .build();
    }

    private TradesCreateRequest toTradesCreateRequest(String userId, Long portfolioId, TradeCreateRequest request) {
        TradesCreateRequest.Builder builder = TradesCreateRequest.newBuilder()
                .setUserId(userId)
                .setPortfolioId(portfolioId)
                .setSilo(nvl(request.getSilo()));
        if (request.getItems() != null) {
            for (TradeCreateItem item : request.getItems()) {
                builder.addItems(toTradeMessage(item));
            }
        }
        return builder.build();
    }

    private PageResult<PortfolioResponse> toPortfolioPage(ListPortfolioResponse response) {
        List<PortfolioResponse> items = new ArrayList<>();
        for (PortfolioMessage msg : response.getItemsList()) {
            items.add(toPortfolioResponse(msg));
        }
        return PageResult.<PortfolioResponse>builder()
                .items(items)
                .total(response.getTotal())
                .page(response.getPage())
                .size(response.getSize())
                .build();
    }

    private PortfolioResponse toPortfolioResponse(PortfolioMessage msg) {
        return PortfolioResponse.builder()
                .id(msg.getId())
                .userId(emptyToNull(msg.getUserId()))
                .name(emptyToNull(msg.getName()))
                .visibility(emptyToNull(msg.getVisibility()))
                .tags(msg.getTagsList())
                .portfolioType(emptyToNull(msg.getPortfolioType()))
                .baseCurrency(emptyToNull(msg.getBaseCurrency()))
                .benchmarkSymbol(emptyToNull(msg.getBenchmarkSymbol()))
                .status(emptyToNull(msg.getStatus()))
                .timezone(emptyToNull(msg.getTimezone()))
                .createdAt(parseTime(msg.getCreatedAt()))
                .updatedAt(parseTime(msg.getUpdatedAt()))
                .build();
    }

    private List<HoldingResponse> toHoldingList(HoldingsListResponse response) {
        List<HoldingResponse> list = new ArrayList<>();
        for (HoldingMessage msg : response.getItemsList()) {
            list.add(HoldingResponse.builder()
                    .id(msg.getId())
                    .portfolioId(msg.getPortfolioId())
                .symbol(emptyToNull(msg.getSymbol()))
                .symbolType(emptyToNull(msg.getSymbolType()))
                .currency(emptyToNull(msg.getCurrency()))
                .exchange(emptyToNull(msg.getExchange()))
                    .positionSide(emptyToNull(msg.getPositionSide()))
                    .quantity(toDecimal(msg.getQuantity()))
                    .avgCost(toDecimal(msg.getAvgCost()))
                    .updatedAt(parseTime(msg.getUpdatedAt()))
                    .silo(emptyToNull(msg.getSilo()))
                    .build());
        }
        return list;
    }

    private PageResult<TradeResponse> toTradePage(TradesListResponse response) {
        List<TradeResponse> list = new ArrayList<>();
        for (TradeMessage msg : response.getItemsList()) {
            list.add(toTradeResponse(msg));
        }
        return PageResult.<TradeResponse>builder()
                .items(list)
                .total(response.getTotal())
                .page(response.getPage())
                .size(response.getSize())
                .build();
    }

    private TradeResponse toTradeResponse(TradeMessage msg) {
        return TradeResponse.builder()
                .id(msg.getId())
                .portfolioId(msg.getPortfolioId())
                .symbol(emptyToNull(msg.getSymbol()))
                .symbolType(emptyToNull(msg.getSymbolType()))
                .currency(emptyToNull(msg.getCurrency()))
                .eventType(emptyToNull(msg.getEventType()))
                .quantity(toDecimal(msg.getQuantity()))
                .price(toDecimal(msg.getPrice()))
                .fee(toDecimal(msg.getFee()))
                .slippage(toDecimal(msg.getSlippage()))
                .tradeDate(emptyToNull(msg.getTradeDate()))
                .tradeTime(parseTime(msg.getTradeTime()))
                .settleDate(parseTime(msg.getSettleDate()))
                .note(emptyToNull(msg.getNote()))
                .silo(emptyToNull(msg.getSilo()))
                // 自动补记的入金：组合服务只在保存接口的返回里带这一段，没有补记时整段为空。
                .autoDeposit(msg.hasAutoDeposit() ? TradeAutoDeposit.builder()
                        .amount(toDecimal(msg.getAutoDeposit().getAmount()))
                        .currency(emptyToNull(msg.getAutoDeposit().getCurrency()))
                        .flowId(msg.getAutoDeposit().getFlowId())
                        .build() : null)
                .build();
    }

    private ValuationResponse toValuationResponse(world.willfrog.alphafrogmicro.portfolio.idl.ValuationResponse response,
                                                  String requestedSilo) {
        boolean mixed = response.getMultiCurrencyMixed();
        List<ValuationResponse.CurrencyTotal> totals = new ArrayList<>();
        for (world.willfrog.alphafrogmicro.portfolio.idl.CurrencyValuationTotal total : response.getCurrencyTotalsList()) {
            totals.add(ValuationResponse.CurrencyTotal.builder()
                    .currency(emptyToNull(total.getCurrency()))
                    .totalMarketValue(toDecimal(total.getTotalMarketValue()))
                    .totalCost(toDecimal(total.getTotalCost()))
                    .unrealizedPnl(toDecimal(total.getUnrealizedPnl()))
                    .unrealizedPnlPct(toDecimal(total.getUnrealizedPnlPct()))
                    .cashBalance(toDecimal(total.getCashBalance()))
                    .netValue(toDecimal(total.getNetValue()))
                    .build());
        }
        return ValuationResponse.builder()
                .valuationDate(emptyToNull(response.getValuationDate()))
                .multiCurrencyMixed(mixed)
                .currency(mixed ? null : emptyToNull(response.getCurrency()))
                .totalValue(mixed ? null : toDecimal(response.getTotalValue()))
                .pnlAbs(mixed ? null : toDecimal(response.getPnlAbs()))
                .pnlPct(mixed ? null : toDecimal(response.getPnlPct()))
                // 多币种时顶层的现金与净值和市值一样置空，分币种金额在 currencyTotals 里。
                .cashBalance(mixed ? null : toDecimal(response.getCashBalance()))
                .netValue(mixed ? null : toDecimal(response.getNetValue()))
                .silo(emptyToNull(response.getSilo()))
                .viewContentSha256("MANUAL".equals(requestedSilo) ? emptyToNull(response.getViewContentSha256()) : null)
                .currencyTotals(totals)
                .positions(toValuationPositions(response.getPositionsList()))
                .build();
    }

    private List<ValuationResponse.ValuationPosition> toValuationPositions(List<ValuationPositionMessage> messages) {
        List<ValuationResponse.ValuationPosition> positions = new ArrayList<>();
        for (ValuationPositionMessage position : messages) {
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
        return positions;
    }

    private List<SiloSnapshot> toSiloSnapshots(ListPortfolioSilosResponse response) {
        List<SiloSnapshot> snapshots = new ArrayList<>();
        for (SiloMessage msg : response.getItemsList()) {
            snapshots.add(SiloSnapshot.builder()
                    .portfolioId(msg.getPortfolioId())
                    .silo(emptyToNull(msg.getSilo()))
                    .currency(emptyToNull(msg.getCurrency()))
                    .cashBalance(toDecimal(msg.getCashBalance()))
                    .marketValue(toDecimal(msg.getMarketValue()))
                    .netValue(toDecimal(msg.getNetValue()))
                    .valuationDate(emptyToNull(msg.getValuationDate()))
                    .multiCurrencyMixed(msg.getMultiCurrencyMixed())
                    .positions(toValuationPositions(msg.getPositionsList()))
                    .payload(toPayloadObject(msg.getPayloadJson()))
                    .build());
        }
        return snapshots;
    }

    private Object toPayloadObject(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return new LinkedHashMap<String, Object>();
        }
        try {
            JsonNode node = SNAPSHOT_MAPPER.readTree(payloadJson);
            if (node != null && node.isObject()) {
                return SNAPSHOT_MAPPER.convertValue(node, Map.class);
            }
        } catch (Exception ignored) {
            // 缺省或无法解析时返回空对象，保证 DISCIPLINE 分仓稳定带回 payload。
        }
        return new LinkedHashMap<String, Object>();
    }

    private CashFlowResponse toCashFlowResponse(CashFlowMessage msg) {
        return CashFlowResponse.builder()
                .id(msg.getId())
                .portfolioId(msg.getPortfolioId())
                .silo(emptyToNull(msg.getSilo()))
                .direction(emptyToNull(msg.getDirection()))
                .amount(toDecimal(msg.getAmount()))
                .currency(emptyToNull(msg.getCurrency()))
                .businessDate(emptyToNull(msg.getBusinessDate()))
                .tradeId(msg.getTradeId() == 0L ? null : msg.getTradeId())
                .source(emptyToNull(msg.getSource()))
                .note(emptyToNull(msg.getNote()))
                .createdAt(parseTime(msg.getCreatedAt()))
                .build();
    }

    private MetricsResponse toMetricsResponse(world.willfrog.alphafrogmicro.portfolio.idl.MetricsResponse response) {
        return MetricsResponse.builder()
                .returnPct(nvl(response.getReturnPct()))
                .volatility(nvl(response.getVolatility()))
                .maxDrawdown(nvl(response.getMaxDrawdown()))
                .cashRatio(nvl(response.getCashRatio()))
                .positionRatio(nvl(response.getPositionRatio()))
                .daysSinceLastRebalance(nvl(response.getDaysSinceLastRebalance()))
                .beginNetValue(nvl(response.getBeginNetValue()))
                .endNetValue(nvl(response.getEndNetValue()))
                .profit(nvl(response.getProfit()))
                .fromDate(emptyToNull(response.getFrom()))
                .toDate(emptyToNull(response.getTo()))
                .note(emptyToNull(response.getNote()))
                .fieldReasons(new LinkedHashMap<>(response.getFieldReasonsMap()))
                .build();
    }

    private ResponseWrapper<ResultSnapshotResponse> toVerifiedSnapshot(ResultSnapshotMessage msg) {
        try {
            JsonNode node = ResultSnapshotIntegrity.parseAfterHashCheck(
                    msg.getContentCanonical(), msg.getContentSha256());
            return ResponseWrapper.success(toSnapshotResponse(msg, node, true));
        } catch (IllegalStateException ex) {
            ResponseWrapper<ResultSnapshotResponse> body = ResponseWrapper.error(
                    ResponseCode.BUSINESS_ERROR, "结果内容校验失败，无法打开");
            body.setErrorCode("CONTENT_HASH_MISMATCH");
            return body;
        }
    }

    private ResultSnapshotResponse toSnapshotListItem(ResultSnapshotMessage msg) {
        return toSnapshotResponse(msg, null, false);
    }

    private ResultSnapshotResponse toSnapshotResponse(ResultSnapshotMessage msg,
                                                      JsonNode content,
                                                      boolean includeContent) {
        return ResultSnapshotResponse.builder()
                .id(msg.getId())
                .portfolioId(msg.getPortfolioId())
                .resultNo(emptyToNull(msg.getResultNo()))
                .status(emptyToNull(msg.getStatus()))
                .versionSeq(msg.getVersionSeq())
                .portfolioVersion(msg.getPortfolioVersion())
                .dataCutoffAt(emptyToNull(msg.getDataCutoffAt()))
                .contentSha256(emptyToNull(msg.getContentSha256()))
                .portfolioInputHash(emptyToNull(msg.getPortfolioInputHash()))
                .silo(emptyToNull(msg.getSilo()))
                .createdAt(parseTime(msg.getCreatedAt()))
                .integrityOk(msg.getIntegrityOk())
                .contentCanonical(includeContent ? emptyToNull(msg.getContentCanonical()) : null)
                .content(includeContent && content != null ? SNAPSHOT_MAPPER.convertValue(content, Object.class) : null)
                .build();
    }

    private <T> ResponseWrapper<T> handleMetricsRpcError(RpcException e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        String[] payload = PortfolioRpcMarkers.parseBizPayload(message);
        if (payload != null) {
            try {
                int code = Integer.parseInt(payload[0]);
                return ResponseWrapper.error(ResponseCode.getByCode(code), payload[1]);
            } catch (NumberFormatException ignored) {
                log.error("收益指标失败: {}", e.getMessage());
            }
        } else {
            log.error("收益指标失败: {}", e.getMessage());
        }
        return ResponseWrapper.error(ResponseCode.SERVICE_UNAVAILABLE, "行情服务或计算服务不可用");
    }

    private String resolveUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        String username = authentication.getName();
        User user = authService.getUserByUsername(username);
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
                ResponseWrapper<T> body = ResponseWrapper.error(ResponseCode.getByCode(code), payload[1]);
                if (payload.length > 2 && payload[2] != null && !payload[2].isBlank()) {
                    body.setErrorCode(payload[2]);
                }
                return body;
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

    private boolean isCompact(String format) {
        return "compact".equalsIgnoreCase(format);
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

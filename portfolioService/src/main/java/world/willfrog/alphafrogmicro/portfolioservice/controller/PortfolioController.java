package world.willfrog.alphafrogmicro.portfolioservice.controller;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;
import world.willfrog.alphafrogmicro.portfolioservice.dto.*;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.HoldingService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeBatchImportService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;

@RestController
@RequestMapping("/api/portfolios")
public class PortfolioController {

    private final PortfolioService portfolioService;
    private final HoldingService holdingService;
    private final TradeService tradeService;
    private final ValuationService valuationService;
    private final PortfolioMetricsService portfolioMetricsService;
    private final MarketQuotePort marketQuotePort;
    private final PortfolioSiloService siloService;
    private final CashFlowService cashFlowService;
    private final TradeBatchImportService tradeBatchImportService;

    public PortfolioController(PortfolioService portfolioService,
                               HoldingService holdingService,
                               TradeService tradeService,
                               ValuationService valuationService,
                               PortfolioMetricsService portfolioMetricsService,
                               MarketQuotePort marketQuotePort,
                               PortfolioSiloService siloService,
                               CashFlowService cashFlowService,
                               TradeBatchImportService tradeBatchImportService) {
        this.portfolioService = portfolioService;
        this.holdingService = holdingService;
        this.tradeService = tradeService;
        this.valuationService = valuationService;
        this.portfolioMetricsService = portfolioMetricsService;
        this.marketQuotePort = marketQuotePort;
        this.siloService = siloService;
        this.cashFlowService = cashFlowService;
        this.tradeBatchImportService = tradeBatchImportService;
    }

    /** 每个分仓在某一天（可选，默认今天）的现金、持仓市值、净值与持仓明细。 */
    @GetMapping("/{id}/silos")
    public ResponseWrapper<List<SiloSnapshot>> listSilos(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "date", required = false) String date) {
        return ResponseWrapper.success(siloService.snapshots(portfolioId, userId, date));
    }

    /** 新增资金，必须指定分仓；这一版只收入金。 */
    @PostMapping("/{id}/cash-flows")
    public ResponseWrapper<CashFlowResponse> createCashFlow(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @Valid @RequestBody CashFlowCreateRequest request) {
        return ResponseWrapper.success(cashFlowService.createDeposit(portfolioId, userId, request));
    }

    /** 手动分仓一次补录多笔历史操作，整批校验，有一笔不通过就整批不入账并逐笔报错。 */
    @PostMapping("/{id}/trades:batch")
    public ResponseWrapper<TradeBatchCreateResponse> importTradesBatch(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @Valid @RequestBody TradeBatchCreateRequest request) {
        return ResponseWrapper.success(tradeBatchImportService.importBatch(portfolioId, userId, request));
    }
    @PostMapping
    public ResponseWrapper<PortfolioResponse> create(
            @RequestHeader("X-User-Id") String userId,
            @Valid @RequestBody PortfolioCreateRequest request) {
        return ResponseWrapper.success(portfolioService.create(userId, request));
    }

    @GetMapping
    public ResponseWrapper<PageResult<PortfolioResponse>> list(
            @RequestHeader("X-User-Id") String userId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ResponseWrapper.success(portfolioService.list(userId, status, keyword, page, size));
    }

    @GetMapping("/{id}")
    public ResponseWrapper<PortfolioResponse> getById(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long id) {
        return ResponseWrapper.success(portfolioService.getById(id, userId));
    }

    @PatchMapping("/{id}")
    public ResponseWrapper<PortfolioResponse> update(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long id,
            @Valid @RequestBody PortfolioUpdateRequest request) {
        return ResponseWrapper.success(portfolioService.update(id, userId, request));
    }

    @DeleteMapping("/{id}")
    public ResponseWrapper<Void> archive(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long id) {
        portfolioService.archive(id, userId);
        return ResponseWrapper.success(null);
    }

    @PostMapping("/{id}/holdings:bulk-upsert")
    public ResponseWrapper<List<HoldingResponse>> upsertHoldings(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @Valid @RequestBody HoldingUpsertRequest request) {
        return ResponseWrapper.success(holdingService.upsertHoldings(portfolioId, userId, request));
    }

    @GetMapping("/{id}/holdings")
    public ResponseWrapper<List<HoldingResponse>> listHoldings(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "silo", required = false) String silo) {
        return ResponseWrapper.success(holdingService.listHoldings(portfolioId, userId, silo));
    }

    @GetMapping("/assets/search")
    public ResponseWrapper<List<MarketQuotePort.AssetHit>> searchAssets(
            @RequestParam("keyword") String keyword,
            @RequestParam(value = "assetTypes", required = false) String assetTypes,
            @RequestParam(value = "marketScope", required = false, defaultValue = "all") String marketScope,
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            @RequestParam(value = "includeNoQuoteIndices", defaultValue = "false") boolean includeNoQuoteIndices) {
        List<String> types = assetTypes == null || assetTypes.isBlank() ? List.of() : Arrays.asList(assetTypes.split(","));
        return ResponseWrapper.success(marketQuotePort.search(keyword, types, marketScope, limit, includeNoQuoteIndices));
    }

    @GetMapping("/assets/day-quote")
    public ResponseWrapper<MarketQuotePort.DayQuoteView> dayQuote(
            @RequestParam("symbol") String symbol,
            @RequestParam("symbolType") String symbolType,
            @RequestParam("tradeDate") String tradeDate) {
        LocalDate parsed;
        try {
            parsed = LocalDate.parse(tradeDate);
        } catch (DateTimeParseException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, "日期格式应为 yyyy-MM-dd");
        }
        return ResponseWrapper.success(marketQuotePort.dayQuote(symbol, symbolType, parsed));
    }

    @PostMapping("/{id}/trades")
    public ResponseWrapper<List<TradeResponse>> createTrades(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @Valid @RequestBody TradeCreateRequest request) {
        return ResponseWrapper.success(tradeService.createTrades(portfolioId, userId, request));
    }

    @GetMapping("/{id}/trades")
    public ResponseWrapper<PageResult<TradeResponse>> listTrades(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "event_type", required = false) String eventType,
            @RequestParam(value = "symbol", required = false) String symbol,
            @RequestParam(value = "silo", required = false) String silo,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ResponseWrapper.success(tradeService.listTrades(portfolioId, userId, from, to, eventType, symbol, silo, page, size));
    }

    @GetMapping("/{id}/trades/{tradeId}")
    public ResponseWrapper<TradeResponse> getTrade(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("tradeId") Long tradeId) {
        return ResponseWrapper.success(tradeService.getTrade(portfolioId, userId, tradeId));
    }

    @PatchMapping("/{id}/trades/{tradeId}")
    public ResponseWrapper<TradeResponse> updateTrade(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("tradeId") Long tradeId,
            @Valid @RequestBody TradeCreateItem item) {
        return ResponseWrapper.success(tradeService.updateTrade(portfolioId, userId, tradeId, item));
    }

    @DeleteMapping("/{id}/trades/{tradeId}")
    public ResponseWrapper<Void> deleteTrade(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @PathVariable("tradeId") Long tradeId) {
        tradeService.deleteTrade(portfolioId, userId, tradeId);
        return ResponseWrapper.success(null);
    }

    @GetMapping("/{id}/valuation")
    public ResponseWrapper<ValuationResponse> valuation(
            @RequestHeader("X-User-Id") String userId,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "silo", required = false) String silo) {
        return ResponseWrapper.success(valuationService.valuate(portfolioId, userId, date, silo));
    }

    @GetMapping("/{id}/metrics")
    public ResponseWrapper<MetricsResponse> metrics(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable("id") Long portfolioId,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "silo", required = false) String silo) {
        return ResponseWrapper.success(portfolioMetricsService.metrics(portfolioId, userId, from, to, silo));
    }

    @GetMapping("/health")
    public ResponseWrapper<String> health() {
        return ResponseWrapper.success("ok", ResponseCode.SUCCESS.getMessage());
    }
}

package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingReplay;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ReplayPosition;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeAssembler;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ValuationServiceImpl implements ValuationService {
    private static final ObjectMapper PAYLOAD_MAPPER = new ObjectMapper();

    private final PortfolioMapper portfolioMapper;
    private final TradeMapper tradeMapper;
    private final PortfolioSiloMapper siloMapper;
    private final CashFlowService cashFlowService;
    private final MarketQuotePort marketQuotePort;

    public ValuationServiceImpl(PortfolioMapper portfolioMapper,
                                TradeMapper tradeMapper,
                                PortfolioSiloMapper siloMapper,
                                CashFlowService cashFlowService,
                                MarketQuotePort marketQuotePort) {
        this.portfolioMapper = portfolioMapper;
        this.tradeMapper = tradeMapper;
        this.siloMapper = siloMapper;
        this.cashFlowService = cashFlowService;
        this.marketQuotePort = marketQuotePort;
    }

    @Override
    public ValuationResponse valuate(Long portfolioId, String userId, String dateText, String silo) {
        String siloValue = PortfolioSiloService.normalizeOptionalSilo(silo);
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        if (portfolio == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        LocalDate valuationDate = resolveDate(dateText);
        String baseCurrency = baseCurrencyOf(portfolio);
        if (siloValue != null) {
            PortfolioSiloPo siloPo = siloMapper.findByPortfolioAndSilo(portfolioId, siloValue);
            if (siloPo == null) {
                throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
            }
            return responseOf(portfolio, userId, siloPo, valuationDate);
        }
        List<PortfolioSiloPo> silos = siloMapper.listByPortfolio(portfolioId, userId);
        if (silos.isEmpty()) {
            throw new BizException(ResponseCode.SYSTEM_ERROR, "组合缺少分仓记录");
        }
        List<ValuationMath.SiloLines> parts = new ArrayList<>();
        for (PortfolioSiloPo siloPo : silos) {
            parts.add(ledgerOf(portfolio, userId, siloPo, valuationDate).lines());
        }
        return ValuationMath.assembleParts(valuationDate.toString(), baseCurrency, parts);
    }

    @Override
    public ManualLedger valuateManual(Long portfolioId, String userId, String dateText) {
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        if (portfolio == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        LocalDate valuationDate = resolveDate(dateText);
        PortfolioSiloPo siloPo = siloMapper.findByPortfolioAndSilo(portfolioId, PortfolioConstants.SILO_MANUAL);
        if (siloPo == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        SiloLedger ledger = ledgerOf(portfolio, userId, siloPo, valuationDate);
        ValuationResponse response = ValuationMath.assembleParts(
                valuationDate.toString(), baseCurrencyOf(portfolio), List.of(ledger.lines()));
        return new ManualLedger(response, ledger.trades(), ledger.cash());
    }

    @Override
    public SiloSnapshot snapshotOf(PortfolioPo portfolio, String userId, PortfolioSiloPo silo, LocalDate valuationDate) {
        ValuationResponse response = responseOf(portfolio, userId, silo, valuationDate);
        return SiloSnapshot.builder()
                .portfolioId(portfolio.getId())
                .silo(silo.getSilo())
                .currency(response.getCurrency())
                .cashBalance(response.getCashBalance())
                .marketValue(response.getTotalValue())
                .netValue(response.getNetValue())
                .valuationDate(response.getValuationDate())
                .multiCurrencyMixed(response.getMultiCurrencyMixed())
                .currencyTotals(response.getCurrencyTotals())
                .positions(response.getPositions())
                .payload(parsePayload(silo.getPayloadJson()))
                .build();
    }

    static Object parsePayload(String payloadJson) {
        if (StringUtils.isBlank(payloadJson)) {
            return new LinkedHashMap<String, Object>();
        }
        try {
            JsonNode node = PAYLOAD_MAPPER.readTree(payloadJson);
            if (node != null && node.isObject()) {
                return PAYLOAD_MAPPER.convertValue(node, Map.class);
            }
        } catch (Exception ignored) {
            // 快照读取路径遇到坏 JSON 时回落为空对象，避免整次分仓列表失败。
        }
        return new LinkedHashMap<String, Object>();
    }

    private ValuationResponse responseOf(PortfolioPo portfolio, String userId, PortfolioSiloPo silo, LocalDate valuationDate) {
        return ValuationMath.assembleParts(
                valuationDate.toString(), baseCurrencyOf(portfolio), List.of(ledgerOf(portfolio, userId, silo, valuationDate).lines()));
    }

    @Override
    public LocalDate resolveDate(String dateText) {
        if (StringUtils.isBlank(dateText)) {
            return LocalDate.now(MarketCalendarPolicy.SHANGHAI);
        }
        return TradeAssembler.parseDate(dateText);
    }

    private record SiloLedger(
            ValuationMath.SiloLines lines,
            List<PortfolioTradePo> trades,
            List<ValuationMath.CashAmount> cash
    ) {
    }

    private SiloLedger ledgerOf(PortfolioPo portfolio,
                                String userId,
                                PortfolioSiloPo silo,
                                LocalDate valuationDate) {
        List<PortfolioTradePo> trades = new ArrayList<>();
        for (PortfolioTradePo trade : tradeMapper.listAll(portfolio.getId(), userId, silo.getId())) {
            if (trade.getTradeDate() != null
                    && !LocalDate.parse(trade.getTradeDate()).isAfter(valuationDate)) {
                trades.add(trade);
            }
        }
        List<ReplayPosition> positions = HoldingReplay.replayPortfolioTrades(trades);
        List<ValuationMath.PricedLine> lines = new ArrayList<>();
        for (ReplayPosition position : positions) {
            MarketQuotePort.PriceMark mark = marketQuotePort.mark(
                    position.symbol(), position.symbolType(), valuationDate, position.avgCost());
            lines.add(new ValuationMath.PricedLine(
                    position.symbol(),
                    mark.symbolName(),
                    position.symbolType(),
                    position.currency(),
                    position.quantity(),
                    position.avgCost(),
                    mark.price(),
                    mark.priceDate(),
                    mark.priceStatus()
            ));
        }
        List<ValuationMath.CashAmount> cash = cashFlowService.cashAmounts(portfolio.getId(), userId, silo.getId(), valuationDate);
        return new SiloLedger(new ValuationMath.SiloLines(silo.getSilo(), lines, cash), trades, cash);
    }

    private static String baseCurrencyOf(PortfolioPo portfolio) {
        return StringUtils.defaultIfBlank(portfolio.getBaseCurrency(), PortfolioConstants.DEFAULT_BASE_CURRENCY);
    }
}

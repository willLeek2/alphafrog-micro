package world.willfrog.alphafrogmicro.portfolioservice.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.ResultSnapshotJson;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Component
public class ResultSnapshotAssembler {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record AssembledContent(
            String contentCanonical,
            String portfolioInputHash
    ) {
    }

    public record SiloCash(
            String silo,
            String currency,
            BigDecimal amount
    ) {
    }

    public AssembledContent assemble(ValuationResponse valuation,
                                     String requestedSilo,
                                     List<PortfolioTradePo> trades,
                                     List<SiloCash> cash) {
        String valuationDate = valuation.getValuationDate() == null ? "" : valuation.getValuationDate();
        String silo = requestedSilo == null ? "" : requestedSilo;
        String portfolioInputHash = FrozenInputCanonicalizer.sha256Hex(
                writeInputEnvelope(valuationDate, silo, trades, cash));

        Map<String, String> root = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
        root.put("cashBalance", moneyOrNull(valuation.getCashBalance()));
        root.put("currency", FrozenInputCanonicalizer.quoted(nullToEmpty(valuation.getCurrency())));
        root.put("currencyTotals", writeCurrencyTotals(valuation.getCurrencyTotals()));
        root.put("meta", writeMeta(valuationDate, portfolioInputHash, 0));
        root.put("multiCurrencyMixed", booleanOrNull(valuation.getMultiCurrencyMixed()));
        root.put("netValue", moneyOrNull(valuation.getNetValue()));
        root.put("pnlAbs", moneyOrNull(valuation.getPnlAbs()));
        root.put("pnlPct", decimalOrNull(valuation.getPnlPct()));
        root.put("positions", writePositions(valuation.getPositions()));
        root.put("silo", FrozenInputCanonicalizer.quoted(silo.isBlank() ? "MANUAL" : silo));
        root.put("source", writeSource(valuationDate, silo));
        root.put("totalValue", moneyOrNull(valuation.getTotalValue()));
        root.put("valuationDate", FrozenInputCanonicalizer.quoted(valuationDate));
        return new AssembledContent(FrozenInputCanonicalizer.writeEncodedObject(root), portfolioInputHash);
    }

    public FrozenIdentity identityOfStored(String contentCanonical, String storedSha256) {
        String actualSha = FrozenInputCanonicalizer.sha256Hex(contentCanonical == null ? "" : contentCanonical);
        if (!actualSha.equals(storedSha256 == null ? "" : storedSha256)) {
            throw ResultSnapshotException.hashMismatch();
        }
        String viewCanonical = withPortfolioVersion(contentCanonical, 0);
        try {
            JsonNode root = MAPPER.readTree(contentCanonical);
            String date = text(root.path("source").path("valuationDate"));
            if (date.isEmpty()) {
                date = text(root.path("valuationDate"));
            }
            String silo = text(root.path("source").path("silo"));
            if (silo.isEmpty()) {
                silo = text(root.path("silo"));
            }
            return new FrozenIdentity(FrozenInputCanonicalizer.sha256Hex(viewCanonical), date, silo);
        } catch (ResultSnapshotException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ResultSnapshotException.hashMismatch();
        }
    }

    public record FrozenIdentity(String viewContentSha256, String valuationDate, String silo) {
    }

    public String withPortfolioVersion(String contentCanonical, int portfolioVersion) {
        try {
            JsonNode root = MAPPER.readTree(contentCanonical);
            Map<String, String> rebuilt = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
            Iterator<String> names = root.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if ("meta".equals(name)) {
                    Map<String, String> meta = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
                    JsonNode metaNode = root.get("meta");
                    Iterator<String> metaNames = metaNode.fieldNames();
                    while (metaNames.hasNext()) {
                        String key = metaNames.next();
                        if ("portfolioVersion".equals(key)) {
                            meta.put(key, Integer.toString(portfolioVersion));
                        } else {
                            meta.put(key, ResultSnapshotJson.writeNode(metaNode.get(key)));
                        }
                    }
                    rebuilt.put("meta", FrozenInputCanonicalizer.writeEncodedObject(meta));
                } else {
                    rebuilt.put(name, ResultSnapshotJson.writeNode(root.get(name)));
                }
            }
            return FrozenInputCanonicalizer.writeEncodedObject(rebuilt);
        } catch (Exception ex) {
            throw new IllegalStateException("无法写入组合版本", ex);
        }
    }

    private static String writeMeta(String valuationDate, String portfolioInputHash, int portfolioVersion) {
        Map<String, String> meta = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
        meta.put("dataCutoffAt", FrozenInputCanonicalizer.quoted(valuationDate));
        meta.put("portfolioInputHash", FrozenInputCanonicalizer.quoted(portfolioInputHash));
        meta.put("portfolioVersion", Integer.toString(portfolioVersion));
        return FrozenInputCanonicalizer.writeEncodedObject(meta);
    }

    private static String writeSource(String valuationDate, String silo) {
        Map<String, String> source = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
        source.put("silo", FrozenInputCanonicalizer.quoted(silo));
        source.put("valuationDate", FrozenInputCanonicalizer.quoted(valuationDate));
        return FrozenInputCanonicalizer.writeEncodedObject(source);
    }

    private static String writeInputEnvelope(String valuationDate,
                                             String silo,
                                             List<PortfolioTradePo> trades,
                                             List<SiloCash> cash) {
        Map<String, String> envelope = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
        envelope.put("cash", writeCash(cash));
        envelope.put("silo", FrozenInputCanonicalizer.quoted(silo));
        envelope.put("trades", writeTrades(trades));
        envelope.put("valuationDate", FrozenInputCanonicalizer.quoted(valuationDate));
        return FrozenInputCanonicalizer.writeEncodedObject(envelope);
    }

    private static String writeTrades(List<PortfolioTradePo> trades) {
        List<PortfolioTradePo> ordered = new ArrayList<>(trades == null ? List.of() : trades);
        ordered.sort(Comparator
                .comparing(PortfolioTradePo::getTradeDate, Comparator.nullsLast(String::compareTo))
                .thenComparing(PortfolioTradePo::getId, Comparator.nullsLast(Long::compareTo)));
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < ordered.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            PortfolioTradePo trade = ordered.get(i);
            Map<String, String> row = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
            row.put("currency", FrozenInputCanonicalizer.quoted(nullToEmpty(trade.getCurrency())));
            row.put("eventType", FrozenInputCanonicalizer.quoted(nullToEmpty(trade.getEventType())));
            row.put("fee", decimalOrNull(trade.getFee()));
            row.put("id", trade.getId() == null ? "null" : Long.toString(trade.getId()));
            row.put("price", decimalOrNull(trade.getPrice()));
            row.put("quantity", decimalOrNull(trade.getQuantity()));
            row.put("siloId", trade.getSiloId() == null ? "null" : Long.toString(trade.getSiloId()));
            row.put("slippage", decimalOrNull(trade.getSlippage()));
            row.put("symbol", FrozenInputCanonicalizer.quoted(nullToEmpty(trade.getSymbol())));
            row.put("symbolType", FrozenInputCanonicalizer.quoted(nullToEmpty(trade.getSymbolType())));
            row.put("tradeDate", FrozenInputCanonicalizer.quoted(nullToEmpty(trade.getTradeDate())));
            sb.append(FrozenInputCanonicalizer.writeEncodedObject(row));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String writeCash(List<SiloCash> cash) {
        List<SiloCash> ordered = new ArrayList<>(cash == null ? List.of() : cash);
        ordered.sort(Comparator
                .comparing((SiloCash item) -> nullToEmpty(item.silo()), FrozenInputCanonicalizer.CODE_POINT_ORDER)
                .thenComparing(item -> nullToEmpty(item.currency()), FrozenInputCanonicalizer.CODE_POINT_ORDER));
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < ordered.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            SiloCash item = ordered.get(i);
            Map<String, String> row = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
            row.put("amount", moneyOrNull(item.amount()));
            row.put("currency", FrozenInputCanonicalizer.quoted(nullToEmpty(item.currency())));
            row.put("silo", FrozenInputCanonicalizer.quoted(nullToEmpty(item.silo())));
            sb.append(FrozenInputCanonicalizer.writeEncodedObject(row));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String writeCurrencyTotals(List<ValuationResponse.CurrencyTotal> totals) {
        List<ValuationResponse.CurrencyTotal> rows = totals == null ? List.of() : totals;
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ValuationResponse.CurrencyTotal total = rows.get(i);
            Map<String, String> row = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
            row.put("cashBalance", moneyOrNull(total.getCashBalance()));
            row.put("currency", FrozenInputCanonicalizer.quoted(nullToEmpty(total.getCurrency())));
            row.put("netValue", moneyOrNull(total.getNetValue()));
            row.put("totalCost", moneyOrNull(total.getTotalCost()));
            row.put("totalMarketValue", moneyOrNull(total.getTotalMarketValue()));
            row.put("unrealizedPnl", moneyOrNull(total.getUnrealizedPnl()));
            row.put("unrealizedPnlPct", decimalOrNull(total.getUnrealizedPnlPct()));
            sb.append(FrozenInputCanonicalizer.writeEncodedObject(row));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String writePositions(List<ValuationResponse.ValuationPosition> positions) {
        List<ValuationResponse.ValuationPosition> rows = positions == null ? List.of() : positions;
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ValuationResponse.ValuationPosition position = rows.get(i);
            Map<String, String> row = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
            row.put("avgCost", decimalOrNull(position.getAvgCost()));
            row.put("currency", FrozenInputCanonicalizer.quoted(nullToEmpty(position.getCurrency())));
            row.put("lastPrice", decimalOrNull(position.getLastPrice()));
            row.put("marketValue", moneyOrNull(position.getMarketValue()));
            row.put("priceDate", FrozenInputCanonicalizer.quoted(nullToEmpty(position.getPriceDate())));
            row.put("priceStatus", FrozenInputCanonicalizer.quoted(nullToEmpty(position.getPriceStatus())));
            row.put("quantity", decimalOrNull(position.getQuantity()));
            row.put("silo", FrozenInputCanonicalizer.quoted(nullToEmpty(position.getSilo())));
            row.put("symbol", FrozenInputCanonicalizer.quoted(nullToEmpty(position.getSymbol())));
            row.put("symbolName", FrozenInputCanonicalizer.quoted(nullToEmpty(position.getSymbolName())));
            row.put("symbolType", FrozenInputCanonicalizer.quoted(nullToEmpty(position.getSymbolType())));
            row.put("unrealizedPnl", moneyOrNull(position.getUnrealizedPnl()));
            row.put("unrealizedPnlPct", decimalOrNull(position.getUnrealizedPnlPct()));
            sb.append(FrozenInputCanonicalizer.writeEncodedObject(row));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String moneyOrNull(BigDecimal value) {
        if (value == null) {
            return "null";
        }
        return FrozenInputCanonicalizer.quoted(value.setScale(2, RoundingMode.HALF_UP).toPlainString());
    }

    private static String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        return node.asText("");
    }

    private static String decimalOrNull(BigDecimal value) {
        if (value == null) {
            return "null";
        }
        return FrozenInputCanonicalizer.quoted(value.stripTrailingZeros().toPlainString());
    }

    private static String booleanOrNull(Boolean value) {
        if (value == null) {
            return "null";
        }
        return value ? "true" : "false";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}

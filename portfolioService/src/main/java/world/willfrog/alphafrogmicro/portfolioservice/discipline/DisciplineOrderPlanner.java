package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按净值、目标百分比和已解析成交价生成单次检查的买卖指令。手数取整之后丢掉低于最低交易额的单笔。
 */
public final class DisciplineOrderPlanner {
    public static final String SIDE_BUY = "BUY";
    public static final String SIDE_SELL = "SELL";
    public static final String SKIP_MIN_TRADE_FILTERED = "MIN_TRADE_FILTERED";
    public static final String SKIP_NAV_NOT_PUBLISHED = "NAV_NOT_PUBLISHED";
    public static final String SKIP_PRICE_UNAVAILABLE = "PRICE_UNAVAILABLE";
    private static final int QTY_SCALE = 6;

    private DisciplineOrderPlanner() {
    }

    public record Position(BigDecimal quantity, BigDecimal marketValue, String symbolType) {
    }

    public record Target(String symbol, String symbolType, BigDecimal percent) {
    }

    public record Skip(String symbol, String reasonCode) {
    }

    public record Plan(List<DisciplineOrderCommand.Order> orders, List<Skip> skips) {
    }

    public static Plan plan(BigDecimal netValue, BigDecimal cash, Map<String, Position> holdings,
                            List<Target> targets, Map<String, BigDecimal> prices, BigDecimal minTradeAmount) {
        Map<String, Position> holdingMap = holdings == null ? Map.of() : holdings;
        Map<String, BigDecimal> priceMap = prices == null ? Map.of() : prices;
        BigDecimal nav = zeroIfNull(netValue);
        BigDecimal remainingCash = zeroIfNull(cash);
        BigDecimal minNotional = minTradeAmount == null ? BigDecimal.ZERO : minTradeAmount;

        Map<String, Target> targetBySymbol = new LinkedHashMap<>();
        if (targets != null) {
            for (Target target : targets) {
                if (target != null && target.symbol() != null && !target.symbol().isBlank()) {
                    targetBySymbol.put(target.symbol(), target);
                }
            }
        }
        Map<String, String> types = new LinkedHashMap<>();
        for (Target target : targetBySymbol.values()) {
            types.put(target.symbol(), target.symbolType());
        }
        for (Map.Entry<String, Position> entry : holdingMap.entrySet()) {
            types.putIfAbsent(entry.getKey(), entry.getValue() == null ? null : entry.getValue().symbolType());
        }

        List<String> symbols = new ArrayList<>(targetBySymbol.keySet());
        for (String symbol : holdingMap.keySet()) {
            if (!targetBySymbol.containsKey(symbol)) {
                symbols.add(symbol);
            }
        }

        List<Pending> sells = new ArrayList<>();
        List<Pending> buys = new ArrayList<>();
        List<Skip> skips = new ArrayList<>();
        for (String symbol : symbols) {
            if (DisciplineCash.isCashSymbol(symbol)) {
                continue;
            }
            Position position = holdingMap.get(symbol);
            String symbolType = types.get(symbol);
            BigDecimal percent = targetBySymbol.containsKey(symbol)
                    ? zeroIfNull(targetBySymbol.get(symbol).percent()) : BigDecimal.ZERO;
            BigDecimal targetValue = nav.multiply(percent).divide(new BigDecimal("100"), 8, RoundingMode.HALF_UP);
            BigDecimal currentValue = position == null ? BigDecimal.ZERO : zeroIfNull(position.marketValue());
            BigDecimal deltaValue = targetValue.subtract(currentValue);
            if (deltaValue.compareTo(BigDecimal.ZERO) == 0) {
                continue;
            }
            BigDecimal price = priceMap.get(symbol);
            if (price == null || price.signum() <= 0) {
                skips.add(new Skip(symbol, skipReasonForMissingPrice(symbolType)));
                continue;
            }
            BigDecimal rawQty = deltaValue.divide(price, QTY_SCALE, RoundingMode.HALF_UP);
            if (rawQty.signum() > 0) {
                buys.add(new Pending(symbol, symbolType, rawQty, price,
                        position == null ? BigDecimal.ZERO : zeroIfNull(position.quantity())));
            } else if (rawQty.signum() < 0) {
                sells.add(new Pending(symbol, symbolType, rawQty.abs(), price,
                        position == null ? BigDecimal.ZERO : zeroIfNull(position.quantity())));
            }
        }

        List<DisciplineOrderCommand.Order> orders = new ArrayList<>();
        for (Pending pending : sells) {
            BigDecimal quantity = DisciplineLotSizing.roundSell(
                    pending.symbol, pending.symbolType, pending.rawQty, pending.holding);
            if (append(orders, skips, minNotional, pending, quantity, SIDE_SELL)) {
                remainingCash = remainingCash.add(quantity.multiply(pending.price));
            }
        }
        for (Pending pending : buys) {
            BigDecimal quantity = DisciplineLotSizing.roundBuy(
                    pending.symbol, pending.symbolType, pending.rawQty, pending.price, remainingCash);
            if (append(orders, skips, minNotional, pending, quantity, SIDE_BUY)) {
                remainingCash = remainingCash.subtract(quantity.multiply(pending.price));
            }
        }
        return new Plan(List.copyOf(orders), List.copyOf(skips));
    }

    private static boolean append(List<DisciplineOrderCommand.Order> orders, List<Skip> skips,
                                  BigDecimal minNotional, Pending pending,
                                  BigDecimal quantity, String side) {
        if (quantity == null || quantity.signum() <= 0) {
            return false;
        }
        BigDecimal notional = quantity.multiply(pending.price).abs();
        if (minNotional.signum() > 0 && notional.compareTo(minNotional) < 0) {
            skips.add(new Skip(pending.symbol, SKIP_MIN_TRADE_FILTERED));
            return false;
        }
        orders.add(new DisciplineOrderCommand.Order(
                pending.symbol, pending.symbol, pending.symbolType, side,
                quantity, pending.price, null, null));
        return true;
    }

    private static String skipReasonForMissingPrice(String symbolType) {
        if ("fund".equals(symbolType == null ? "" : symbolType.trim())) {
            return SKIP_NAV_NOT_PUBLISHED;
        }
        return SKIP_PRICE_UNAVAILABLE;
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private record Pending(String symbol, String symbolType, BigDecimal rawQty, BigDecimal price, BigDecimal holding) {
    }
}

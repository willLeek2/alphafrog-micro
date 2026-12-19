package world.willfrog.alphafrogmicro.market.persistence.revision;

import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import java.util.Objects;

/**
 * 覆盖写前比较业务列：两个空值视为相同；任意一列不同才归档并递增修订号。
 */
public final class QuoteRevisionEquals {

    private QuoteRevisionEquals() {
    }

    public static boolean quoteColumnsEqual(StockDaily current, StockDaily incoming) {
        return Objects.equals(current.getClose(), incoming.getClose())
                && Objects.equals(current.getOpen(), incoming.getOpen())
                && Objects.equals(current.getHigh(), incoming.getHigh())
                && Objects.equals(current.getLow(), incoming.getLow())
                && Objects.equals(current.getPreClose(), incoming.getPreClose())
                && Objects.equals(current.getChange(), incoming.getChange())
                && Objects.equals(current.getPctChg(), incoming.getPctChg())
                && Objects.equals(current.getVol(), incoming.getVol())
                && Objects.equals(current.getAmount(), incoming.getAmount());
    }

    public static boolean dailyBasicEqual(StockDaily current, StockDaily incoming) {
        return Objects.equals(current.getValuation(), incoming.getValuation())
                && Objects.equals(current.getShareTurnover(), incoming.getShareTurnover());
    }

    public static boolean adjFactorEqual(StockDaily current, StockDaily incoming) {
        return Objects.equals(current.getAdjFactor(), incoming.getAdjFactor());
    }

    public static boolean usStockEqual(UsStockDaily current, UsStockDaily incoming) {
        return Objects.equals(current.getOpen(), incoming.getOpen())
                && Objects.equals(current.getHigh(), incoming.getHigh())
                && Objects.equals(current.getLow(), incoming.getLow())
                && Objects.equals(current.getClose(), incoming.getClose())
                && Objects.equals(current.getVolume(), incoming.getVolume())
                && Objects.equals(current.getAdjOpen(), incoming.getAdjOpen())
                && Objects.equals(current.getAdjHigh(), incoming.getAdjHigh())
                && Objects.equals(current.getAdjLow(), incoming.getAdjLow())
                && Objects.equals(current.getAdjClose(), incoming.getAdjClose())
                && Objects.equals(current.getAdjVolume(), incoming.getAdjVolume())
                && Objects.equals(current.getDivCash(), incoming.getDivCash())
                && Objects.equals(current.getSplitFactor(), incoming.getSplitFactor());
    }

    public static boolean usFundEqual(UsFundNav current, UsFundNav incoming) {
        return Objects.equals(current.getUnitNav(), incoming.getUnitNav())
                && Objects.equals(current.getAdjNav(), incoming.getAdjNav())
                && Objects.equals(current.getDivCash(), incoming.getDivCash())
                && Objects.equals(current.getSplitFactor(), incoming.getSplitFactor())
                && Objects.equals(current.getVolume(), incoming.getVolume());
    }
}

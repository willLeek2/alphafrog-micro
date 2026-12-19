package world.willfrog.alphafrogmicro.market.persistence.revision;

import org.junit.Test;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class QuoteRevisionEqualsTest {

    @Test
    public void quoteColumns_twoNullsAreEqual() {
        assertTrue(QuoteRevisionEquals.quoteColumnsEqual(new StockDaily(), new StockDaily()));
    }

    @Test
    public void quoteColumns_anyChangedColumnIsNotEqual() {
        StockDaily current = new StockDaily();
        current.setClose(10.0);
        StockDaily incoming = new StockDaily();
        incoming.setClose(10.5);
        assertFalse(QuoteRevisionEquals.quoteColumnsEqual(current, incoming));
    }

    @Test
    public void dailyBasic_sameJsonEqual() {
        StockDaily current = new StockDaily();
        current.setValuation("{\"pe\":1}");
        current.setShareTurnover(null);
        StockDaily incoming = new StockDaily();
        incoming.setValuation("{\"pe\":1}");
        incoming.setShareTurnover(null);
        assertTrue(QuoteRevisionEquals.dailyBasicEqual(current, incoming));
        incoming.setShareTurnover("{\"turn\":1}");
        assertFalse(QuoteRevisionEquals.dailyBasicEqual(current, incoming));
    }

    @Test
    public void adjFactor_nullAndValueDiffer() {
        StockDaily current = new StockDaily();
        StockDaily incoming = new StockDaily();
        incoming.setAdjFactor(1.2);
        assertFalse(QuoteRevisionEquals.adjFactorEqual(current, incoming));
        current.setAdjFactor(1.2);
        assertTrue(QuoteRevisionEquals.adjFactorEqual(current, incoming));
    }

    @Test
    public void usStock_volumeChangeIsNotEqual() {
        UsStockDaily current = new UsStockDaily();
        current.setClose(1.0);
        current.setVolume(100L);
        UsStockDaily incoming = new UsStockDaily();
        incoming.setClose(1.0);
        incoming.setVolume(101L);
        assertFalse(QuoteRevisionEquals.usStockEqual(current, incoming));
        incoming.setVolume(100L);
        assertTrue(QuoteRevisionEquals.usStockEqual(current, incoming));
    }

    @Test
    public void usFund_unitNavChangeIsNotEqual() {
        UsFundNav current = new UsFundNav();
        current.setUnitNav(10.0);
        UsFundNav incoming = new UsFundNav();
        incoming.setUnitNav(10.1);
        assertFalse(QuoteRevisionEquals.usFundEqual(current, incoming));
        incoming.setUnitNav(10.0);
        assertTrue(QuoteRevisionEquals.usFundEqual(current, incoming));
    }
}

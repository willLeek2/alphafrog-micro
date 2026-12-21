package world.willfrog.alphafrogmicro.market.persistence.dao;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.Test;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;

import java.lang.reflect.Method;
import java.util.Locale;

import static org.junit.Assert.assertTrue;

public class QuoteOverwriteSqlTest {

    @Test
    public void lockStockDaily_usesForUpdate() throws Exception {
        Method method = StockQuoteDao.class.getMethod("lockByTsCodeAndTradeDate", String.class, long.class);
        String sql = String.join(" ", method.getAnnotation(Select.class).value()).toUpperCase(Locale.ROOT);
        assertTrue(sql.contains("FOR UPDATE"));
        assertTrue(sql.contains("TS_CODE"));
        assertTrue(sql.contains("TRADE_DATE"));
    }

    @Test
    public void archiveStockDaily_copiesRevisionAndWritesShanghaiArchiveTime() throws Exception {
        Method method = StockQuoteDao.class.getMethod("archiveCurrent", String.class, long.class);
        String sql = String.join(" ", method.getAnnotation(Insert.class).value());
        String upper = sql.toUpperCase(Locale.ROOT);
        assertTrue(upper.contains("ALPHAFROG_STOCK_DAILY_HISTORY"));
        assertTrue(upper.contains("COALESCE(DATA_REVISION, 0)"));
        assertTrue(sql.contains("timezone('Asia/Shanghai', now())"));
        assertTrue(upper.contains("ARCHIVED_AT"));
    }

    @Test
    public void bumpQuoteRevision_incrementsCoalesce() throws Exception {
        Method method = StockQuoteDao.class.getMethod(
                "updateQuoteColumnsAndBumpRevision",
                world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily.class);
        String sql = String.join(" ", method.getAnnotation(Update.class).value()).toUpperCase(Locale.ROOT);
        assertTrue(sql.contains("COALESCE(DATA_REVISION, 0) + 1"));
        assertTrue(sql.contains("WRITTEN_AT"));
    }

    @Test
    public void dailyBasicChanged_comparesJsonbInDatabase() throws Exception {
        Method method = StockQuoteDao.class.getMethod(
                "dailyBasicChanged",
                world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily.class);
        String sql = String.join(" ", method.getAnnotation(Select.class).value());
        String upper = sql.toUpperCase(Locale.ROOT);
        assertTrue(sql.contains("#{valuation}::jsonb"));
        assertTrue(sql.contains("#{shareTurnover}::jsonb"));
        assertTrue(upper.contains("IS DISTINCT FROM"));
    }

    @Test
    public void usStockUpsert_locksAndArchivesOnChange() throws Exception {
        Method method = UsStockDailyDao.class.getMethod(
                "upsert", world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily.class);
        String sql = String.join(" ", method.getAnnotation(Select.class).value());
        String upper = sql.toUpperCase(Locale.ROOT);
        assertTrue(upper.contains("FOR UPDATE"));
        assertTrue(upper.contains("ALPHAFROG_US_STOCK_DAILY_HISTORY"));
        assertTrue(upper.contains("IS DISTINCT FROM"));
        assertTrue(upper.contains("COALESCE(DATA_REVISION, 0)"));
        assertTrue(upper.contains("NOT EXISTS (SELECT 1 FROM LOCKED)"));
        assertTrue(sql.contains("::numeric(20,6)"));
        assertTrue(sql.contains("#{adjClose}::numeric(20,6)"));
    }

    @Test
    public void usFundUpsert_locksAndArchivesOnChange() throws Exception {
        Method method = UsFundNavDao.class.getMethod(
                "upsert", world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav.class);
        String sql = String.join(" ", method.getAnnotation(Select.class).value());
        String upper = sql.toUpperCase(Locale.ROOT);
        assertTrue(upper.contains("FOR UPDATE"));
        assertTrue(upper.contains("ALPHAFROG_US_FUND_NAV_HISTORY"));
        assertTrue(upper.contains("IS DISTINCT FROM"));
        assertTrue(upper.contains("NAV_DATE"));
        assertTrue(sql.contains("#{unitNav}::numeric(20,6)"));
    }
}

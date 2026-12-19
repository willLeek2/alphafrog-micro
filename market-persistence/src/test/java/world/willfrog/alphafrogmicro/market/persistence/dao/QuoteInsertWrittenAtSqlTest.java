package world.willfrog.alphafrogmicro.market.persistence.dao;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.junit.Test;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfAdjFactorDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfAdjFactor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;

import java.lang.reflect.Method;
import java.util.Locale;

import static org.junit.Assert.assertTrue;

public class QuoteInsertWrittenAtSqlTest {

    @Test
    public void stockDailyInsert_writesShanghaiNowAndRevisionOne() throws Exception {
        assertWritesCutoff(StockQuoteDao.class.getMethod("insertStockDaily", StockDaily.class));
        assertWritesCutoff(StockQuoteDao.class.getMethod("insertDailyBasicIfAbsent", StockDaily.class));
        assertWritesCutoff(StockQuoteDao.class.getMethod("insertAdjFactorIfAbsent", StockDaily.class));
    }

    @Test
    public void etfInserts_writeShanghaiNowAndRevisionOne() throws Exception {
        assertWritesCutoff(EtfDailyDao.class.getMethod("insertEtfDaily", EtfDaily.class));
        assertWritesCutoff(EtfAdjFactorDao.class.getMethod("insertEtfAdjFactor", EtfAdjFactor.class));
    }

    @Test
    public void indexAndFundInserts_writeShanghaiNowAndRevisionOne() throws Exception {
        assertWritesCutoff(IndexQuoteDao.class.getMethod("insertIndexDaily", IndexDaily.class));
        assertWritesCutoff(FundNavDao.class.getMethod("insertFundNav", FundNav.class));
    }

    @Test
    public void usInsertCtes_writeShanghaiNowAndRevisionOne() throws Exception {
        assertWritesCutoff(UsStockDailyDao.class.getMethod("upsert", UsStockDaily.class));
        assertWritesCutoff(UsFundNavDao.class.getMethod("upsert", UsFundNav.class));
    }

    private static void assertWritesCutoff(Method method) {
        String sql = sqlText(method);
        String upper = sql.toUpperCase(Locale.ROOT);
        assertTrue(method.getName() + " missing written_at", upper.contains("WRITTEN_AT"));
        assertTrue(method.getName() + " missing Shanghai now()", sql.contains("timezone('Asia/Shanghai', now())"));
        assertTrue(method.getName() + " missing data_revision 1 on insert",
                upper.contains("DATA_REVISION") && sql.contains(", 1"));
    }

    private static String sqlText(Method method) {
        Insert insert = method.getAnnotation(Insert.class);
        if (insert != null) {
            return String.join(" ", insert.value());
        }
        return String.join(" ", method.getAnnotation(Select.class).value());
    }
}

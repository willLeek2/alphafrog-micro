package world.willfrog.alphafrogmicro.asset.onexchange.meili;

import org.junit.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MeiliSearch 文档转换单元测试：主键编码为「资产前缀 + __DOT__」，原始 ts_code 保留，
 * 其余字段名与旧实现一致。
 */
public class OnExchangeMeiliSyncCoordinatorTest {

    @Test
    public void convertStockToMeiliDocument_encodesIdAndKeepsRawTsCode() {
        StockInfo stock = new StockInfo();
        stock.setTsCode("000001.SZ");
        stock.setSymbol("000001");
        stock.setName("平安银行");
        stock.setFullName("平安银行股份有限公司");
        stock.setEnName("Ping An Bank");
        stock.setArea("深圳");
        stock.setIndustry("银行");
        stock.setMarket("主板");
        stock.setExchange("SZSE");
        stock.setCnspell("PAYH");

        Map<String, Object> doc = OnExchangeMeiliSyncCoordinator.convertStockToMeiliDocument(stock);

        assertEquals("stock_000001__DOT__SZ", doc.get("id"));
        assertEquals("000001.SZ", doc.get("ts_code"));
        assertEquals("000001", doc.get("symbol"));
        assertEquals("平安银行", doc.get("name"));
        assertEquals("平安银行股份有限公司", doc.get("full_name"));
        assertEquals("Ping An Bank", doc.get("en_name"));
        assertEquals("深圳", doc.get("area"));
        assertEquals("银行", doc.get("industry"));
        assertEquals("主板", doc.get("market"));
        assertEquals("SZSE", doc.get("exchange"));
        assertEquals("PAYH", doc.get("cnspell"));
    }

    @Test
    public void convertIndexToMeiliDocument_encodesIdAndKeepsRawTsCode() {
        IndexInfo index = new IndexInfo();
        index.setTsCode("000300.SH");
        index.setName("沪深300");
        index.setFullName("沪深300指数");
        index.setMarket("SSE");
        index.setPublisher("中证指数有限公司");
        index.setIndexType("规模指数");
        index.setCategory("市场指数");
        index.setHasDaily(1);

        Map<String, Object> doc = OnExchangeMeiliSyncCoordinator.convertIndexToMeiliDocument(index);

        assertEquals("index_000300__DOT__SH", doc.get("id"));
        assertEquals("000300.SH", doc.get("ts_code"));
        assertEquals("沪深300", doc.get("name"));
        assertEquals("沪深300指数", doc.get("full_name"));
        assertEquals("SSE", doc.get("market"));
        assertEquals("中证指数有限公司", doc.get("publisher"));
        assertEquals("规模指数", doc.get("index_type"));
        assertEquals("市场指数", doc.get("category"));
        assertEquals(1, doc.get("has_daily"));
    }

    @Test
    public void convertIndexToMeiliDocument_nullHasDailyFallsBackToZero() {
        IndexInfo index = new IndexInfo();
        index.setTsCode("000905.SH");
        index.setName("中证500");

        Map<String, Object> doc = OnExchangeMeiliSyncCoordinator.convertIndexToMeiliDocument(index);

        assertEquals(0, doc.get("has_daily"));
    }

    @Test
    public void convertEtfToMeiliDocument_encodesIdAndKeepsRawTsCode() {
        EtfInfo etf = new EtfInfo();
        etf.setTsCode("510300.SH");
        etf.setName("沪深300ETF");
        etf.setFullName("华泰柏瑞沪深300交易型开放式指数证券投资基金");
        etf.setExchange("SSE");
        etf.setEtfType("股票型");
        etf.setIndexCode("000300.SH");
        etf.setIndexName("沪深300");
        etf.setMgrName("华泰柏瑞基金");
        etf.setListStatus("L");

        Map<String, Object> doc = OnExchangeMeiliSyncCoordinator.convertEtfToMeiliDocument(etf);

        assertEquals("etf_510300__DOT__SH", doc.get("id"));
        assertEquals("510300.SH", doc.get("ts_code"));
        assertEquals("沪深300ETF", doc.get("name"));
        assertEquals("华泰柏瑞沪深300交易型开放式指数证券投资基金", doc.get("full_name"));
        assertEquals("SSE", doc.get("exchange"));
        assertEquals("股票型", doc.get("etf_type"));
        assertEquals("000300.SH", doc.get("index_code"));
        assertEquals("沪深300", doc.get("index_name"));
        assertEquals("华泰柏瑞基金", doc.get("mgr_name"));
        assertEquals("L", doc.get("list_status"));
    }

    @Test
    public void checkTiingoTables_usesToRegclassForAllSixTablesAndToleratesMissing() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class))).thenReturn(null);
        OnExchangeMeiliSyncCoordinator coordinator = coordinatorWith(jdbcTemplate);

        coordinator.checkTiingoTables();

        verify(jdbcTemplate, times(6)).queryForObject(anyString(), eq(String.class));
    }

    @Test
    public void checkTiingoTables_databaseFailureDoesNotBreakStartup() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject(anyString(), eq(String.class)))
                .thenThrow(new DataAccessException("connection refused") {
                });
        OnExchangeMeiliSyncCoordinator coordinator = coordinatorWith(jdbcTemplate);

        coordinator.checkTiingoTables();

        verify(jdbcTemplate).queryForObject(anyString(), eq(String.class));
    }

    private static OnExchangeMeiliSyncCoordinator coordinatorWith(JdbcTemplate jdbcTemplate) {
        return new OnExchangeMeiliSyncCoordinator(
                mock(MeiliClientProvider.class),
                mock(StockInfoDao.class),
                mock(IndexInfoDao.class),
                mock(EtfInfoDao.class),
                jdbcTemplate);
    }
}

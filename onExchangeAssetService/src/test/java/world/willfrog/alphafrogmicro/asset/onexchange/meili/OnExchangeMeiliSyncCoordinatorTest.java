package world.willfrog.alphafrogmicro.asset.onexchange.meili;

import org.junit.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import world.willfrog.alphafrogmicro.common.component.MeiliSearchDataSyncService;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MeiliSearch 文档转换单元测试：境内索引主键编码为「资产前缀 + __DOT__」，
 * 美股 {@code us_stocks} 主键为 {@code toMeiliDotId}（{@code BRK-A.US} → {@code BRK-A__DOT__US}），
 * 原始 ts_code 保留。同步触发在 {@code isSyncing()} 为 true 时跳过。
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
    public void convertUsStockToMeiliDocument_usesDotIdWithoutPrefix() {
        UsStockInfo stock = new UsStockInfo();
        stock.setTsCode("BRK-A.US");
        stock.setTicker("BRK-A");
        stock.setName("Berkshire Hathaway");
        stock.setExchangeCode("NYSE");
        stock.setAssetType("Stock");
        stock.setIsActive(true);
        stock.setPriceCurrency("USD");

        Map<String, Object> doc = OnExchangeMeiliSyncCoordinator.convertUsStockToMeiliDocument(stock);

        assertEquals("BRK-A__DOT__US", doc.get("id"));
        assertEquals("BRK-A.US", doc.get("ts_code"));
        assertEquals("BRK-A", doc.get("ticker"));
        assertEquals("BRK-A", doc.get("symbol"));
        assertEquals("Berkshire Hathaway", doc.get("name"));
        assertEquals("NYSE", doc.get("exchange_code"));
        assertEquals("Stock", doc.get("asset_type"));
        assertEquals(true, doc.get("is_active"));
        assertEquals("USD", doc.get("price_currency"));
        assertFalse(String.valueOf(doc.get("id")).startsWith("us_stock_"));
    }

    @Test
    public void convertUsStockToMeiliDocument_encodesSpaceAndSlashInId() {
        UsStockInfo spaceStock = new UsStockInfo();
        spaceStock.setTsCode("ASRV 8-45 06-30-28.US");
        spaceStock.setTicker("ASRV 8-45 06-30-28");
        Map<String, Object> spaceDoc = OnExchangeMeiliSyncCoordinator.convertUsStockToMeiliDocument(spaceStock);
        assertEquals("ASRV__u0020__8-45__u0020__06-30-28__DOT__US", spaceDoc.get("id"));
        assertEquals("ASRV 8-45 06-30-28.US", spaceDoc.get("ts_code"));
        assertTrue(String.valueOf(spaceDoc.get("id")).matches("[A-Za-z0-9_-]+"));

        UsStockInfo slashStock = new UsStockInfo();
        slashStock.setTsCode("BC/PA.US");
        slashStock.setTicker("BC/PA");
        Map<String, Object> slashDoc = OnExchangeMeiliSyncCoordinator.convertUsStockToMeiliDocument(slashStock);
        assertEquals("BC__u002f__PA__DOT__US", slashDoc.get("id"));
        assertEquals("BC/PA.US", slashDoc.get("ts_code"));
        assertTrue(String.valueOf(slashDoc.get("id")).matches("[A-Za-z0-9_-]+"));
    }

    @Test
    public void triggerUsStocksFullSync_skipsWhenAlreadySyncing() {
        MeiliClientProvider meiliClientProvider = mock(MeiliClientProvider.class);
        when(meiliClientProvider.enabled()).thenReturn(true);
        UsStockInfoDao usStockInfoDao = mock(UsStockInfoDao.class);
        MeiliSearchDataSyncService syncService = mock(MeiliSearchDataSyncService.class);
        when(syncService.isSyncing()).thenReturn(true);
        OnExchangeMeiliSyncCoordinator coordinator = coordinatorWith(
                mock(JdbcTemplate.class), usStockInfoDao, meiliClientProvider);
        coordinator.setUsStockSyncService(syncService);

        boolean accepted = coordinator.triggerUsStocksFullSync();

        assertFalse(accepted);
        verify(usStockInfoDao, never()).getCount();
        verify(syncService, never()).asyncFullSync(any(), any(), anyInt());
    }

    @Test
    public void triggerUsStocksFullSync_startsWhenIdle() {
        MeiliClientProvider meiliClientProvider = mock(MeiliClientProvider.class);
        when(meiliClientProvider.enabled()).thenReturn(true);
        UsStockInfoDao usStockInfoDao = mock(UsStockInfoDao.class);
        when(usStockInfoDao.getCount()).thenReturn(12);
        MeiliSearchDataSyncService syncService = mock(MeiliSearchDataSyncService.class);
        when(syncService.isSyncing()).thenReturn(false);
        when(syncService.asyncFullSync(any(), any(), eq(12)))
                .thenReturn(CompletableFuture.completedFuture(MeiliSearchDataSyncService.SyncResult.success(12, 1)));
        OnExchangeMeiliSyncCoordinator coordinator = coordinatorWith(
                mock(JdbcTemplate.class), usStockInfoDao, meiliClientProvider);
        coordinator.setUsStockSyncService(syncService);

        boolean accepted = coordinator.triggerUsStocksFullSync();

        assertTrue(accepted);
        verify(usStockInfoDao).getCount();
        verify(syncService).asyncFullSync(any(), any(), eq(12));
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
        return coordinatorWith(jdbcTemplate, mock(UsStockInfoDao.class), mock(MeiliClientProvider.class));
    }

    private static OnExchangeMeiliSyncCoordinator coordinatorWith(JdbcTemplate jdbcTemplate,
                                                                  UsStockInfoDao usStockInfoDao,
                                                                  MeiliClientProvider meiliClientProvider) {
        return new OnExchangeMeiliSyncCoordinator(
                meiliClientProvider,
                mock(StockInfoDao.class),
                mock(IndexInfoDao.class),
                mock(EtfInfoDao.class),
                usStockInfoDao,
                jdbcTemplate);
    }
}

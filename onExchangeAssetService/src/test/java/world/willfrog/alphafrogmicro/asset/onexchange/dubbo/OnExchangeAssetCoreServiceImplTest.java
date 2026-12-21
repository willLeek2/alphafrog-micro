package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfAdjFactorsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfAdjFactorsResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfShareSizesRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfShareSizesResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.TriggerSearchIndexSyncRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.TriggerSearchIndexSyncResponse;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.OnExchangeMeiliSyncCoordinator;
import world.willfrog.alphafrogmicro.asset.onexchange.query.EtfQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.IndexQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.crypto.CryptoDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.fx.FxDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockInfoDao;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.crypto.CryptoDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfAdjFactor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.fx.FxDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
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
 * 场内资产核心服务单元测试：三类标的精确查询、跨市场检索、日线骨架行标记、
 * ETF 份额规模映射，以及 Tiingo 缺表（SQLState 42P01）安全返回空、其它数据库异常继续抛。
 */
public class OnExchangeAssetCoreServiceImplTest {

    private StockQueryService stockQueryService;
    private IndexQueryService indexQueryService;
    private EtfQueryService etfQueryService;
    private UsStockInfoDao usStockInfoDao;
    private UsStockDailyDao usStockDailyDao;
    private FxDailyDao fxDailyDao;
    private CryptoDailyDao cryptoDailyDao;
    private MeiliClientProvider meiliClientProvider;
    private OnExchangeMeiliSyncCoordinator meiliSyncCoordinator;
    private OnExchangeAssetCoreServiceImpl service;

    private OnExchangeAssetCoreServiceImpl newService() {
        stockQueryService = mock(StockQueryService.class);
        indexQueryService = mock(IndexQueryService.class);
        etfQueryService = mock(EtfQueryService.class);
        usStockInfoDao = mock(UsStockInfoDao.class);
        usStockDailyDao = mock(UsStockDailyDao.class);
        fxDailyDao = mock(FxDailyDao.class);
        cryptoDailyDao = mock(CryptoDailyDao.class);
        meiliClientProvider = mock(MeiliClientProvider.class);
        meiliSyncCoordinator = mock(OnExchangeMeiliSyncCoordinator.class);
        when(meiliClientProvider.enabled()).thenReturn(false);
        return new OnExchangeAssetCoreServiceImpl(stockQueryService, indexQueryService, etfQueryService,
                usStockInfoDao, usStockDailyDao, fxDailyDao, cryptoDailyDao,
                meiliClientProvider, meiliSyncCoordinator);
    }

    private StockInfo stockInfo() {
        StockInfo stock = new StockInfo();
        stock.setTsCode("000001.SZ");
        stock.setSymbol("000001");
        stock.setName("平安银行");
        stock.setArea("深圳");
        stock.setIndustry("银行");
        stock.setFullName("平安银行股份有限公司");
        stock.setEnName("Ping An Bank");
        stock.setCnspell("PAYH");
        stock.setMarket("主板");
        stock.setExchange("SZSE");
        stock.setCurrType("CNY");
        stock.setListStatus("L");
        stock.setListDate(19910403L);
        stock.setIsHs("S");
        return stock;
    }

    private EtfInfo etfInfo() {
        EtfInfo etf = new EtfInfo();
        etf.setTsCode("510300.SH");
        etf.setName("沪深300ETF");
        etf.setFullName("华泰柏瑞沪深300交易型开放式指数证券投资基金");
        etf.setExchange("SSE");
        etf.setMgrName("华泰柏瑞基金");
        etf.setListStatus("L");
        etf.setEtfType("股票型");
        etf.setIndexCode("000300.SH");
        etf.setIndexName("沪深300");
        etf.setListDate(20120504L);
        etf.setSetupDate(20120504L);
        return etf;
    }

    private IndexInfo indexInfo() {
        IndexInfo index = new IndexInfo();
        index.setTsCode("000300.SH");
        index.setName("沪深300");
        index.setFullName("沪深300指数");
        index.setMarket("SSE");
        index.setPublisher("中证指数有限公司");
        index.setIndexType("规模指数");
        index.setCategory("市场指数");
        index.setBaseDate(20041231L);
        index.setBasePoint(1000.0);
        index.setListDate(20050408L);
        index.setWeightRule("自由流通市值加权");
        index.setDesc("反映沪深两市大盘股表现");
        return index;
    }

    private UsStockInfo usStockInfo() {
        UsStockInfo usStock = new UsStockInfo();
        usStock.setTsCode("AAPL.US");
        usStock.setTicker("AAPL");
        usStock.setName("Apple Inc");
        usStock.setExchangeCode("NASDAQ");
        usStock.setPriceCurrency("USD");
        usStock.setDescription("Consumer electronics");
        usStock.setStartDate(LocalDate.of(2026, 3, 8));
        usStock.setPermaTicker("AAPL");
        usStock.setOpenFigi("BBG000B9XRY4");
        return usStock;
    }

    private DataAccessException missingTableException() {
        SQLException sqlException = new SQLException(
                "ERROR: relation \"alphafrog_fx_daily\" does not exist", "42P01");
        return new DataAccessResourceFailureException("bad SQL grammar", sqlException);
    }

    private DataAccessException otherDatabaseException() {
        return new DataAccessResourceFailureException(
                "connection refused", new SQLException("connection refused", "08006"));
    }

    @Test
    public void getAssetInfo_stock_mapsAllAvailableFields() {
        service = newService();
        when(stockQueryService.findStockInfoByTsCode("000001.SZ"))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .build());

        assertTrue(response.hasItem());
        AssetInfoItem item = response.getItem();
        assertEquals("stock", item.getAssetType());
        assertEquals("000001.SZ", item.getTsCode());
        assertEquals("平安银行", item.getName());
        assertEquals("000001", item.getSymbol());
        assertEquals("银行", item.getIndustry());
        assertEquals("SZSE", item.getExchange());
        assertEquals("CNY", item.getCurrType());
        assertTrue(item.hasListDate());
        assertEquals(19910403L, item.getListDate());
        assertFalse(item.hasDelistDate());
    }

    @Test
    public void getAssetInfo_etf_mapsEtfSpecificFields() {
        service = newService();
        when(etfQueryService.findEtfInfoByTsCode("510300.SH")).thenReturn(etfInfo());

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("510300.SH")
                .setAssetType("etf")
                .build());

        assertTrue(response.hasItem());
        AssetInfoItem item = response.getItem();
        assertEquals("etf", item.getAssetType());
        assertEquals("510300.SH", item.getTsCode());
        assertEquals("510300", item.getSymbol());
        assertEquals("华泰柏瑞基金", item.getMgrName());
        assertEquals("股票型", item.getEtfType());
        assertEquals("000300.SH", item.getIndexCode());
        assertTrue(item.hasSetupDate());
    }

    @Test
    public void getAssetInfo_index_mapsIndexSpecificFields() {
        service = newService();
        when(indexQueryService.findIndexInfoByTsCode("000300.SH")).thenReturn(indexInfo());

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("000300.SH")
                .setAssetType("index")
                .build());

        assertTrue(response.hasItem());
        AssetInfoItem item = response.getItem();
        assertEquals("index", item.getAssetType());
        assertEquals("000300.SH", item.getTsCode());
        assertEquals("沪深300指数", item.getFullName());
        assertEquals("中证指数有限公司", item.getPublisher());
        assertTrue(item.hasBaseDate());
        assertTrue(item.hasBasePoint());
        assertEquals(1000.0, item.getBasePoint(), 0.000001);
        assertEquals("反映沪深两市大盘股表现", item.getDescription());
    }

    @Test
    public void getAssetInfo_assetTypeEmpty_infersIndexWhenNotStockOrEtf() {
        service = newService();
        when(etfQueryService.findEtfInfoByTsCode("000300.SH")).thenReturn(null);
        when(stockQueryService.findStockInfoByTsCode("000300.SH")).thenReturn(new ArrayList<>());
        when(indexQueryService.findIndexInfoByTsCode("000300.SH")).thenReturn(indexInfo());

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("000300.SH")
                .build());

        assertTrue(response.hasItem());
        assertEquals("index", response.getItem().getAssetType());
    }

    @Test
    public void getAssetInfo_usStock_mapsExchangeCurrencyDescriptionListDateAndExtended() {
        service = newService();
        when(usStockInfoDao.getByTsCode("AAPL.US")).thenReturn(usStockInfo());

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("AAPL.US")
                .build());

        assertTrue(response.hasItem());
        AssetInfoItem item = response.getItem();
        assertEquals("stock", item.getAssetType());
        assertEquals("AAPL.US", item.getTsCode());
        assertEquals("AAPL", item.getSymbol());
        assertEquals("NASDAQ", item.getExchange());
        assertEquals("USD", item.getCurrType());
        assertEquals("Consumer electronics", item.getDescription());
        assertEquals(MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2026, 3, 8)), item.getListDate());
        assertTrue(item.getExtended().contains("\"perma_ticker\":\"AAPL\""));
        assertTrue(item.getExtended().contains("\"open_figi\":\"BBG000B9XRY4\""));
        verify(stockQueryService, never()).findStockInfoByTsCode(anyString());
    }

    @Test
    public void getAssetInfo_fx_looksUpDailyTableByExactCode() {
        service = newService();
        FxDaily fxDaily = new FxDaily();
        fxDaily.setTsCode("USDCNY.FX");
        fxDaily.setTicker("USDCNY");
        when(fxDailyDao.getLatestByTsCode("USDCNY.FX", 1)).thenReturn(new ArrayList<>(List.of(fxDaily)));

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("USDCNY.FX")
                .build());

        assertTrue(response.hasItem());
        assertEquals("fx", response.getItem().getAssetType());
        assertEquals("USDCNY", response.getItem().getSymbol());
    }

    @Test
    public void getAssetInfo_crypto_looksUpDailyTableByExactCode() {
        service = newService();
        CryptoDaily cryptoDaily = new CryptoDaily();
        cryptoDaily.setTsCode("BTCUSD.CRYPTO");
        cryptoDaily.setTicker("BTCUSD");
        cryptoDaily.setQuoteCurrency("USD");
        when(cryptoDailyDao.getLatestByTsCode("BTCUSD.CRYPTO", 1))
                .thenReturn(new ArrayList<>(List.of(cryptoDaily)));

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("BTCUSD.CRYPTO")
                .setAssetType("crypto")
                .build());

        assertTrue(response.hasItem());
        assertEquals("crypto", response.getItem().getAssetType());
        assertEquals("USD", response.getItem().getCurrType());
    }

    @Test
    public void searchAssets_marketScopeCn_searchesStockAndEtf() {
        service = newService();
        when(stockQueryService.searchStocks("平安", 20))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));
        when(etfQueryService.searchEtfs("平安", 20))
                .thenReturn(new ArrayList<>(List.of(etfInfo())));

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("平安")
                .setMarketScope("cn")
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals("000001.SZ", response.getItems(0).getTsCode());
        assertEquals("510300.SH", response.getItems(1).getTsCode());
        verify(usStockInfoDao, never()).searchByKeyword(anyString(), anyInt(), anyInt());
        verify(usStockInfoDao, never()).getByTsCode(anyString());
    }

    @Test
    public void searchAssets_cnDatabaseSearch_mapsRowDelistWithoutDedicatedQuery() {
        service = newService();
        StockInfo listed = stockInfo();
        listed.setDelistDate(20200101L);
        StockInfo omitted = stockInfo();
        omitted.setTsCode("000002.SZ");
        omitted.setDelistDate(0L);
        when(stockQueryService.searchStocks("平安", 20))
                .thenReturn(new ArrayList<>(List.of(listed, omitted)));

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("平安")
                .setMarketScope("cn")
                .addAssetTypes("stock")
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(20200101L, response.getItems(0).getDelistDate());
        assertFalse(response.getItems(1).hasDelistDate());
        verify(stockQueryService, never()).getEarliestPositiveDelistDate(anyString());
    }

    @Test
    public void searchAssets_marketScopeUs_usesMeiliHits() throws Exception {
        service = newService();
        HashMap<String, Object> hit = new HashMap<>();
        hit.put("ts_code", "AAPL.US");
        hit.put("ticker", "AAPL");
        hit.put("name", "Apple Inc");
        hit.put("exchange_code", "NASDAQ");
        hit.put("price_currency", "USD");
        stubUsStocksMeiliHits(List.of(hit));

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("Apple")
                .setMarketScope("us")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("AAPL.US", response.getItems(0).getTsCode());
        assertEquals("AAPL", response.getItems(0).getSymbol());
        assertEquals("USD", response.getItems(0).getCurrType());
        verify(stockQueryService, never()).searchStocks(anyString(), anyInt());
        verify(etfQueryService, never()).searchEtfs(anyString(), anyInt());
        verify(usStockInfoDao, never()).getByTsCode(anyString());
    }

    @Test
    public void searchAssets_meiliZeroHits_fallsBackToExactTsCode() {
        service = newService();
        when(usStockInfoDao.getByTsCode("AAPL.US")).thenReturn(usStockInfo());

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("AAPL.US")
                .setMarketScope("us")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("AAPL.US", response.getItems(0).getTsCode());
        verify(usStockInfoDao).getByTsCode("AAPL.US");
        verify(usStockInfoDao, never()).searchByKeyword(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchAssets_percentQuery_skipsMeiliAndUsesSqlLimit() {
        service = newService();
        when(meiliClientProvider.enabled()).thenReturn(true);
        when(usStockInfoDao.getAll(0, 20)).thenReturn(new ArrayList<>(List.of(usStockInfo())));

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("%")
                .setMarketScope("us")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("AAPL.US", response.getItems(0).getTsCode());
        verify(usStockInfoDao).getAll(0, 20);
        verify(meiliClientProvider, never()).getClient();
    }

    @Test
    public void searchAssets_fxAssetType_returnsEmptyWithoutKeywordSearch() {
        service = newService();

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("USD")
                .setMarketScope("us")
                .addAssetTypes("fx")
                .build());

        assertEquals(0, response.getItemsCount());
        verify(fxDailyDao, never()).getLatestByTsCode(anyString(), anyInt());
        verify(usStockInfoDao, never()).getByTsCode(anyString());
    }

    @Test
    public void searchAssets_usTableMissing_returnsCnResultsOnly() {
        service = newService();
        when(stockQueryService.searchStocks("平安", 20))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));
        when(etfQueryService.searchEtfs("平安", 20)).thenReturn(new ArrayList<>());
        when(usStockInfoDao.getByTsCode("平安")).thenThrow(missingTableException());

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("平安")
                .setMarketScope("all")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000001.SZ", response.getItems(0).getTsCode());
    }

    @Test
    public void getAssetDaily_stockWithFullOhlc_setsHasOhlcTrue() {
        service = newService();
        StockDaily daily = new StockDaily();
        daily.setTsCode("000001.SZ");
        daily.setTradeDate(20240102L);
        daily.setOpen(10.0);
        daily.setHigh(10.5);
        daily.setLow(9.9);
        daily.setClose(10.2);
        daily.setVol(1000.0);
        when(stockQueryService.getStockDailyByTsCodeAndDateRange("000001.SZ", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(daily)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        assertEquals(1, response.getItemsCount());
        AssetDailyItem item = response.getItems(0);
        assertTrue(item.getHasOhlc());
        assertEquals("CNY", item.getCurrency());
        assertTrue(item.hasOpen());
        assertTrue(item.hasClose());
        assertFalse(item.hasPreClose());
        assertFalse(item.hasAdjFactor());
        assertFalse(item.hasWrittenAt());
        assertFalse(item.hasDataRevision());
    }

    @Test
    public void getAssetDaily_skeletonRowWithoutPrices_setsHasOhlcFalseAndKeepsOptionalColumns() {
        service = newService();
        StockDaily daily = new StockDaily();
        daily.setTsCode("000001.SZ");
        daily.setTradeDate(20240102L);
        // 骨架行：只写了估值/复权因子，四价全部为空
        daily.setAdjFactor(2.5);
        daily.setValuation("{\"pe_ttm\": 10.5}");
        daily.setShareTurnover("{\"turnover_rate\": 0.8}");
        when(stockQueryService.getStockDailyByTsCodeAndDateRange("000001.SZ", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(daily)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .addIncludeColumns("adj_factor")
                .addIncludeColumns("valuation")
                .addIncludeColumns("share_turnover")
                .build());

        assertEquals(1, response.getItemsCount());
        AssetDailyItem item = response.getItems(0);
        assertFalse(item.getHasOhlc());
        assertFalse(item.hasOpen());
        assertFalse(item.hasHigh());
        assertFalse(item.hasLow());
        assertFalse(item.hasClose());
        assertTrue(item.hasAdjFactor());
        assertEquals(2.5, item.getAdjFactor(), 0.000001);
        assertEquals("{\"pe_ttm\": 10.5}", item.getValuation());
        assertEquals("{\"turnover_rate\": 0.8}", item.getShareTurnover());
    }

    @Test
    public void getAssetDaily_includeColumnsAbsent_doesNotReturnOptionalColumns() {
        service = newService();
        StockDaily daily = new StockDaily();
        daily.setTsCode("000001.SZ");
        daily.setTradeDate(20240102L);
        daily.setOpen(10.0);
        daily.setHigh(10.5);
        daily.setLow(9.9);
        daily.setClose(10.2);
        daily.setAdjFactor(2.5);
        daily.setValuation("{\"pe_ttm\": 10.5}");
        when(stockQueryService.getStockDailyByTsCodeAndDateRange("000001.SZ", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(daily)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        AssetDailyItem item = response.getItems(0);
        assertTrue(item.getHasOhlc());
        assertFalse(item.hasAdjFactor());
        assertEquals("", item.getValuation());
    }

    @Test
    public void getAssetDaily_usStock_mapsNewYorkWinterAndSummerDatesAndAlwaysSetsAdjClose() {
        service = newService();
        LocalDate winter = LocalDate.of(2026, 3, 8);
        LocalDate summer = LocalDate.of(2026, 11, 1);
        long winterMillis = MarketDateMillis.toNewYorkEpochMilli(winter);
        long summerMillis = MarketDateMillis.toNewYorkEpochMilli(summer);
        UsStockDaily winterRow = usStockDaily("AAPL.US", winter, 1.0, 10.0, 1000L);
        UsStockDaily summerRow = usStockDaily("AAPL.US", summer, 2.0, 20.0, 2000L);
        when(usStockDailyDao.getByTsCodeAndDateRange("AAPL.US", winter, summer))
                .thenReturn(new ArrayList<>(List.of(winterRow, summerRow)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("AAPL.US")
                .setAssetType("us_stock")
                .setStartDate(winterMillis)
                .setEndDate(summerMillis)
                .addIncludeColumns("div_cash")
                .addIncludeColumns("split_factor")
                .build());

        assertEquals(2, response.getItemsCount());
        AssetDailyItem winterItem = response.getItems(0);
        assertEquals(winterMillis, winterItem.getTradeDate());
        assertEquals(1.0, winterItem.getClose(), 0.000001);
        assertEquals(10.0, winterItem.getAdjClose(), 0.000001);
        assertEquals("raw_ohlc", winterItem.getPriceMode());
        assertEquals(1000.0, winterItem.getVol(), 0.000001);
        assertTrue(winterItem.hasDivCash());
        assertTrue(winterItem.hasSplitFactor());
        AssetDailyItem summerItem = response.getItems(1);
        assertEquals(summerMillis, summerItem.getTradeDate());
        assertEquals(2.0, summerItem.getClose(), 0.000001);
        assertEquals(20.0, summerItem.getAdjClose(), 0.000001);
    }

    @Test
    public void getAssetDaily_usStock_adjustedPutsCrspPricesIntoOhlcAndKeepsAdjClose() {
        service = newService();
        LocalDate winter = LocalDate.of(2026, 3, 8);
        long winterMillis = MarketDateMillis.toNewYorkEpochMilli(winter);
        UsStockDaily daily = usStockDaily("AAPL.US", winter, 1.0, 15.0, 1000L);
        daily.setAdjOpen(10.0);
        daily.setAdjHigh(20.0);
        daily.setAdjLow(5.0);
        daily.setAdjClose(15.0);
        when(usStockDailyDao.getByTsCodeAndDateRange("AAPL.US", winter, winter))
                .thenReturn(new ArrayList<>(List.of(daily)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("AAPL.US")
                .setAssetType("us_stock")
                .setStartDate(winterMillis)
                .setEndDate(winterMillis)
                .setPriceMode("adjusted")
                .build());

        AssetDailyItem item = response.getItems(0);
        assertEquals("adjusted", item.getPriceMode());
        assertEquals(10.0, item.getOpen(), 0.000001);
        assertEquals(20.0, item.getHigh(), 0.000001);
        assertEquals(5.0, item.getLow(), 0.000001);
        assertEquals(15.0, item.getClose(), 0.000001);
        assertEquals(15.0, item.getAdjClose(), 0.000001);
        assertFalse(item.hasDivCash());
        assertFalse(item.hasSplitFactor());
    }

    @Test
    public void getAssetDaily_usStock_normalizesDotShareClassAndLowercase() {
        service = newService();
        LocalDate day = LocalDate.of(2024, 7, 3);
        long millis = MarketDateMillis.toNewYorkEpochMilli(day);
        UsStockDaily daily = usStockDaily("BRK-A.US", day, 1.0, 1.0, 1L);
        when(usStockDailyDao.getByTsCodeAndDateRange("BRK-A.US", day, day))
                .thenReturn(new ArrayList<>(List.of(daily)));

        GetAssetDailyResponse dotted = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("BRK.A.US")
                .setAssetType("us_stock")
                .setStartDate(millis)
                .setEndDate(millis)
                .build());
        assertEquals(1, dotted.getItemsCount());

        GetAssetDailyResponse lower = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("brk-a.us")
                .setAssetType("us_stock")
                .setStartDate(millis)
                .setEndDate(millis)
                .build());
        assertEquals(1, lower.getItemsCount());
        verify(usStockDailyDao, times(2)).getByTsCodeAndDateRange("BRK-A.US", day, day);
    }

    @Test
    public void getAssetInfo_bareShareClassAndTickerDefaultToUsStock() {
        service = newService();
        UsStockInfo brk = usStockInfo();
        brk.setTsCode("BRK-A.US");
        brk.setTicker("BRK-A");
        when(usStockInfoDao.getByTsCode("BRK-A.US")).thenReturn(brk);
        when(usStockInfoDao.getByTsCode("AAPL.US")).thenReturn(usStockInfo());

        GetAssetInfoResponse brkResponse = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("BRK.A")
                .build());
        assertTrue(brkResponse.hasItem());
        assertEquals("BRK-A.US", brkResponse.getItem().getTsCode());

        GetAssetInfoResponse aaplResponse = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("AAPL")
                .build());
        assertTrue(aaplResponse.hasItem());
        assertEquals("AAPL.US", aaplResponse.getItem().getTsCode());
        verify(stockQueryService, never()).findStockInfoByTsCode(anyString());
    }

    @Test
    public void getAssetDaily_bareShareClassAndTickerDefaultToUsStock() {
        service = newService();
        LocalDate day = LocalDate.of(2024, 7, 3);
        long millis = MarketDateMillis.toNewYorkEpochMilli(day);
        when(usStockDailyDao.getByTsCodeAndDateRange("BRK-A.US", day, day))
                .thenReturn(new ArrayList<>(List.of(usStockDaily("BRK-A.US", day, 1.0, 1.0, 1L))));
        when(usStockDailyDao.getByTsCodeAndDateRange("AAPL.US", day, day))
                .thenReturn(new ArrayList<>(List.of(usStockDaily("AAPL.US", day, 1.0, 1.0, 1L))));

        GetAssetDailyResponse brk = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("BRK.A")
                .setStartDate(millis)
                .setEndDate(millis)
                .build());
        assertEquals(1, brk.getItemsCount());
        assertEquals("BRK-A.US", brk.getItems(0).getTsCode());

        GetAssetDailyResponse aapl = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("AAPL")
                .setStartDate(millis)
                .setEndDate(millis)
                .build());
        assertEquals(1, aapl.getItemsCount());
        verify(usStockDailyDao).getByTsCodeAndDateRange("BRK-A.US", day, day);
        verify(usStockDailyDao).getByTsCodeAndDateRange("AAPL.US", day, day);
    }

    @Test
    public void getAssetDaily_usTableMissing_returnsEmpty() {
        service = newService();
        when(usStockDailyDao.getByTsCodeAndDateRange(anyString(), any(LocalDate.class), any(LocalDate.class)))
                .thenThrow(missingTableException());

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("AAPL.US")
                .setAssetType("us_stock")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void getAssetDaily_fx_routesToFxDailyAndConvertsUtcDates() {
        service = newService();
        LocalDate winter = LocalDate.of(2026, 3, 8);
        LocalDate summer = LocalDate.of(2026, 11, 1);
        long winterMillis = MarketDateMillis.toUtcEpochMilli(winter);
        long summerMillis = MarketDateMillis.toUtcEpochMilli(summer);
        FxDaily winterRow = new FxDaily();
        winterRow.setTsCode("USDCNY.FX");
        winterRow.setTradeDate(winter);
        winterRow.setOpen(7.1);
        winterRow.setHigh(7.2);
        winterRow.setLow(7.0);
        winterRow.setClose(7.15);
        winterRow.setCreatedAt(Instant.parse("2026-01-05T07:00:00Z"));
        FxDaily summerRow = new FxDaily();
        summerRow.setTsCode("USDCNY.FX");
        summerRow.setTradeDate(summer);
        summerRow.setClose(7.3);
        when(fxDailyDao.getByTsCodeAndDateRange("USDCNY.FX", winter, summer))
                .thenReturn(new ArrayList<>(List.of(winterRow, summerRow)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("USDCNY.FX")
                .setAssetType("fx")
                .setStartDate(winterMillis)
                .setEndDate(summerMillis)
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals("fx", response.getItems(0).getAssetType());
        assertEquals(winterMillis, response.getItems(0).getTradeDate());
        assertEquals(summerMillis, response.getItems(1).getTradeDate());
        assertEquals(7.15, response.getItems(0).getClose(), 0.000001);
        assertEquals("2026-01-05T15:00:00+08:00", response.getItems(0).getCreatedAt());
        assertEquals("", response.getItems(1).getCreatedAt());
    }

    @Test
    public void getAssetDaily_crypto_mapsCreatedAt() {
        service = newService();
        LocalDate day = LocalDate.of(2026, 3, 8);
        long millis = MarketDateMillis.toUtcEpochMilli(day);
        CryptoDaily row = new CryptoDaily();
        row.setTsCode("BTCUSD.CRYPTO");
        row.setTradeDate(day);
        row.setClose(68000.0);
        row.setCreatedAt(Instant.parse("2026-01-05T07:00:00Z"));
        when(cryptoDailyDao.getByTsCodeAndDateRange("BTCUSD.CRYPTO", day, day))
                .thenReturn(new ArrayList<>(List.of(row)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("BTCUSD.CRYPTO")
                .setAssetType("crypto")
                .setStartDate(millis)
                .setEndDate(millis)
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("crypto", response.getItems(0).getAssetType());
        assertEquals("2026-01-05T15:00:00+08:00", response.getItems(0).getCreatedAt());
    }

    @Test
    public void getEtfShareSizes_mapsOptionalValues() {
        service = newService();
        EtfShareSize shareSize = new EtfShareSize();
        shareSize.setTsCode("510300.SH");
        shareSize.setTradeDate(20240102L);
        shareSize.setEtfName("沪深300ETF");
        shareSize.setTotalShare(1000000.0);
        shareSize.setTotalSize(4000000.0);
        shareSize.setNav(4.0);
        shareSize.setExchange("SSE");
        when(etfQueryService.getEtfShareSizesByTsCodeAndDateRange("510300.SH", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(shareSize)));

        GetEtfShareSizesResponse response = service.getEtfShareSizes(GetEtfShareSizesRequest.newBuilder()
                .setTsCode("510300.SH")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("510300.SH", response.getItems(0).getTsCode());
        assertEquals("沪深300ETF", response.getItems(0).getEtfName());
        assertTrue(response.getItems(0).hasTotalShare());
        assertTrue(response.getItems(0).hasTotalSize());
        assertTrue(response.getItems(0).hasNav());
        assertFalse(response.getItems(0).hasClose());
    }

    @Test
    public void getFxDaily_tableMissing_returnsEmpty() {
        service = newService();
        when(fxDailyDao.getByTsCodeAndDateRange(anyString(), any(LocalDate.class), any(LocalDate.class)))
                .thenThrow(missingTableException());

        GetFxDailyResponse response = service.getFxDaily(GetFxDailyRequest.newBuilder()
                .setTsCode("USDCNH")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void getFxDaily_otherDatabaseException_rethrows() {
        service = newService();
        when(fxDailyDao.getByTsCodeAndDateRange(anyString(), any(LocalDate.class), any(LocalDate.class)))
                .thenThrow(otherDatabaseException());

        assertThrows(DataAccessException.class, () -> service.getFxDaily(GetFxDailyRequest.newBuilder()
                .setTsCode("USDCNH")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build()));
    }

    @Test
    public void getCryptoDaily_tableMissing_returnsEmpty() {
        service = newService();
        when(cryptoDailyDao.getByTsCodeAndDateRange(anyString(), any(LocalDate.class), any(LocalDate.class)))
                .thenThrow(missingTableException());

        GetCryptoDailyResponse response = service.getCryptoDaily(GetCryptoDailyRequest.newBuilder()
                .setTsCode("BTC")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void triggerUsStocksIndexSync_whenSyncing_returnsAcceptedFalse() {
        service = newService();
        when(meiliSyncCoordinator.triggerUsStocksFullSyncDetailed()).thenReturn(
                new OnExchangeMeiliSyncCoordinator.SyncTriggerResult(false, "us_stocks sync is already running"));

        TriggerSearchIndexSyncResponse response = service.triggerUsStocksIndexSync(
                TriggerSearchIndexSyncRequest.newBuilder().build());

        assertFalse(response.getAccepted());
        assertEquals("us_stocks sync is already running", response.getReason());
    }

    @Test
    public void triggerUsStocksIndexSync_whenIdle_returnsAcceptedTrue() {
        service = newService();
        when(meiliSyncCoordinator.triggerUsStocksFullSyncDetailed()).thenReturn(
                new OnExchangeMeiliSyncCoordinator.SyncTriggerResult(true, ""));

        TriggerSearchIndexSyncResponse response = service.triggerUsStocksIndexSync(
                TriggerSearchIndexSyncRequest.newBuilder().build());

        assertTrue(response.getAccepted());
    }

    @Test
    public void isMissingTable_columnDoesNotExistIsNotTreatedAsMissingTable() {
        assertFalse(OnExchangeAssetCoreServiceImpl.isMissingTable(new DataAccessResourceFailureException(
                "ERROR: column \"close\" of relation \"alphafrog_us_stock_daily\" does not exist")));
    }

    @Test
    public void isMissingTable_operatorDoesNotExistIsNotTreatedAsMissingTable() {
        assertFalse(OnExchangeAssetCoreServiceImpl.isMissingTable(new DataAccessResourceFailureException(
                "ERROR: operator does not exist: text = integer")));
    }

    private UsStockDaily usStockDaily(String tsCode, LocalDate tradeDate, double close, double adjClose, long volume) {
        UsStockDaily daily = new UsStockDaily();
        daily.setTsCode(tsCode);
        daily.setTradeDate(tradeDate);
        daily.setOpen(close);
        daily.setHigh(close);
        daily.setLow(close);
        daily.setClose(close);
        daily.setAdjClose(adjClose);
        daily.setVolume(volume);
        daily.setDivCash(0.01);
        daily.setSplitFactor(1.0);
        return daily;
    }

    private void stubUsStocksMeiliHits(List<HashMap<String, Object>> hits) throws Exception {
        when(meiliClientProvider.enabled()).thenReturn(true);
        Index index = mock(Index.class);
        Client client = mock(Client.class);
        when(meiliClientProvider.getClient()).thenReturn(client);
        when(client.index("us_stocks")).thenReturn(index);
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(new ArrayList<>(hits));
        when(index.search(any(SearchRequest.class))).thenReturn(searchResult);
    }

    @Test
    public void getAssetDaily_stockCutoffDoesNotDropRowsWrittenAfterDecisionTime() {
        service = newService();
        StockDaily visible = new StockDaily();
        visible.setTsCode("000001.SZ");
        visible.setTradeDate(20240102L);
        visible.setClose(10.0);
        visible.setWrittenAt(LocalDateTime.of(2026, 1, 5, 14, 0, 0));
        visible.setDataRevision(1L);
        StockDaily later = new StockDaily();
        later.setTsCode("000001.SZ");
        later.setTradeDate(20240103L);
        later.setClose(10.5);
        later.setWrittenAt(LocalDateTime.of(2026, 1, 5, 16, 0, 0));
        StockDaily noTime = new StockDaily();
        noTime.setTsCode("000001.SZ");
        noTime.setTradeDate(20240104L);
        noTime.setClose(10.8);
        when(stockQueryService.getStockDailyByTsCodeAndDateRange("000001.SZ", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(visible, later, noTime)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .setDecisionTime("2026-01-05T15:00:00+08:00")
                .build());

        assertEquals(3, response.getItemsCount());
        assertEquals(20240102L, response.getItems(0).getTradeDate());
        assertEquals("2026-01-05T14:00:00+08:00", response.getItems(0).getWrittenAt());
        assertEquals(1, response.getItems(0).getDataRevision());
        assertEquals("", response.getItems(0).getCreatedAt());
        assertEquals(20240103L, response.getItems(1).getTradeDate());
        assertEquals("2026-01-05T16:00:00+08:00", response.getItems(1).getWrittenAt());
        assertEquals(20240104L, response.getItems(2).getTradeDate());
        assertFalse(response.getItems(2).hasWrittenAt());
        assertEquals("", response.getItems(2).getCreatedAt());
    }

    @Test
    public void getAssetDaily_etfCutoffDropsRowsWrittenAfterDecisionTime() {
        service = newService();
        EtfDaily visible = new EtfDaily();
        visible.setTsCode("510300.SH");
        visible.setTradeDate(20240102L);
        visible.setClose(4.2);
        visible.setWrittenAt(LocalDateTime.of(2026, 1, 5, 14, 0, 0));
        visible.setDataRevision(1L);
        visible.setCreatedAt(LocalDateTime.of(2026, 1, 5, 13, 0, 0));
        EtfDaily hidden = new EtfDaily();
        hidden.setTsCode("510300.SH");
        hidden.setTradeDate(20240103L);
        hidden.setClose(4.3);
        hidden.setWrittenAt(LocalDateTime.of(2026, 1, 5, 16, 0, 0));
        EtfDaily noTime = new EtfDaily();
        noTime.setTsCode("510300.SH");
        noTime.setTradeDate(20240104L);
        noTime.setClose(4.4);
        when(etfQueryService.getEtfDailyByTsCodeAndDateRange("510300.SH", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(visible, hidden, noTime)));

        GetAssetDailyResponse response = service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode("510300.SH")
                .setAssetType("etf")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .setDecisionTime("2026-01-05T15:00:00+08:00")
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(20240102L, response.getItems(0).getTradeDate());
        assertEquals("2026-01-05T14:00:00+08:00", response.getItems(0).getWrittenAt());
        assertEquals(1, response.getItems(0).getDataRevision());
        assertEquals("2026-01-05T13:00:00+08:00", response.getItems(0).getCreatedAt());
        assertEquals(20240104L, response.getItems(1).getTradeDate());
        assertFalse(response.getItems(1).hasWrittenAt());
        assertEquals("", response.getItems(1).getCreatedAt());
    }

    @Test
    public void getAssetDaily_illegalDecisionTime_throwsFixedMessage() {
        service = newService();
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () ->
                service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                        .setTsCode("000001.SZ")
                        .setAssetType("stock")
                        .setDecisionTime("2026-01-05xyz")
                        .build()));
        assertEquals("决策时点格式无法识别", thrown.getMessage());
    }

    @Test
    public void getAssetDaily_emptyTsCodeWithIllegalDecisionTime_throwsFixedMessage() {
        service = newService();
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () ->
                service.getAssetDaily(GetAssetDailyRequest.newBuilder()
                        .setDecisionTime("2026-01-05xyz")
                        .build()));
        assertEquals("决策时点格式无法识别", thrown.getMessage());
    }

    @Test
    public void getAssetInfo_dedicatedDelistNullPlusRowPositive_omitsField() {
        service = newService();
        StockInfo stock = stockInfo();
        stock.setDelistDate(20200101L);
        when(stockQueryService.findStockInfoByTsCode("000001.SZ"))
                .thenReturn(new ArrayList<>(List.of(stock)));
        when(stockQueryService.getEarliestPositiveDelistDate("000001.SZ")).thenReturn(null);

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .build());

        assertTrue(response.hasItem());
        assertFalse(response.getItem().hasDelistDate());
    }

    @Test
    public void getAssetInfo_dedicatedDelistTakesPositiveOverNullOnRow() {
        assertDedicatedDelist(null, 20200101L, 20200101L);
    }

    @Test
    public void getAssetInfo_dedicatedDelistTakesPositiveOverMinusOneOnRow() {
        assertDedicatedDelist(-1L, 20200101L, 20200101L);
    }

    @Test
    public void getAssetInfo_dedicatedDelistTakesPositiveOverZeroOnRow() {
        assertDedicatedDelist(0L, 20200101L, 20200101L);
    }

    @Test
    public void getAssetInfo_dedicatedDelistTakesEarlierOfTwoPositives() {
        assertDedicatedDelist(20201231L, 20150101L, 20150101L);
    }

    private void assertDedicatedDelist(Long rowValue, Long dedicated, long expected) {
        service = newService();
        StockInfo stock = stockInfo();
        stock.setDelistDate(rowValue);
        when(stockQueryService.findStockInfoByTsCode("000001.SZ"))
                .thenReturn(new ArrayList<>(List.of(stock)));
        when(stockQueryService.getEarliestPositiveDelistDate("000001.SZ")).thenReturn(dedicated);

        GetAssetInfoResponse response = service.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .build());

        assertEquals(expected, response.getItem().getDelistDate());
    }

    @Test
    public void getEtfAdjFactors_cutoffKeepsEqualWrittenAt() {
        service = newService();
        EtfAdjFactor row = new EtfAdjFactor();
        row.setTsCode("510300.SH");
        row.setTradeDate(20240102L);
        row.setAdjFactor(1.2);
        row.setWrittenAt(LocalDateTime.of(2026, 1, 5, 15, 0, 0));
        row.setDataRevision(1L);
        when(etfQueryService.getEtfAdjFactorsByTsCodeAndDateRange("510300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(row));

        GetEtfAdjFactorsResponse response = service.getEtfAdjFactors(GetEtfAdjFactorsRequest.newBuilder()
                .setTsCode("510300.SH")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .setDecisionTime("2026-01-05T15:00:00+08:00")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("2026-01-05T15:00:00+08:00", response.getItems(0).getWrittenAt());
        assertEquals(1, response.getItems(0).getDataRevision());
        assertEquals("", response.getItems(0).getCreatedAt());
    }
}

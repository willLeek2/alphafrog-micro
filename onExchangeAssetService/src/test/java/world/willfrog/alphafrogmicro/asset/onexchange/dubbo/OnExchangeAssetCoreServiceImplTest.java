package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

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
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfShareSizesRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfShareSizesResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsResponse;
import world.willfrog.alphafrogmicro.asset.onexchange.query.EtfQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.IndexQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.crypto.CryptoDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.fx.FxDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
    private OnExchangeAssetCoreServiceImpl service;

    private OnExchangeAssetCoreServiceImpl newService() {
        stockQueryService = mock(StockQueryService.class);
        indexQueryService = mock(IndexQueryService.class);
        etfQueryService = mock(EtfQueryService.class);
        usStockInfoDao = mock(UsStockInfoDao.class);
        usStockDailyDao = mock(UsStockDailyDao.class);
        fxDailyDao = mock(FxDailyDao.class);
        cryptoDailyDao = mock(CryptoDailyDao.class);
        return new OnExchangeAssetCoreServiceImpl(stockQueryService, indexQueryService, etfQueryService,
                usStockInfoDao, usStockDailyDao, fxDailyDao, cryptoDailyDao);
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
        verify(usStockInfoDao, never()).searchByKeyword(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    public void searchAssets_marketScopeUs_onlySearchesUsStocks() {
        service = newService();
        UsStockInfo usStock = new UsStockInfo();
        usStock.setTsCode("AAPL.US");
        usStock.setTicker("AAPL");
        usStock.setName("Apple Inc");
        usStock.setExchange("NASDAQ");
        usStock.setCurrency("USD");
        when(usStockInfoDao.searchByKeyword("Apple", 20, 0))
                .thenReturn(new ArrayList<>(List.of(usStock)));

        SearchAssetsResponse response = service.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery("Apple")
                .setMarketScope("us")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("AAPL.US", response.getItems(0).getTsCode());
        assertEquals("AAPL", response.getItems(0).getSymbol());
        assertEquals("USD", response.getItems(0).getCurrType());
        verify(stockQueryService, never()).searchStocks(anyString(), org.mockito.ArgumentMatchers.anyInt());
        verify(etfQueryService, never()).searchEtfs(anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    public void searchAssets_usTableMissing_returnsCnResultsOnly() {
        service = newService();
        when(stockQueryService.searchStocks("平安", 20))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));
        when(etfQueryService.searchEtfs("平安", 20)).thenReturn(new ArrayList<>());
        when(usStockInfoDao.searchByKeyword("平安", 20, 0)).thenThrow(missingTableException());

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
    public void getAssetDaily_usTableMissing_returnsEmpty() {
        service = newService();
        when(usStockDailyDao.getByTsCodeAndDateRange("AAPL.US", 20240101L, 20240131L))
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
        when(fxDailyDao.getByTsCodeAndDateRange(anyString(), anyLong(), anyLong()))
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
        when(fxDailyDao.getByTsCodeAndDateRange(anyString(), anyLong(), anyLong()))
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
        when(cryptoDailyDao.getByTsCodeAndDateRange(anyString(), anyLong(), anyLong()))
                .thenThrow(missingTableException());

        GetCryptoDailyResponse response = service.getCryptoDaily(GetCryptoDailyRequest.newBuilder()
                .setTsCode("BTC")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        assertEquals(0, response.getItemsCount());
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
}

package world.willfrog.alphafrogmicro.asset.offexchange.query;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import world.willfrog.alphafrogmicro.asset.offexchange.meili.OffExchangeMeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundPortfolioDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.share.EtfShareSizeDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 美国共同基金查询：缺表保护、净值纽约日期换算、"%" 走 SQL LIMIT、其它关键词走 us_funds 再精确回库。
 */
public class FundQueryServiceImplUsFundTest {

    private UsFundInfoDao usFundInfoDao;
    private UsFundNavDao usFundNavDao;
    private OffExchangeMeiliClientProvider meiliClientProvider;
    private Client meiliClient;
    private Index usFundsIndex;

    private FundQueryServiceImpl newService() {
        usFundInfoDao = mock(UsFundInfoDao.class);
        usFundNavDao = mock(UsFundNavDao.class);
        Environment environment = mock(Environment.class);
        when(environment.getProperty(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));
        meiliClientProvider = mock(OffExchangeMeiliClientProvider.class);
        meiliClient = mock(Client.class);
        usFundsIndex = mock(Index.class);
        when(meiliClient.index("us_funds")).thenReturn(usFundsIndex);
        when(meiliClientProvider.getClient()).thenReturn(meiliClient);
        return new FundQueryServiceImpl(
                mock(FundInfoDao.class),
                mock(FundNavDao.class),
                mock(FundPortfolioDao.class),
                mock(EtfShareSizeDao.class),
                usFundInfoDao,
                usFundNavDao,
                meiliClientProvider,
                environment);
    }

    private DataAccessException missingTableException() {
        SQLException sqlException = new SQLException(
                "ERROR: relation \"alphafrog_us_fund_info\" does not exist", "42P01");
        return new DataAccessResourceFailureException("bad SQL grammar", sqlException);
    }

    private DataAccessException otherDatabaseException() {
        return new DataAccessResourceFailureException(
                "connection refused", new SQLException("connection refused", "08006"));
    }

    @Test
    public void findUsFundInfoByTsCode_returnsRow() {
        FundQueryServiceImpl service = newService();
        UsFundInfo fund = new UsFundInfo();
        fund.setTsCode("VFIAX.US");
        fund.setName("Vanguard 500 Index Fund");
        fund.setPriceCurrency("USD");
        when(usFundInfoDao.getByTsCode("VFIAX.US")).thenReturn(fund);

        List<UsFundInfo> result = service.findUsFundInfoByTsCode("VFIAX.US");

        assertEquals(1, result.size());
        assertEquals("VFIAX.US", result.get(0).getTsCode());
    }

    @Test
    public void findUsFundInfoByTsCode_fallsBackToTicker() {
        FundQueryServiceImpl service = newService();
        UsFundInfo fund = new UsFundInfo();
        fund.setTsCode("VFIAX.US");
        fund.setTicker("VFIAX");
        when(usFundInfoDao.getByTsCode(anyString())).thenReturn(null);
        when(usFundInfoDao.getByTicker("VFIAX")).thenReturn(fund);

        List<UsFundInfo> result = service.findUsFundInfoByTsCode("VFIAX");

        assertEquals(1, result.size());
        assertEquals("VFIAX.US", result.get(0).getTsCode());
    }

    @Test
    public void findUsFundInfoByTsCode_missingTableReturnsEmpty() {
        FundQueryServiceImpl service = newService();
        when(usFundInfoDao.getByTsCode(anyString())).thenThrow(missingTableException());

        List<UsFundInfo> result = service.findUsFundInfoByTsCode("VFIAX.US");

        assertEquals(0, result.size());
    }

    @Test
    public void searchUsFunds_percent_skipsMeiliAndUsesSqlLimit() {
        FundQueryServiceImpl service = newService();
        UsFundInfo fund = new UsFundInfo();
        fund.setTsCode("VFIAX.US");
        when(usFundInfoDao.getAll(0, 100)).thenReturn(List.of(fund));

        List<UsFundInfo> result = service.searchUsFunds("%", 100);

        assertEquals(1, result.size());
        assertEquals("VFIAX.US", result.get(0).getTsCode());
        verify(meiliClientProvider, never()).getClient();
        verify(usFundInfoDao).getAll(0, 100);
        verify(usFundInfoDao, never()).searchByKeyword(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchUsFunds_empty_skipsMeiliAndUsesSqlLimit() {
        FundQueryServiceImpl service = newService();
        when(usFundInfoDao.getAll(0, 100)).thenReturn(List.of());

        assertEquals(0, service.searchUsFunds("  ", 100).size());
        verify(meiliClientProvider, never()).getClient();
        verify(usFundInfoDao).getAll(0, 100);
    }

    @Test
    public void searchUsFunds_percentMissingTableReturnsEmpty() {
        FundQueryServiceImpl service = newService();
        DataAccessException exception = new DataAccessResourceFailureException(
                "ERROR: relation \"alphafrog_us_fund_info\" does not exist");
        when(usFundInfoDao.getAll(anyInt(), anyInt())).thenThrow(exception);

        List<UsFundInfo> result = service.searchUsFunds("%", 100);

        assertEquals(0, result.size());
    }

    @Test
    public void searchUsFunds_meiliHits_readRawTsCode() throws Exception {
        FundQueryServiceImpl service = newService();
        Map<String, Object> hit = new HashMap<>();
        hit.put("ts_code", "VFIAX.US");
        hit.put("ticker", "VFIAX");
        hit.put("name", "Vanguard 500 Index Fund");
        hit.put("exchange_code", "NASDAQ");
        hit.put("asset_type", "Mutual Fund");
        ArrayList<HashMap<String, Object>> hits = new ArrayList<>();
        hits.add(new HashMap<>(hit));
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(hits);
        when(usFundsIndex.search(any(SearchRequest.class))).thenReturn(searchResult);

        List<UsFundInfo> result = service.searchUsFunds("Vanguard", 100);

        assertEquals(1, result.size());
        assertEquals("VFIAX.US", result.get(0).getTsCode());
        assertEquals("VFIAX", result.get(0).getTicker());
        assertEquals("Mutual Fund", result.get(0).getAssetType());
        verify(usFundInfoDao, never()).getByTsCode(anyString());
        verify(usFundInfoDao, never()).getAll(anyInt(), anyInt());
    }

    @Test
    public void searchUsFunds_meiliFailure_fallsBackToExactTsCode() throws Exception {
        FundQueryServiceImpl service = newService();
        when(usFundsIndex.search(any(SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        UsFundInfo fund = new UsFundInfo();
        fund.setTsCode("VFIAX.US");
        when(usFundInfoDao.getByTsCode("VFIAX.US")).thenReturn(fund);

        List<UsFundInfo> result = service.searchUsFunds("VFIAX.US", 100);

        assertEquals(1, result.size());
        verify(usFundInfoDao).getByTsCode("VFIAX.US");
        verify(usFundInfoDao, never()).searchByKeyword(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchUsFunds_messageWithDoesNotExistReturnsEmpty() throws Exception {
        FundQueryServiceImpl service = newService();
        when(usFundsIndex.search(any(SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        DataAccessException exception = new DataAccessResourceFailureException(
                "ERROR: relation \"alphafrog_us_fund_info\" does not exist");
        when(usFundInfoDao.getByTsCode(anyString())).thenThrow(exception);

        List<UsFundInfo> result = service.searchUsFunds("Vanguard", 100);

        assertEquals(0, result.size());
    }

    @Test
    public void getUsFundNavs_missingTableReturnsEmpty() {
        FundQueryServiceImpl service = newService();
        when(usFundNavDao.getByTsCodeAndDateRange(anyString(), any(LocalDate.class), any(LocalDate.class)))
                .thenThrow(missingTableException());

        assertEquals(0, service.getUsFundNavs("VFIAX.US", 20240101L, 20240131L).size());
    }

    @Test
    public void getUsFundNavs_otherDatabaseExceptionRethrows() {
        FundQueryServiceImpl service = newService();
        when(usFundNavDao.getByTsCodeAndDateRange(anyString(), any(LocalDate.class), any(LocalDate.class)))
                .thenThrow(otherDatabaseException());

        assertThrows(DataAccessException.class,
                () -> service.getUsFundNavs("VFIAX.US", 20240101L, 20240131L));
    }

    @Test
    public void getUsFundNavs_convertsMillisToNewYorkLocalDate() {
        FundQueryServiceImpl service = newService();
        LocalDate start = LocalDate.of(2024, 1, 1);
        LocalDate end = LocalDate.of(2024, 1, 31);
        LocalDate navDate = LocalDate.of(2024, 1, 2);
        long startMillis = MarketDateMillis.toNewYorkEpochMilli(start);
        long endMillis = MarketDateMillis.toNewYorkEpochMilli(end);
        UsFundNav nav = new UsFundNav();
        nav.setTsCode("VFIAX.US");
        nav.setNavDate(navDate);
        nav.setUnitNav(438.12);
        nav.setAdjNav(440.0);
        when(usFundNavDao.getByTsCodeAndDateRange("VFIAX.US", start, end)).thenReturn(List.of(nav));

        List<UsFundNav> result = service.getUsFundNavs("VFIAX.US", startMillis, endMillis);

        assertEquals(1, result.size());
        assertEquals(navDate, result.get(0).getNavDate());
        assertEquals(438.12, result.get(0).getUnitNav(), 0.0);
        assertEquals(440.0, result.get(0).getAdjNav(), 0.0);
        verify(usFundNavDao).getByTsCodeAndDateRange("VFIAX.US", start, end);
    }

    @Test
    public void isMissingTable_columnDoesNotExistIsNotTreatedAsMissingTable() {
        assertFalse(FundQueryServiceImpl.isMissingTable(new DataAccessResourceFailureException(
                "ERROR: column \"adj_nav\" of relation \"alphafrog_us_fund_nav\" does not exist")));
    }

    @Test
    public void isMissingTable_operatorDoesNotExistIsNotTreatedAsMissingTable() {
        assertFalse(FundQueryServiceImpl.isMissingTable(new DataAccessResourceFailureException(
                "ERROR: operator does not exist: text = integer")));
    }
}

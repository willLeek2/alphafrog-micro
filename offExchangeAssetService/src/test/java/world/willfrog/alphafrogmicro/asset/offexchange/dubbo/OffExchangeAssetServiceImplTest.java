package world.willfrog.alphafrogmicro.asset.offexchange.dubbo;

import org.junit.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.BadSqlGrammarException;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioBySymbolRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioBySymbolResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.TriggerSearchIndexSyncRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.TriggerSearchIndexSyncResponse;
import world.willfrog.alphafrogmicro.asset.offexchange.meili.OffExchangeMeiliSyncCoordinator;
import world.willfrog.alphafrogmicro.asset.offexchange.query.FundQueryService;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundPortfolio;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 场外资产新契约 5 个 RPC 的单元测试：cn / us / all 三个分支、空值字段不拆箱、
 * 美国基金缺表（SQLState 42P01）时 marketScope=us 返回空响应。
 */
public class OffExchangeAssetServiceImplTest {

    private FundQueryService fundQueryService;
    private OffExchangeMeiliSyncCoordinator meiliSyncCoordinator;
    private OffExchangeAssetServiceImpl service;

    private OffExchangeAssetServiceImpl newService() {
        fundQueryService = mock(FundQueryService.class);
        meiliSyncCoordinator = mock(OffExchangeMeiliSyncCoordinator.class);
        service = new OffExchangeAssetServiceImpl(fundQueryService, meiliSyncCoordinator);
        return service;
    }

    private FundInfo cnFund() {
        FundInfo fund = new FundInfo();
        fund.setTsCode("000001.OF");
        fund.setName("华夏成长");
        fund.setManagement("华夏基金");
        fund.setCustodian("工商银行");
        fund.setFundType("契约型开放式");
        fund.setFoundDate(20000101L);
        fund.setDueDate(20300101L);
        fund.setListDate(20000201L);
        fund.setIssueDate(20000101L);
        fund.setDelistDate(20300101L);
        fund.setIssueAmount(10.0);
        fund.setMFee(1.5);
        fund.setCFee(0.25);
        fund.setDurationYear(30.0);
        fund.setPValue(1.0);
        fund.setMinAmount(1000.0);
        fund.setExpReturn(8.0);
        fund.setBenchmark("沪深300");
        fund.setStatus("L");
        fund.setInvestType("成长型");
        fund.setType("股票型");
        fund.setTrustee("华夏信托");
        fund.setPurcStartDate(20000201L);
        fund.setRedmStartDate(20000201L);
        // 库里旧字段是 E/O（场内/场外），新契约 market 表示 cn/us，不能直接透传
        fund.setMarket("O");
        return fund;
    }

    private UsFundInfo usFund() {
        UsFundInfo fund = new UsFundInfo();
        fund.setTsCode("VFIAX.US");
        fund.setName("Vanguard 500 Index Fund");
        fund.setTicker("VFIAX");
        fund.setAssetType("Mutual Fund");
        fund.setPriceCurrency("USD");
        fund.setExchangeCode("NASDAQ");
        return fund;
    }

    private DataAccessException missingTableException() {
        SQLException sqlException = new SQLException(
                "ERROR: relation \"alphafrog_us_fund_info\" does not exist", "42P01");
        return new DataAccessResourceFailureException("bad SQL grammar", sqlException);
    }

    private DataAccessException badSqlGrammarException() {
        SQLException sqlException = new SQLException(
                "ERROR: relation \"alphafrog_us_fund_info\" does not exist", "42P01");
        return new BadSqlGrammarException("getUsFundInfo", "SELECT * FROM alphafrog_us_fund_info", sqlException);
    }

    // ========== getFundInfo ==========

    @Test
    public void getFundInfo_cn_mapsAllFieldsAndMarketCn() {
        service = newService();
        when(fundQueryService.findFundInfoByTsCode("000001.OF"))
                .thenReturn(new java.util.ArrayList<>(List.of(cnFund())));

        FundInfoResponse response = service.getFundInfo(FundInfoRequest.newBuilder()
                .setTsCode("000001.OF").setMarketScope("cn").build());

        assertEquals(1, response.getItemsCount());
        FundInfoItem item = response.getItems(0);
        assertEquals("000001.OF", item.getTsCode());
        assertEquals("华夏成长", item.getName());
        assertEquals("华夏基金", item.getManagement());
        assertEquals("工商银行", item.getCustodian());
        assertEquals("契约型开放式", item.getFundType());
        assertEquals(20000101L, item.getFoundDate());
        assertEquals(20300101L, item.getDueDate());
        assertEquals(20000201L, item.getListDate());
        assertEquals(20000101L, item.getIssueDate());
        assertEquals(20300101L, item.getDelistDate());
        assertEquals(10.0, item.getIssueAmount(), 0.0);
        assertEquals(1.5, item.getMFee(), 0.0);
        assertEquals(0.25, item.getCFee(), 0.0);
        assertEquals(30.0, item.getDurationYear(), 0.0);
        assertEquals(1.0, item.getPValue(), 0.0);
        assertEquals(1000.0, item.getMinAmount(), 0.0);
        assertEquals(8.0, item.getExpReturn(), 0.0);
        assertEquals("沪深300", item.getBenchmark());
        assertEquals("L", item.getStatus());
        assertEquals("成长型", item.getInvestType());
        assertEquals("股票型", item.getType());
        assertEquals("华夏信托", item.getTrustee());
        assertEquals(20000201L, item.getPurcStartDate());
        assertEquals(20000201L, item.getRedmStartDate());
        assertEquals("cn", item.getMarket());
        verify(fundQueryService, never()).findUsFundInfoByTsCode(anyString());
    }

    @Test
    public void getFundInfo_us_mapsUsFieldsAndMarketUs() {
        service = newService();
        when(fundQueryService.findUsFundInfoByTsCode("VFIAX.US"))
                .thenReturn(List.of(usFund()));

        FundInfoResponse response = service.getFundInfo(FundInfoRequest.newBuilder()
                .setTsCode("VFIAX.US").setMarketScope("us").build());

        assertEquals(1, response.getItemsCount());
        FundInfoItem item = response.getItems(0);
        assertEquals("VFIAX.US", item.getTsCode());
        assertEquals("Vanguard 500 Index Fund", item.getName());
        assertEquals("us", item.getMarket());
        assertEquals("USD", item.getCurrency());
        assertEquals("NASDAQ", item.getExchange());
        assertEquals("Mutual Fund", item.getFundType());
        verify(fundQueryService, never()).findFundInfoByTsCode(anyString());
    }

    @Test
    public void getFundInfo_all_mergesCnAndUs() {
        service = newService();
        when(fundQueryService.findFundInfoByTsCode("000001.OF"))
                .thenReturn(List.of(cnFund()));
        when(fundQueryService.findUsFundInfoByTsCode("000001.OF"))
                .thenReturn(List.of(usFund()));

        FundInfoResponse response = service.getFundInfo(FundInfoRequest.newBuilder()
                .setTsCode("000001.OF").setMarketScope("all").build());

        assertEquals(2, response.getItemsCount());
        assertEquals("cn", response.getItems(0).getMarket());
        assertEquals("us", response.getItems(1).getMarket());
    }

    @Test
    public void getFundInfo_blankScopeDefaultsToCn() {
        service = newService();
        when(fundQueryService.findFundInfoByTsCode("000001.OF"))
                .thenReturn(List.of(cnFund()));

        FundInfoResponse response = service.getFundInfo(FundInfoRequest.newBuilder()
                .setTsCode("000001.OF").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("cn", response.getItems(0).getMarket());
        verify(fundQueryService, never()).findUsFundInfoByTsCode(anyString());
    }

    @Test
    public void getFundInfo_blankTsCode_returnsEmptyWithoutQuery() {
        service = newService();

        FundInfoResponse response = service.getFundInfo(FundInfoRequest.newBuilder()
                .setTsCode("   ").setMarketScope("all").build());

        assertEquals(0, response.getItemsCount());
        verifyNoInteractions(fundQueryService);
    }

    @Test
    public void getFundInfo_usMissingTable_returnsEmpty() {
        service = newService();
        when(fundQueryService.findUsFundInfoByTsCode(anyString()))
                .thenThrow(badSqlGrammarException());

        FundInfoResponse response = service.getFundInfo(FundInfoRequest.newBuilder()
                .setTsCode("VFIAX.US").setMarketScope("us").build());

        assertEquals(0, response.getItemsCount());
    }

    // ========== searchFunds ==========

    @Test
    public void searchFunds_cn_mapsSearchItem() {
        service = newService();
        when(fundQueryService.searchFunds("华夏", 100)).thenReturn(List.of(cnFund()));

        FundSearchResponse response = service.searchFunds(FundSearchRequest.newBuilder()
                .setQuery("华夏").setMarketScope("cn").build());

        assertEquals(1, response.getItemsCount());
        FundSearchItem item = response.getItems(0);
        assertEquals("000001.OF", item.getTsCode());
        assertEquals("华夏成长", item.getName());
        assertEquals("华夏基金", item.getManagement());
        assertEquals("契约型开放式", item.getFundType());
        assertEquals(20000101L, item.getFoundDate());
        assertEquals("沪深300", item.getBenchmark());
        verify(fundQueryService, never()).searchUsFunds(anyString(), anyInt());
    }

    @Test
    public void searchFunds_us_mapsUsSearchItem() {
        service = newService();
        when(fundQueryService.searchUsFunds("Vanguard", 100)).thenReturn(List.of(usFund()));

        FundSearchResponse response = service.searchFunds(FundSearchRequest.newBuilder()
                .setQuery("Vanguard").setMarketScope("us").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("VFIAX.US", response.getItems(0).getTsCode());
        assertEquals("Vanguard 500 Index Fund", response.getItems(0).getName());
        assertEquals("Mutual Fund", response.getItems(0).getFundType());
        verify(fundQueryService, never()).searchFunds(anyString(), anyInt());
    }

    @Test
    public void searchFunds_all_mergesBothMarkets() {
        service = newService();
        when(fundQueryService.searchFunds("test", 100)).thenReturn(List.of(cnFund()));
        when(fundQueryService.searchUsFunds("test", 100)).thenReturn(List.of(usFund()));

        FundSearchResponse response = service.searchFunds(FundSearchRequest.newBuilder()
                .setQuery("test").setMarketScope("all").build());

        assertEquals(2, response.getItemsCount());
        assertEquals("000001.OF", response.getItems(0).getTsCode());
        assertEquals("VFIAX.US", response.getItems(1).getTsCode());
    }

    @Test
    public void searchFunds_blankQuery_returnsEmptyWithoutQuery() {
        service = newService();

        assertEquals(0, service.searchFunds(FundSearchRequest.newBuilder()
                .setQuery(" ").setMarketScope("all").build()).getItemsCount());
        verifyNoInteractions(fundQueryService);
    }

    // ========== getFundNavs ==========

    @Test
    public void getFundNavs_cn_mapsOptionalFields() {
        service = newService();
        FundNav nav = new FundNav();
        nav.setTsCode("000001.OF");
        nav.setAnnDate(20240103L);
        nav.setNavDate(20240102L);
        nav.setUnitNav(1.2345);
        nav.setAccumNav(3.4567);
        nav.setAccumDiv(0.5);
        nav.setNetAsset(1000000.0);
        nav.setTotalNetAsset(2000000.0);
        nav.setAdjNav(1.2345);
        when(fundQueryService.getFundNavs("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(nav));

        FundNavsResponse response = service.getFundNavs(FundNavsRequest.newBuilder()
                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).setMarketScope("cn").build());

        assertEquals(1, response.getItemsCount());
        FundNavItem item = response.getItems(0);
        assertEquals("000001.OF", item.getTsCode());
        assertEquals(20240103L, item.getAnnDate());
        assertEquals(20240102L, item.getNavDate());
        assertEquals(1.2345, item.getUnitNav(), 0.0);
        assertEquals(3.4567, item.getAccumNav(), 0.0);
        assertEquals(0.5, item.getAccumDiv(), 0.0);
        assertEquals(1000000.0, item.getNetAsset(), 0.0);
        assertEquals(2000000.0, item.getTotalNetAsset(), 0.0);
        assertEquals(1.2345, item.getAdjNav(), 0.0);
    }

    @Test
    public void getFundNavs_cnNullOptionalFields_doesNotThrowAndOmitsFields() {
        service = newService();
        FundNav nav = new FundNav();
        nav.setTsCode("000001.OF");
        nav.setNavDate(20240102L);
        // annDate / unitNav / adjNav / 其它 optional 字段全部为 null（缺陷 2 的空字段场景）
        when(fundQueryService.getFundNavs("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(nav));

        FundNavsResponse response = service.getFundNavs(FundNavsRequest.newBuilder()
                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        FundNavItem item = response.getItems(0);
        assertEquals(20240102L, item.getNavDate());
        assertFalse(item.hasAnnDate());
        assertFalse(item.hasUnitNav());
        assertFalse(item.hasAccumNav());
        assertFalse(item.hasAccumDiv());
        assertFalse(item.hasNetAsset());
        assertFalse(item.hasTotalNetAsset());
        assertFalse(item.hasAdjNav());
    }

    @Test
    public void getFundNavs_us_mapsUnitNavAndAdjNavAsNewYorkMidnight() {
        service = newService();
        LocalDate navDate = LocalDate.of(2024, 1, 2);
        UsFundNav nav = new UsFundNav();
        nav.setTsCode("VFIAX.US");
        nav.setNavDate(navDate);
        nav.setUnitNav(438.12);
        nav.setAdjNav(440.0);
        when(fundQueryService.getUsFundNavs("VFIAX.US", 20240101L, 20240131L))
                .thenReturn(List.of(nav));

        FundNavsResponse response = service.getFundNavs(FundNavsRequest.newBuilder()
                .setTsCode("VFIAX.US").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).setMarketScope("us").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("VFIAX.US", response.getItems(0).getTsCode());
        assertEquals(MarketDateMillis.toNewYorkEpochMilli(navDate), response.getItems(0).getNavDate());
        assertEquals(438.12, response.getItems(0).getUnitNav(), 0.0);
        assertEquals(440.0, response.getItems(0).getAdjNav(), 0.0);
        verify(fundQueryService, never()).getFundNavs(anyString(), anyLong(), anyLong());
    }

    @Test
    public void getFundNavs_all_mergesCnAndUs() {
        service = newService();
        FundNav cnNav = new FundNav();
        cnNav.setTsCode("000001.OF");
        cnNav.setNavDate(20240102L);
        cnNav.setUnitNav(1.2345);
        UsFundNav usNav = new UsFundNav();
        usNav.setTsCode("VFIAX.US");
        usNav.setNavDate(LocalDate.of(2024, 1, 2));
        usNav.setUnitNav(438.12);
        when(fundQueryService.getFundNavs("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(cnNav));
        when(fundQueryService.getUsFundNavs("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(usNav));

        FundNavsResponse response = service.getFundNavs(FundNavsRequest.newBuilder()
                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).setMarketScope("all").build());

        assertEquals(2, response.getItemsCount());
        assertEquals("000001.OF", response.getItems(0).getTsCode());
        assertEquals("VFIAX.US", response.getItems(1).getTsCode());
    }

    @Test
    public void getFundNavs_usMissingTable_returnsEmpty() {
        service = newService();
        when(fundQueryService.getUsFundNavs(anyString(), anyLong(), anyLong()))
                .thenThrow(missingTableException());

        FundNavsResponse response = service.getFundNavs(FundNavsRequest.newBuilder()
                .setTsCode("VFIAX.US").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).setMarketScope("us").build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void getFundNavs_cn_cutoffUsesAnnDateNextShanghaiMidnight() {
        service = newService();
        FundNav visible = new FundNav();
        visible.setTsCode("000001.OF");
        visible.setAnnDate(20240103L);
        visible.setNavDate(20240102L);
        visible.setUnitNav(1.1);
        FundNav hidden = new FundNav();
        hidden.setTsCode("000001.OF");
        hidden.setAnnDate(20240105L);
        hidden.setNavDate(20240104L);
        hidden.setUnitNav(1.2);
        when(fundQueryService.getFundNavs("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(visible, hidden));

        FundNavsResponse response = service.getFundNavs(FundNavsRequest.newBuilder()
                .setTsCode("000001.OF")
                .setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L)
                .setMarketScope("cn")
                .setDecisionTime("2024-01-04T00:00:00+08:00")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals(20240102L, response.getItems(0).getNavDate());
        assertEquals("", response.getItems(0).getCreatedAt());
    }

    @Test
    public void getFundNavs_us_cutoffDoesNotDropRowsWithoutAvailableTime() {
        service = newService();
        UsFundNav nav = new UsFundNav();
        nav.setTsCode("VFIAX.US");
        nav.setNavDate(LocalDate.of(2024, 1, 2));
        nav.setUnitNav(438.12);
        when(fundQueryService.getUsFundNavs("VFIAX.US", 20240101L, 20240131L))
                .thenReturn(List.of(nav));

        FundNavsResponse response = service.getFundNavs(FundNavsRequest.newBuilder()
                .setTsCode("VFIAX.US")
                .setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L)
                .setMarketScope("us")
                .setDecisionTime("2020-01-01T00:00:00+08:00")
                .build());

        assertEquals(1, response.getItemsCount());
    }

    @Test
    public void getFundNavs_illegalDecisionTime_throwsFixedMessage() {
        service = newService();
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () ->
                service.getFundNavs(FundNavsRequest.newBuilder()
                        .setTsCode("000001.OF")
                        .setDecisionTime("bad")
                        .build()));
        assertEquals(AvailabilityCutoff.FORMAT_REJECTED, thrown.getMessage());
    }

    // ========== getFundPortfolio / getFundPortfolioBySymbol ==========

    private FundPortfolio portfolio() {
        FundPortfolio portfolio = new FundPortfolio();
        portfolio.setTsCode("000001.OF");
        portfolio.setAnnDate(20240120L);
        portfolio.setEndDate(20240101L);
        portfolio.setSymbol("600519.SH");
        portfolio.setMkv(1000000.0);
        portfolio.setAmount(500.0);
        portfolio.setStkMkvRatio(8.5);
        portfolio.setStkFloatRatio(0.12);
        return portfolio;
    }

    @Test
    public void getFundPortfolio_cn_mapsFields() {
        service = newService();
        when(fundQueryService.getFundPortfolio("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(portfolio()));

        FundPortfolioResponse response = service.getFundPortfolio(FundPortfolioRequest.newBuilder()
                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).setMarketScope("cn").build());

        assertEquals(1, response.getItemsCount());
        FundPortfolioItem item = response.getItems(0);
        assertEquals("000001.OF", item.getTsCode());
        assertEquals(20240120L, item.getAnnDate());
        assertEquals(20240101L, item.getEndDate());
        assertEquals("600519.SH", item.getSymbol());
        assertEquals(1000000.0, item.getMkv(), 0.0);
        assertEquals(500.0, item.getAmount(), 0.0);
        assertEquals(8.5, item.getSktMkvRatio(), 0.0);
        assertEquals(0.12, item.getSktFloatRatio(), 0.0);
    }

    @Test
    public void getFundPortfolio_us_returnsEmptyWithoutQuery() {
        service = newService();

        FundPortfolioResponse response = service.getFundPortfolio(FundPortfolioRequest.newBuilder()
                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).setMarketScope("us").build());

        assertEquals(0, response.getItemsCount());
        verifyNoInteractions(fundQueryService);
    }

    @Test
    public void getFundPortfolio_all_returnsCnPart() {
        service = newService();
        when(fundQueryService.getFundPortfolio("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(portfolio()));

        FundPortfolioResponse response = service.getFundPortfolio(FundPortfolioRequest.newBuilder()
                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).setMarketScope("all").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("600519.SH", response.getItems(0).getSymbol());
    }

    @Test
    public void getFundPortfolioBySymbol_cn_mapsFields() {
        service = newService();
        when(fundQueryService.getFundPortfolioBySymbol("600519.SH", 20240101L, 20240131L))
                .thenReturn(List.of(portfolio()));

        FundPortfolioBySymbolResponse response = service.getFundPortfolioBySymbol(
                FundPortfolioBySymbolRequest.newBuilder().setSymbol("600519.SH")
                        .setStartDateTimestamp(20240101L).setEndDateTimestamp(20240131L)
                        .setMarketScope("cn").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000001.OF", response.getItems(0).getTsCode());
        assertEquals("600519.SH", response.getItems(0).getSymbol());
    }

    @Test
    public void getFundPortfolioBySymbol_all_returnsCnPart() {
        service = newService();
        when(fundQueryService.getFundPortfolioBySymbol("600519.SH", 20240101L, 20240131L))
                .thenReturn(List.of(portfolio()));

        FundPortfolioBySymbolResponse response = service.getFundPortfolioBySymbol(
                FundPortfolioBySymbolRequest.newBuilder().setSymbol("600519.SH")
                        .setStartDateTimestamp(20240101L).setEndDateTimestamp(20240131L)
                        .setMarketScope("all").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000001.OF", response.getItems(0).getTsCode());
    }

    @Test
    public void getFundPortfolioBySymbol_us_returnsEmptyWithoutQuery() {
        service = newService();

        FundPortfolioBySymbolResponse response = service.getFundPortfolioBySymbol(
                FundPortfolioBySymbolRequest.newBuilder().setSymbol("600519.SH")
                        .setStartDateTimestamp(20240101L).setEndDateTimestamp(20240131L)
                        .setMarketScope("us").build());

        assertEquals(0, response.getItemsCount());
        verifyNoInteractions(fundQueryService);
    }

    @Test
    public void getFundPortfolio_portfolioWithNullOptionalFields_doesNotThrow() {
        service = newService();
        FundPortfolio portfolio = new FundPortfolio();
        portfolio.setTsCode("000001.OF");
        portfolio.setSymbol("600519.SH");
        // annDate / endDate / mkv / amount / 比例全部为 null
        when(fundQueryService.getFundPortfolio("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(portfolio));

        FundPortfolioResponse response = service.getFundPortfolio(FundPortfolioRequest.newBuilder()
                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        assertFalse(response.getItems(0).hasEndDate());
        assertFalse(response.getItems(0).hasMkv());
        assertFalse(response.getItems(0).hasAmount());
        assertFalse(response.getItems(0).hasSktMkvRatio());
        assertFalse(response.getItems(0).hasSktFloatRatio());
        assertTrue(response.getItems(0).getSymbol().endsWith(".SH"));
    }

    @Test
    public void triggerUsFundsIndexSync_isSyncing_returnsAcceptedFalse() {
        service = newService();
        when(meiliSyncCoordinator.triggerUsFundsFullSync())
                .thenReturn(OffExchangeMeiliSyncCoordinator.TriggerResult.rejected("同步任务已在进行中"));

        TriggerSearchIndexSyncResponse response = service.triggerUsFundsIndexSync(
                TriggerSearchIndexSyncRequest.newBuilder().build());

        assertFalse(response.getAccepted());
        assertEquals("同步任务已在进行中", response.getReason());
    }

    @Test
    public void triggerUsFundsIndexSync_acceptedWhenCoordinatorStartsSync() {
        service = newService();
        when(meiliSyncCoordinator.triggerUsFundsFullSync())
                .thenReturn(OffExchangeMeiliSyncCoordinator.TriggerResult.ok());

        TriggerSearchIndexSyncResponse response = service.triggerUsFundsIndexSync(
                TriggerSearchIndexSyncRequest.newBuilder().build());

        assertTrue(response.getAccepted());
    }
}

package world.willfrog.alphafrogmicro.asset.offexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.offexchange.query.FundQueryService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticEtfShareSizeItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticEtfShareSizesByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticEtfShareSizesByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoByTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoByTsCodeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoFullItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundInfoSimpleItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundNavItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundNavsByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundNavsByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioBySymbolAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioBySymbolAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundPortfolioItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundSearchResponse;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundPortfolio;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 旧契约 DomesticFundService 兼容实现的单元测试：6 个 RPC 的字段映射与空值保护，
 * 以及「6 个 RPC 全部在实现类上 override」的反射检查，防止漏实现。
 */
public class DomesticFundServiceCompatImplTest {

    private FundQueryService fundQueryService;
    private DomesticFundServiceCompatImpl service;

    private DomesticFundServiceCompatImpl newService() {
        fundQueryService = mock(FundQueryService.class);
        service = new DomesticFundServiceCompatImpl(fundQueryService);
        return service;
    }

    private FundInfo fundInfo() {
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
        fund.setMarket("O");
        return fund;
    }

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
    public void getDomesticFundInfoByTsCode_mapsAllLegacyFields() {
        service = newService();
        when(fundQueryService.findFundInfoByTsCode("000001.OF"))
                .thenReturn(List.of(fundInfo()));

        DomesticFundInfoByTsCodeResponse response = service.getDomesticFundInfoByTsCode(
                DomesticFundInfoByTsCodeRequest.newBuilder().setTsCode("000001.OF").build());

        assertEquals(1, response.getItemsCount());
        DomesticFundInfoFullItem item = response.getItems(0);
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
        // 旧契约沿用库里的 E/O 市场字段
        assertEquals("O", item.getMarket());
    }

    @Test
    public void getDomesticFundInfoByTsCode_daoException_returnsEmptyResponse() {
        service = newService();
        when(fundQueryService.findFundInfoByTsCode(anyString()))
                .thenThrow(new RuntimeException("db down"));

        DomesticFundInfoByTsCodeResponse response = service.getDomesticFundInfoByTsCode(
                DomesticFundInfoByTsCodeRequest.newBuilder().setTsCode("000001.OF").build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void getDomesticFundNavs_mapsAllFields() {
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

        DomesticFundNavsByTsCodeAndDateRangeResponse response =
                service.getDomesticFundNavsByTsCodeAndDateRange(
                        DomesticFundNavsByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        DomesticFundNavItem item = response.getItems(0);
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

    /**
     * 旧实现在 annDate / unitNav / adjNav 为 null 时直接拆箱抛空指针，
     * 整个区间被吞成空响应；这里按缺陷 2 改为跳过空字段、保留其它行。
     */
    @Test
    public void getDomesticFundNavs_nullNonOptionalFields_skipsWithoutNpe() {
        service = newService();
        FundNav nav = new FundNav();
        nav.setTsCode("000001.OF");
        nav.setNavDate(20240102L);
        when(fundQueryService.getFundNavs("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(nav));

        DomesticFundNavsByTsCodeAndDateRangeResponse response =
                service.getDomesticFundNavsByTsCodeAndDateRange(
                        DomesticFundNavsByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        DomesticFundNavItem item = response.getItems(0);
        assertEquals(20240102L, item.getNavDate());
        assertEquals(0L, item.getAnnDate());
        assertEquals(0.0, item.getUnitNav(), 0.0);
        assertEquals(0.0, item.getAdjNav(), 0.0);
    }

    @Test
    public void getDomesticFundNavs_emptyList_returnsEmptyResponse() {
        service = newService();
        when(fundQueryService.getFundNavs("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of());

        DomesticFundNavsByTsCodeAndDateRangeResponse response =
                service.getDomesticFundNavsByTsCodeAndDateRange(
                        DomesticFundNavsByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void searchDomesticFundInfo_mapsSimpleFields() {
        service = newService();
        when(fundQueryService.searchFunds("华夏", 100)).thenReturn(List.of(fundInfo()));

        DomesticFundSearchResponse response = service.searchDomesticFundInfo(
                DomesticFundSearchRequest.newBuilder().setQuery("华夏").build());

        assertEquals(1, response.getItemsCount());
        DomesticFundInfoSimpleItem item = response.getItems(0);
        assertEquals("000001.OF", item.getTsCode());
        assertEquals("华夏成长", item.getName());
        assertEquals("华夏基金", item.getManagement());
        assertEquals("契约型开放式", item.getFundType());
        assertEquals(20000101L, item.getFoundDate());
        assertEquals("沪深300", item.getBenchmark());
    }

    @Test
    public void searchDomesticFundInfo_blankQuery_returnsEmptyWithoutQuery() {
        service = newService();

        assertEquals(0, service.searchDomesticFundInfo(
                DomesticFundSearchRequest.newBuilder().setQuery("  ").build()).getItemsCount());
        verifyNoInteractions(fundQueryService);
    }

    @Test
    public void getDomesticEtfShareSizes_mapsFieldsAndSkipsNulls() {
        service = newService();
        EtfShareSize shareSize = new EtfShareSize();
        shareSize.setTsCode("510300.SH");
        shareSize.setTradeDate(20240102L);
        shareSize.setEtfName("沪深300ETF");
        shareSize.setTotalShare(1000000.0);
        shareSize.setTotalSize(4000000.0);
        shareSize.setNav(4.0);
        shareSize.setClose(4.01);
        shareSize.setExchange("SSE");
        when(fundQueryService.getEtfShareSizes("510300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(shareSize));

        DomesticEtfShareSizesByTsCodeAndDateRangeResponse response =
                service.getDomesticEtfShareSizesByTsCodeAndDateRange(
                        DomesticEtfShareSizesByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("510300.SH").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        DomesticEtfShareSizeItem item = response.getItems(0);
        assertEquals("510300.SH", item.getTsCode());
        assertEquals(20240102L, item.getTradeDate());
        assertEquals("沪深300ETF", item.getEtfName());
        assertEquals(1000000.0, item.getTotalShare(), 0.0);
        assertEquals(4000000.0, item.getTotalSize(), 0.0);
        assertEquals(4.0, item.getNav(), 0.0);
        assertEquals(4.01, item.getClose(), 0.0);
        assertEquals("SSE", item.getExchange());

        // 可选字段为空时不应 NPE，也不出现在响应里
        EtfShareSize minimal = new EtfShareSize();
        minimal.setTsCode("510300.SH");
        minimal.setTradeDate(20240103L);
        when(fundQueryService.getEtfShareSizes("510300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(minimal));
        DomesticEtfShareSizesByTsCodeAndDateRangeResponse minimalResponse =
                service.getDomesticEtfShareSizesByTsCodeAndDateRange(
                        DomesticEtfShareSizesByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("510300.SH").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());
        DomesticEtfShareSizeItem minimalItem = minimalResponse.getItems(0);
        assertFalse(minimalItem.hasEtfName());
        assertFalse(minimalItem.hasTotalShare());
        assertFalse(minimalItem.hasExchange());
    }

    @Test
    public void getDomesticFundPortfolioByTsCode_mapsFields() {
        service = newService();
        when(fundQueryService.getFundPortfolio("000001.OF", 20240101L, 20240131L))
                .thenReturn(List.of(portfolio()));

        DomesticFundPortfolioByTsCodeAndDateRangeResponse response =
                service.getDomesticFundPortfolioByTsCodeAndDateRange(
                        DomesticFundPortfolioByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        DomesticFundPortfolioItem item = response.getItems(0);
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
    public void getDomesticFundPortfolioBySymbol_mapsFields() {
        service = newService();
        when(fundQueryService.getFundPortfolioBySymbol("600519.SH", 20240101L, 20240131L))
                .thenReturn(List.of(portfolio()));

        DomesticFundPortfolioBySymbolAndDateRangeResponse response =
                service.getDomesticFundPortfolioBySymbolAndDateRange(
                        DomesticFundPortfolioBySymbolAndDateRangeRequest.newBuilder()
                                .setSymbol("600519.SH").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000001.OF", response.getItems(0).getTsCode());
        assertEquals("600519.SH", response.getItems(0).getSymbol());
        assertEquals(1000000.0, response.getItems(0).getMkv(), 0.0);
    }

    @Test
    public void getDomesticFundPortfolio_nullNumericFields_skipsWithoutNpe() {
        service = newService();
        FundPortfolio portfolio = new FundPortfolio();
        portfolio.setTsCode("000001.OF");
        portfolio.setSymbol("600519.SH");
        when(fundQueryService.getFundPortfolio(anyString(), anyLong(), anyLong()))
                .thenReturn(List.of(portfolio));

        DomesticFundPortfolioByTsCodeAndDateRangeResponse response =
                service.getDomesticFundPortfolioByTsCodeAndDateRange(
                        DomesticFundPortfolioByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000001.OF").setStartDateTimestamp(20240101L)
                                .setEndDateTimestamp(20240131L).build());

        assertEquals(1, response.getItemsCount());
        assertEquals(0L, response.getItems(0).getAnnDate());
        assertEquals(0L, response.getItems(0).getEndDate());
        assertEquals(0.0, response.getItems(0).getMkv(), 0.0);
        assertEquals(0.0, response.getItems(0).getAmount(), 0.0);
        assertEquals(0.0, response.getItems(0).getSktMkvRatio(), 0.0);
    }

    /**
     * 旧契约 6 个 RPC 必须全部在实现类上声明（override），防止漏实现导致
     * Dubbo 调用落到生成基类的 UNIMPLEMENTED 默认实现。
     */
    @Test
    public void allSixLegacyRpcMethodsAreDeclaredOnCompatImpl() throws Exception {
        assertDeclared("getDomesticFundInfoByTsCode",
                DomesticFundInfoByTsCodeRequest.class, DomesticFundInfoByTsCodeResponse.class);
        assertDeclared("getDomesticFundNavsByTsCodeAndDateRange",
                DomesticFundNavsByTsCodeAndDateRangeRequest.class,
                DomesticFundNavsByTsCodeAndDateRangeResponse.class);
        assertDeclared("searchDomesticFundInfo",
                DomesticFundSearchRequest.class, DomesticFundSearchResponse.class);
        assertDeclared("getDomesticFundPortfolioByTsCodeAndDateRange",
                DomesticFundPortfolioByTsCodeAndDateRangeRequest.class,
                DomesticFundPortfolioByTsCodeAndDateRangeResponse.class);
        assertDeclared("getDomesticFundPortfolioBySymbolAndDateRange",
                DomesticFundPortfolioBySymbolAndDateRangeRequest.class,
                DomesticFundPortfolioBySymbolAndDateRangeResponse.class);
        assertDeclared("getDomesticEtfShareSizesByTsCodeAndDateRange",
                DomesticEtfShareSizesByTsCodeAndDateRangeRequest.class,
                DomesticEtfShareSizesByTsCodeAndDateRangeResponse.class);
    }

    private void assertDeclared(String methodName, Class<?> requestType, Class<?> responseType)
            throws Exception {
        Method method = DomesticFundServiceCompatImpl.class.getDeclaredMethod(methodName, requestType);
        assertSame(responseType, method.getReturnType());
    }
}

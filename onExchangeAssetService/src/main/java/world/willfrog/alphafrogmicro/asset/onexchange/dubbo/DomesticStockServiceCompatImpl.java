package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.domestic.idl.CbDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticCbDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticCbDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockBalancesheetQueryResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockCashflowQueryResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTradeDateRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTradeDateResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockExpressQueryResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockFinaIndicatorQueryResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockFinancialQueryRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoByTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoByTsCodeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoESItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoFullItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoSimpleItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockIncomeQueryResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockReportRcQueryResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchESRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchESResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockTsCodeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStkAhByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStkAhByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DubboDomesticStockServiceTriple;
import world.willfrog.alphafrogmicro.domestic.idl.StkAhItem;
import world.willfrog.alphafrogmicro.domestic.idl.StockBalancesheetItem;
import world.willfrog.alphafrogmicro.domestic.idl.StockCashflowItem;
import world.willfrog.alphafrogmicro.domestic.idl.StockExpressItem;
import world.willfrog.alphafrogmicro.domestic.idl.StockFinaIndicatorItem;
import world.willfrog.alphafrogmicro.domestic.idl.StockIncomeItem;
import world.willfrog.alphafrogmicro.domestic.idl.StockReportRcItem;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.CbDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StkAh;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockBalancesheet;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockCashflow;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockExpress;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockFinaIndicator;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockIncome;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockReportRc;

import java.util.List;

/**
 * 旧契约 DomesticStockService 的兼容实现：14 个只读 RPC 全部转发到
 * {@link StockQueryService}，只做「旧 proto 请求 → 领域服务 → 旧 proto 响应」的映射，
 * 不在这里写业务 SQL。
 *
 * 旧 proto 的数值字段是非 optional 的 double/int64，数据库可空列遇到 null 时跳过
 * setXxx，保持 proto 默认值 0，不能因为自动拆箱抛空指针；这与旧实现在完整数据上的
 * 输出一致，只是把空值从「抛异常」改成「返回 0」。
 */
@DubboService
@Service
@Slf4j
public class DomesticStockServiceCompatImpl
        extends DubboDomesticStockServiceTriple.DomesticStockServiceImplBase {

    /** 旧 searchStock / searchStockES 固定取 20 条 */
    private static final int SEARCH_LIMIT = 20;
    /** 旧 searchStock 在 MeiliSearch 异常时回库只取 10 条 */
    private static final int SEARCH_DB_FALLBACK_LIMIT = 10;

    private final StockQueryService stockQueryService;

    public DomesticStockServiceCompatImpl(StockQueryService stockQueryService) {
        this.stockQueryService = stockQueryService;
    }

    @Override
    public DomesticStockInfoByTsCodeResponse getStockInfoByTsCode(DomesticStockInfoByTsCodeRequest request) {
        List<StockInfo> stockInfoList = stockQueryService.findStockInfoByTsCode(request.getTsCode());
        if (stockInfoList.isEmpty()) {
            log.warn("未查询到股票基础信息: tsCode={}", request.getTsCode());
            return DomesticStockInfoByTsCodeResponse.newBuilder().build();
        }

        StockInfo stockInfo = stockInfoList.get(0);
        DomesticStockInfoFullItem.Builder builder = DomesticStockInfoFullItem.newBuilder()
                .setTsCode(nvl(stockInfo.getTsCode()))
                .setSymbol(nvl(stockInfo.getSymbol()))
                .setStockInfoId(-1)
                .setName(nvl(stockInfo.getName()));

        // 地区、行业、市场、交易所四个字段按数据来源一一对应赋值，不做交叉赋值
        if (stockInfo.getArea() != null) {
            builder.setArea(stockInfo.getArea());
        }
        if (stockInfo.getIndustry() != null) {
            builder.setIndustry(stockInfo.getIndustry());
        }
        if (stockInfo.getFullName() != null) {
            builder.setFullName(stockInfo.getFullName());
        }
        if (stockInfo.getEnName() != null) {
            builder.setEnName(stockInfo.getEnName());
        }
        if (stockInfo.getCnspell() != null) {
            builder.setCnspell(stockInfo.getCnspell());
        }
        if (stockInfo.getMarket() != null) {
            builder.setMarket(stockInfo.getMarket());
        }
        if (stockInfo.getExchange() != null) {
            builder.setExchange(stockInfo.getExchange());
        }
        if (stockInfo.getCurrType() != null) {
            builder.setCurrType(stockInfo.getCurrType());
        }
        if (stockInfo.getListStatus() != null) {
            builder.setListStatus(stockInfo.getListStatus());
        }
        if (stockInfo.getListDate() != null) {
            builder.setListDate(stockInfo.getListDate());
        }
        Long delistDate = AvailabilityCutoff.positiveDedicated(
                stockQueryService.getEarliestPositiveDelistDate(stockInfo.getTsCode()));
        if (delistDate != null) {
            builder.setDelistDate(delistDate);
        }
        if (stockInfo.getIsHs() != null) {
            builder.setIsHs(stockInfo.getIsHs());
        }
        if (stockInfo.getActName() != null) {
            builder.setActName(stockInfo.getActName());
        }
        if (stockInfo.getActEntType() != null) {
            builder.setActEntType(stockInfo.getActEntType());
        }

        return DomesticStockInfoByTsCodeResponse.newBuilder().setItem(builder.build()).build();
    }

    @Override
    public DomesticStockSearchResponse searchStock(DomesticStockSearchRequest request) {
        DomesticStockSearchResponse.Builder responseBuilder = DomesticStockSearchResponse.newBuilder();
        // 旧实现：引擎上限 20 条，数据库兜底上限 10 条；这里按旧语义分别传入
        for (StockInfo stockInfo : stockQueryService.searchStocks(
                request.getQuery(), SEARCH_LIMIT, SEARCH_DB_FALLBACK_LIMIT)) {
            responseBuilder.addItems(DomesticStockInfoSimpleItem.newBuilder()
                    .setTsCode(nvl(stockInfo.getTsCode()))
                    .setSymbol(nvl(stockInfo.getSymbol()))
                    .setName(nvl(stockInfo.getName()))
                    .setArea(nvl(stockInfo.getArea()))
                    .setIndustry(nvl(stockInfo.getIndustry())));
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockSearchESResponse searchStockES(DomesticStockSearchESRequest request) {
        DomesticStockSearchESResponse.Builder responseBuilder = DomesticStockSearchESResponse.newBuilder();
        // 旧实现：引擎与数据库兜底都是 20 条
        for (StockInfo stockInfo : stockQueryService.searchStocks(
                request.getQuery(), SEARCH_LIMIT, SEARCH_LIMIT)) {
            DomesticStockInfoESItem.Builder itemBuilder = DomesticStockInfoESItem.newBuilder()
                    .setTsCode(nvl(stockInfo.getTsCode()))
                    .setSymbol(nvl(stockInfo.getSymbol()))
                    .setName(nvl(stockInfo.getName()))
                    .setArea(nvl(stockInfo.getArea()))
                    .setIndustry(nvl(stockInfo.getIndustry()));
            if (stockInfo.getEnName() != null && !stockInfo.getEnName().isEmpty()) {
                itemBuilder.setEnName(stockInfo.getEnName());
            }
            if (stockInfo.getFullName() != null && !stockInfo.getFullName().isEmpty()) {
                itemBuilder.setFullName(stockInfo.getFullName());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockTsCodeResponse getStockTsCode(DomesticStockTsCodeRequest request) {
        DomesticStockTsCodeResponse.Builder responseBuilder = DomesticStockTsCodeResponse.newBuilder();
        for (String tsCode : stockQueryService.listStockTsCodes(request.getOffset(), request.getLimit())) {
            responseBuilder.addTsCodes(tsCode);
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockDailyByTsCodeAndDateRangeResponse getStockDailyByTsCodeAndDateRange(
            DomesticStockDailyByTsCodeAndDateRangeRequest request) {
        List<StockDaily> stockDailyList = stockQueryService.getStockDailyByTsCodeAndDateRange(
                request.getTsCode(), request.getStartDate(), request.getEndDate());
        DomesticStockDailyByTsCodeAndDateRangeResponse.Builder responseBuilder =
                DomesticStockDailyByTsCodeAndDateRangeResponse.newBuilder();
        if (stockDailyList == null) {
            log.warn("股票日线查询返回 null: tsCode={}, startDate={}, endDate={}",
                    request.getTsCode(), request.getStartDate(), request.getEndDate());
            return responseBuilder.build();
        }
        for (StockDaily stockDaily : stockDailyList) {
            DomesticStockDailyItem.Builder itemBuilder = dailyItemBuilder(stockDaily);
            // 指标库扩充：请求带对应列名时才填新列
            for (String column : request.getIncludeColumnsList()) {
                switch (column) {
                    case "adj_factor" -> {
                        if (stockDaily.getAdjFactor() != null) {
                            itemBuilder.setAdjFactor(stockDaily.getAdjFactor());
                        }
                    }
                    case "valuation" -> {
                        if (stockDaily.getValuation() != null) {
                            itemBuilder.setValuation(stockDaily.getValuation());
                        }
                    }
                    case "share_turnover" -> {
                        if (stockDaily.getShareTurnover() != null) {
                            itemBuilder.setShareTurnover(stockDaily.getShareTurnover());
                        }
                    }
                    default -> log.warn("请求了未知的 includeColumn: {}", column);
                }
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockDailyByTradeDateResponse getStockDailyByTradeDate(
            DomesticStockDailyByTradeDateRequest request) {
        List<StockDaily> stockDailyList = stockQueryService.getStockDailyByTradeDate(request.getTradeDate());
        DomesticStockDailyByTradeDateResponse.Builder responseBuilder =
                DomesticStockDailyByTradeDateResponse.newBuilder();
        if (stockDailyList == null) {
            // 旧实现在这里没有判空，交易日无数据时必须返回空响应而不是抛空指针
            log.warn("交易日股票日线查询返回 null: tradeDate={}", request.getTradeDate());
            return responseBuilder.build();
        }
        for (StockDaily stockDaily : stockDailyList) {
            responseBuilder.addItems(dailyItemBuilder(stockDaily).build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticCbDailyByTsCodeAndDateRangeResponse getCbDailyByTsCodeAndDateRange(
            DomesticCbDailyByTsCodeAndDateRangeRequest request) {
        List<CbDaily> rows = stockQueryService.getCbDailyByTsCodeAndDateRange(
                request.getTsCode(), request.getStartDate(), request.getEndDate());
        DomesticCbDailyByTsCodeAndDateRangeResponse.Builder responseBuilder =
                DomesticCbDailyByTsCodeAndDateRangeResponse.newBuilder();
        for (CbDaily row : rows) {
            CbDailyItem.Builder itemBuilder = CbDailyItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setTradeDate(row.getTradeDate() == null ? 0L : row.getTradeDate())
                    .setPremium(nvl(row.getPremium()));
            if (row.getPreClose() != null) {
                itemBuilder.setPreClose(row.getPreClose());
            }
            if (row.getOpen() != null) {
                itemBuilder.setOpen(row.getOpen());
            }
            if (row.getHigh() != null) {
                itemBuilder.setHigh(row.getHigh());
            }
            if (row.getLow() != null) {
                itemBuilder.setLow(row.getLow());
            }
            if (row.getClose() != null) {
                itemBuilder.setClose(row.getClose());
            }
            if (row.getChange() != null) {
                itemBuilder.setChange(row.getChange());
            }
            if (row.getPctChg() != null) {
                itemBuilder.setPctChg(row.getPctChg());
            }
            if (row.getVol() != null) {
                itemBuilder.setVol(row.getVol());
            }
            if (row.getAmount() != null) {
                itemBuilder.setAmount(row.getAmount());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStkAhByTsCodeAndDateRangeResponse getStkAhByTsCodeAndDateRange(
            DomesticStkAhByTsCodeAndDateRangeRequest request) {
        List<StkAh> rows = stockQueryService.getStkAhByTsCodeAndDateRange(
                request.getTsCode(), request.getStartDate(), request.getEndDate());
        DomesticStkAhByTsCodeAndDateRangeResponse.Builder responseBuilder =
                DomesticStkAhByTsCodeAndDateRangeResponse.newBuilder();
        for (StkAh row : rows) {
            StkAhItem.Builder itemBuilder = StkAhItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setHkCode(nvl(row.getHkCode()))
                    .setTradeDate(row.getTradeDate() == null ? 0L : row.getTradeDate());
            if (row.getClose() != null) {
                itemBuilder.setClose(row.getClose());
            }
            if (row.getHkClose() != null) {
                itemBuilder.setHkClose(row.getHkClose());
            }
            if (row.getPctChg() != null) {
                itemBuilder.setPctChg(row.getPctChg());
            }
            if (row.getHkPctChg() != null) {
                itemBuilder.setHkPctChg(row.getHkPctChg());
            }
            if (row.getAhComparison() != null) {
                itemBuilder.setAhComparison(row.getAhComparison());
            }
            if (row.getAhPremium() != null) {
                itemBuilder.setAhPremium(row.getAhPremium());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockIncomeQueryResponse queryStockIncome(DomesticStockFinancialQueryRequest request) {
        List<StockIncome> rows = stockQueryService.queryStockIncome(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        DomesticStockIncomeQueryResponse.Builder responseBuilder = DomesticStockIncomeQueryResponse.newBuilder();
        for (StockIncome row : rows) {
            StockIncomeItem.Builder itemBuilder = StockIncomeItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setReportType(nvl(row.getReportType()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setFAnnDate(formatDate(row.getFAnnDate()));
            if (row.getTotalRevenue() != null) {
                itemBuilder.setTotalRevenue(row.getTotalRevenue());
            }
            if (row.getRevenue() != null) {
                itemBuilder.setRevenue(row.getRevenue());
            }
            if (row.getNIncome() != null) {
                itemBuilder.setNIncome(row.getNIncome());
            }
            if (row.getNIncomeAttrP() != null) {
                itemBuilder.setNIncomeAttrP(row.getNIncomeAttrP());
            }
            if (row.getBasicEps() != null) {
                itemBuilder.setBasicEps(row.getBasicEps());
            }
            if (row.getEbit() != null) {
                itemBuilder.setEbit(row.getEbit());
            }
            if (row.getEbitda() != null) {
                itemBuilder.setEbitda(row.getEbitda());
            }
            if (row.getRdExp() != null) {
                itemBuilder.setRdExp(row.getRdExp());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockBalancesheetQueryResponse queryStockBalancesheet(DomesticStockFinancialQueryRequest request) {
        List<StockBalancesheet> rows = stockQueryService.queryStockBalancesheet(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        DomesticStockBalancesheetQueryResponse.Builder responseBuilder =
                DomesticStockBalancesheetQueryResponse.newBuilder();
        for (StockBalancesheet row : rows) {
            StockBalancesheetItem.Builder itemBuilder = StockBalancesheetItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setReportType(nvl(row.getReportType()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setFAnnDate(formatDate(row.getFAnnDate()));
            if (row.getTotalAssets() != null) {
                itemBuilder.setTotalAssets(row.getTotalAssets());
            }
            if (row.getTotalLiab() != null) {
                itemBuilder.setTotalLiab(row.getTotalLiab());
            }
            if (row.getTotalCurAssets() != null) {
                itemBuilder.setTotalCurAssets(row.getTotalCurAssets());
            }
            if (row.getTotalCurLiab() != null) {
                itemBuilder.setTotalCurLiab(row.getTotalCurLiab());
            }
            if (row.getTotalHldrEqyExcMinInt() != null) {
                itemBuilder.setTotalHldrEqyExcMinInt(row.getTotalHldrEqyExcMinInt());
            }
            if (row.getMoneyCap() != null) {
                itemBuilder.setMoneyCap(row.getMoneyCap());
            }
            if (row.getInventories() != null) {
                itemBuilder.setInventories(row.getInventories());
            }
            if (row.getLtBorr() != null) {
                itemBuilder.setLtBorr(row.getLtBorr());
            }
            if (row.getStBorr() != null) {
                itemBuilder.setStBorr(row.getStBorr());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockCashflowQueryResponse queryStockCashflow(DomesticStockFinancialQueryRequest request) {
        List<StockCashflow> rows = stockQueryService.queryStockCashflow(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        DomesticStockCashflowQueryResponse.Builder responseBuilder = DomesticStockCashflowQueryResponse.newBuilder();
        for (StockCashflow row : rows) {
            StockCashflowItem.Builder itemBuilder = StockCashflowItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setReportType(nvl(row.getReportType()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setFAnnDate(formatDate(row.getFAnnDate()));
            if (row.getNCashflowAct() != null) {
                itemBuilder.setNCashflowAct(row.getNCashflowAct());
            }
            if (row.getNCashflowInvAct() != null) {
                itemBuilder.setNCashflowInvAct(row.getNCashflowInvAct());
            }
            if (row.getNCashFlowsFncAct() != null) {
                itemBuilder.setNCashFlowsFncAct(row.getNCashFlowsFncAct());
            }
            if (row.getFreeCashflow() != null) {
                itemBuilder.setFreeCashflow(row.getFreeCashflow());
            }
            if (row.getCFrSaleSg() != null) {
                itemBuilder.setCFrSaleSg(row.getCFrSaleSg());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockExpressQueryResponse queryStockExpress(DomesticStockFinancialQueryRequest request) {
        List<StockExpress> rows = stockQueryService.queryStockExpress(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        DomesticStockExpressQueryResponse.Builder responseBuilder = DomesticStockExpressQueryResponse.newBuilder();
        for (StockExpress row : rows) {
            StockExpressItem.Builder itemBuilder = StockExpressItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setPerfSummary(nvl(row.getPerfSummary()));
            if (row.getRevenue() != null) {
                itemBuilder.setRevenue(row.getRevenue());
            }
            if (row.getOperateProfit() != null) {
                itemBuilder.setOperateProfit(row.getOperateProfit());
            }
            if (row.getNIncome() != null) {
                itemBuilder.setNIncome(row.getNIncome());
            }
            if (row.getTotalAssets() != null) {
                itemBuilder.setTotalAssets(row.getTotalAssets());
            }
            if (row.getTotalHldrEqyExcMinInt() != null) {
                itemBuilder.setTotalHldrEqyExcMinInt(row.getTotalHldrEqyExcMinInt());
            }
            if (row.getDilutedEps() != null) {
                itemBuilder.setDilutedEps(row.getDilutedEps());
            }
            if (row.getDilutedRoe() != null) {
                itemBuilder.setDilutedRoe(row.getDilutedRoe());
            }
            if (row.getYoyNetProfit() != null) {
                itemBuilder.setYoyNetProfit(row.getYoyNetProfit());
            }
            if (row.getYoySales() != null) {
                itemBuilder.setYoySales(row.getYoySales());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockFinaIndicatorQueryResponse queryStockFinaIndicator(DomesticStockFinancialQueryRequest request) {
        List<StockFinaIndicator> rows = stockQueryService.queryStockFinaIndicator(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        DomesticStockFinaIndicatorQueryResponse.Builder responseBuilder =
                DomesticStockFinaIndicatorQueryResponse.newBuilder();
        for (StockFinaIndicator row : rows) {
            responseBuilder.addItems(StockFinaIndicatorItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setProfitability(nvl(row.getProfitability()))
                    .setPerShare(nvl(row.getPerShare()))
                    .setCapitalCash(nvl(row.getCapitalCash()))
                    .setGrowth(nvl(row.getGrowth()))
                    .setExtended(nvl(row.getExtended())));
        }
        return responseBuilder.build();
    }

    @Override
    public DomesticStockReportRcQueryResponse queryStockReportRc(DomesticStockFinancialQueryRequest request) {
        List<StockReportRc> rows = stockQueryService.queryStockReportRc(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        DomesticStockReportRcQueryResponse.Builder responseBuilder =
                DomesticStockReportRcQueryResponse.newBuilder();
        for (StockReportRc row : rows) {
            StockReportRcItem.Builder itemBuilder = StockReportRcItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setName(nvl(row.getName()))
                    .setReportDate(formatDate(row.getReportDate()))
                    .setOrgName(nvl(row.getOrgName()))
                    .setAuthorName(nvl(row.getAuthorName()))
                    .setQuarter(nvl(row.getQuarter()))
                    .setReportTitle(nvl(row.getReportTitle()))
                    .setClassify(nvl(row.getClassify()))
                    .setRating(nvl(row.getRating()));
            if (row.getOpRt() != null) {
                itemBuilder.setOpRt(row.getOpRt());
            }
            if (row.getOpPr() != null) {
                itemBuilder.setOpPr(row.getOpPr());
            }
            if (row.getTp() != null) {
                itemBuilder.setTp(row.getTp());
            }
            if (row.getNp() != null) {
                itemBuilder.setNp(row.getNp());
            }
            if (row.getEps() != null) {
                itemBuilder.setEps(row.getEps());
            }
            if (row.getPe() != null) {
                itemBuilder.setPe(row.getPe());
            }
            if (row.getRd() != null) {
                itemBuilder.setRd(row.getRd());
            }
            if (row.getRoe() != null) {
                itemBuilder.setRoe(row.getRoe());
            }
            if (row.getEvEbitda() != null) {
                itemBuilder.setEvEbitda(row.getEvEbitda());
            }
            if (row.getMaxPrice() != null) {
                itemBuilder.setMaxPrice(row.getMaxPrice());
            }
            if (row.getMinPrice() != null) {
                itemBuilder.setMinPrice(row.getMinPrice());
            }
            responseBuilder.addItems(itemBuilder.build());
        }
        return responseBuilder.build();
    }

    /**
     * 日线基础列映射：数据库行情列可空（估值/复权骨架行），null 时跳过 setXxx，
     * 保持 proto 默认值 0，避免自动拆箱空指针。
     */
    private DomesticStockDailyItem.Builder dailyItemBuilder(StockDaily stockDaily) {
        DomesticStockDailyItem.Builder itemBuilder = DomesticStockDailyItem.newBuilder()
                .setStockDailyId(-1)
                .setTsCode(nvl(stockDaily.getTsCode()));
        if (stockDaily.getTradeDate() != null) {
            itemBuilder.setTradeDate(stockDaily.getTradeDate());
        }
        if (stockDaily.getClose() != null) {
            itemBuilder.setClose(stockDaily.getClose());
        }
        if (stockDaily.getOpen() != null) {
            itemBuilder.setOpen(stockDaily.getOpen());
        }
        if (stockDaily.getHigh() != null) {
            itemBuilder.setHigh(stockDaily.getHigh());
        }
        if (stockDaily.getLow() != null) {
            itemBuilder.setLow(stockDaily.getLow());
        }
        if (stockDaily.getPreClose() != null) {
            itemBuilder.setPreClose(stockDaily.getPreClose());
        }
        if (stockDaily.getChange() != null) {
            itemBuilder.setChange(stockDaily.getChange());
        }
        if (stockDaily.getPctChg() != null) {
            itemBuilder.setPctChg(stockDaily.getPctChg());
        }
        if (stockDaily.getVol() != null) {
            itemBuilder.setVol(stockDaily.getVol());
        }
        if (stockDaily.getAmount() != null) {
            itemBuilder.setAmount(stockDaily.getAmount());
        }
        return itemBuilder;
    }

    /** 旧契约把 YYYYMMDD 文本转成毫秒时间戳的方式保持不变 */
    private long toTimestamp(String period) {
        return DateConvertUtils.convertDateStrToLong(period, "yyyyMMdd");
    }

    private String formatDate(Long timestamp) {
        return timestamp == null ? "" : DateConvertUtils.convertTimestampToString(timestamp, "yyyyMMdd");
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }
}

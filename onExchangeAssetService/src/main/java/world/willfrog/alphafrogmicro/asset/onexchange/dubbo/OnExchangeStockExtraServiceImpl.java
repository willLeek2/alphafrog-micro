package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.DubboOnExchangeStockExtraServiceTriple;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockBalancesheetItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockBalancesheetQueryResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCashflowItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCashflowQueryResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCbDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCbDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCbDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockExpressItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockExpressQueryResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockFinaIndicatorItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockFinaIndicatorQueryResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockFinancialQueryRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockIncomeItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockIncomeQueryResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockReportRcItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockReportRcQueryResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockStkAhByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockStkAhByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockStkAhItem;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.CbDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StkAh;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockBalancesheet;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockCashflow;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockExpress;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockFinaIndicator;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockIncome;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockReportRc;

import java.util.List;

/**
 * 新契约 OnExchangeStockExtraService 的实现：财务报表、财务指标、盈利预测、
 * 可转债日线与 AH 比价。只做「新 proto 请求 → 领域服务 → 新 proto 响应」的映射，
 * 业务查询逻辑全部在 {@link StockQueryService} 里。
 *
 * 新 proto 的数值字段是 optional：数据库可空列在响应里保持「没有值」，不用 0 冒充。
 */
@DubboService
@Service
@Slf4j
public class OnExchangeStockExtraServiceImpl
        extends DubboOnExchangeStockExtraServiceTriple.OnExchangeStockExtraServiceImplBase {

    private final StockQueryService stockQueryService;

    public OnExchangeStockExtraServiceImpl(StockQueryService stockQueryService) {
        this.stockQueryService = stockQueryService;
    }

    @Override
    public StockIncomeQueryResponse queryStockIncome(StockFinancialQueryRequest request) {
        List<StockIncome> rows = stockQueryService.queryStockIncome(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        StockIncomeQueryResponse.Builder response = StockIncomeQueryResponse.newBuilder();
        for (StockIncome row : rows) {
            StockIncomeItem.Builder item = StockIncomeItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setReportType(nvl(row.getReportType()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setFAnnDate(formatDate(row.getFAnnDate()));
            if (row.getTotalRevenue() != null) {
                item.setTotalRevenue(row.getTotalRevenue());
            }
            if (row.getRevenue() != null) {
                item.setRevenue(row.getRevenue());
            }
            if (row.getNIncome() != null) {
                item.setNIncome(row.getNIncome());
            }
            if (row.getNIncomeAttrP() != null) {
                item.setNIncomeAttrP(row.getNIncomeAttrP());
            }
            if (row.getBasicEps() != null) {
                item.setBasicEps(row.getBasicEps());
            }
            if (row.getEbit() != null) {
                item.setEbit(row.getEbit());
            }
            if (row.getEbitda() != null) {
                item.setEbitda(row.getEbitda());
            }
            if (row.getRdExp() != null) {
                item.setRdExp(row.getRdExp());
            }
            response.addItems(item);
        }
        return response.build();
    }

    @Override
    public StockBalancesheetQueryResponse queryStockBalancesheet(StockFinancialQueryRequest request) {
        List<StockBalancesheet> rows = stockQueryService.queryStockBalancesheet(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        StockBalancesheetQueryResponse.Builder response = StockBalancesheetQueryResponse.newBuilder();
        for (StockBalancesheet row : rows) {
            StockBalancesheetItem.Builder item = StockBalancesheetItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setReportType(nvl(row.getReportType()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setFAnnDate(formatDate(row.getFAnnDate()));
            if (row.getTotalAssets() != null) {
                item.setTotalAssets(row.getTotalAssets());
            }
            if (row.getTotalLiab() != null) {
                item.setTotalLiab(row.getTotalLiab());
            }
            if (row.getTotalCurAssets() != null) {
                item.setTotalCurAssets(row.getTotalCurAssets());
            }
            if (row.getTotalCurLiab() != null) {
                item.setTotalCurLiab(row.getTotalCurLiab());
            }
            if (row.getTotalHldrEqyExcMinInt() != null) {
                item.setTotalHldrEqyExcMinInt(row.getTotalHldrEqyExcMinInt());
            }
            if (row.getMoneyCap() != null) {
                item.setMoneyCap(row.getMoneyCap());
            }
            if (row.getInventories() != null) {
                item.setInventories(row.getInventories());
            }
            if (row.getLtBorr() != null) {
                item.setLtBorr(row.getLtBorr());
            }
            if (row.getStBorr() != null) {
                item.setStBorr(row.getStBorr());
            }
            response.addItems(item);
        }
        return response.build();
    }

    @Override
    public StockCashflowQueryResponse queryStockCashflow(StockFinancialQueryRequest request) {
        List<StockCashflow> rows = stockQueryService.queryStockCashflow(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        StockCashflowQueryResponse.Builder response = StockCashflowQueryResponse.newBuilder();
        for (StockCashflow row : rows) {
            StockCashflowItem.Builder item = StockCashflowItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setReportType(nvl(row.getReportType()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setFAnnDate(formatDate(row.getFAnnDate()));
            if (row.getNCashflowAct() != null) {
                item.setNCashflowAct(row.getNCashflowAct());
            }
            if (row.getNCashflowInvAct() != null) {
                item.setNCashflowInvAct(row.getNCashflowInvAct());
            }
            if (row.getNCashFlowsFncAct() != null) {
                item.setNCashFlowsFncAct(row.getNCashFlowsFncAct());
            }
            if (row.getFreeCashflow() != null) {
                item.setFreeCashflow(row.getFreeCashflow());
            }
            if (row.getCFrSaleSg() != null) {
                item.setCFrSaleSg(row.getCFrSaleSg());
            }
            response.addItems(item);
        }
        return response.build();
    }

    @Override
    public StockExpressQueryResponse queryStockExpress(StockFinancialQueryRequest request) {
        List<StockExpress> rows = stockQueryService.queryStockExpress(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        StockExpressQueryResponse.Builder response = StockExpressQueryResponse.newBuilder();
        for (StockExpress row : rows) {
            StockExpressItem.Builder item = StockExpressItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setPerfSummary(nvl(row.getPerfSummary()));
            if (row.getRevenue() != null) {
                item.setRevenue(row.getRevenue());
            }
            if (row.getOperateProfit() != null) {
                item.setOperateProfit(row.getOperateProfit());
            }
            if (row.getNIncome() != null) {
                item.setNIncome(row.getNIncome());
            }
            if (row.getTotalAssets() != null) {
                item.setTotalAssets(row.getTotalAssets());
            }
            if (row.getTotalHldrEqyExcMinInt() != null) {
                item.setTotalHldrEqyExcMinInt(row.getTotalHldrEqyExcMinInt());
            }
            if (row.getDilutedEps() != null) {
                item.setDilutedEps(row.getDilutedEps());
            }
            if (row.getDilutedRoe() != null) {
                item.setDilutedRoe(row.getDilutedRoe());
            }
            if (row.getYoyNetProfit() != null) {
                item.setYoyNetProfit(row.getYoyNetProfit());
            }
            if (row.getYoySales() != null) {
                item.setYoySales(row.getYoySales());
            }
            response.addItems(item);
        }
        return response.build();
    }

    @Override
    public StockFinaIndicatorQueryResponse queryStockFinaIndicator(StockFinancialQueryRequest request) {
        List<StockFinaIndicator> rows = stockQueryService.queryStockFinaIndicator(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        StockFinaIndicatorQueryResponse.Builder response = StockFinaIndicatorQueryResponse.newBuilder();
        for (StockFinaIndicator row : rows) {
            response.addItems(StockFinaIndicatorItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setEndDate(formatDate(row.getEndDate()))
                    .setAnnDate(formatDate(row.getAnnDate()))
                    .setProfitability(nvl(row.getProfitability()))
                    .setPerShare(nvl(row.getPerShare()))
                    .setCapitalCash(nvl(row.getCapitalCash()))
                    .setGrowth(nvl(row.getGrowth()))
                    .setExtended(nvl(row.getExtended())));
        }
        return response.build();
    }

    @Override
    public StockReportRcQueryResponse queryStockReportRc(StockFinancialQueryRequest request) {
        List<StockReportRc> rows = stockQueryService.queryStockReportRc(
                request.getTsCode(),
                toTimestamp(request.getStartPeriod()),
                toTimestamp(request.getEndPeriod()));
        StockReportRcQueryResponse.Builder response = StockReportRcQueryResponse.newBuilder();
        for (StockReportRc row : rows) {
            StockReportRcItem.Builder item = StockReportRcItem.newBuilder()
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
                item.setOpRt(row.getOpRt());
            }
            if (row.getOpPr() != null) {
                item.setOpPr(row.getOpPr());
            }
            if (row.getTp() != null) {
                item.setTp(row.getTp());
            }
            if (row.getNp() != null) {
                item.setNp(row.getNp());
            }
            if (row.getEps() != null) {
                item.setEps(row.getEps());
            }
            if (row.getPe() != null) {
                item.setPe(row.getPe());
            }
            if (row.getRd() != null) {
                item.setRd(row.getRd());
            }
            if (row.getRoe() != null) {
                item.setRoe(row.getRoe());
            }
            if (row.getEvEbitda() != null) {
                item.setEvEbitda(row.getEvEbitda());
            }
            if (row.getMaxPrice() != null) {
                item.setMaxPrice(row.getMaxPrice());
            }
            if (row.getMinPrice() != null) {
                item.setMinPrice(row.getMinPrice());
            }
            response.addItems(item);
        }
        return response.build();
    }

    @Override
    public StockCbDailyByTsCodeAndDateRangeResponse getCbDailyByTsCodeAndDateRange(
            StockCbDailyByTsCodeAndDateRangeRequest request) {
        List<CbDaily> rows = stockQueryService.getCbDailyByTsCodeAndDateRange(
                request.getTsCode(), request.getStartDate(), request.getEndDate());
        StockCbDailyByTsCodeAndDateRangeResponse.Builder response =
                StockCbDailyByTsCodeAndDateRangeResponse.newBuilder();
        for (CbDaily row : rows) {
            StockCbDailyItem.Builder item = StockCbDailyItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setTradeDate(row.getTradeDate() == null ? 0L : row.getTradeDate())
                    .setPremium(nvl(row.getPremium()));
            if (row.getPreClose() != null) {
                item.setPreClose(row.getPreClose());
            }
            if (row.getOpen() != null) {
                item.setOpen(row.getOpen());
            }
            if (row.getHigh() != null) {
                item.setHigh(row.getHigh());
            }
            if (row.getLow() != null) {
                item.setLow(row.getLow());
            }
            if (row.getClose() != null) {
                item.setClose(row.getClose());
            }
            if (row.getChange() != null) {
                item.setChange(row.getChange());
            }
            if (row.getPctChg() != null) {
                item.setPctChg(row.getPctChg());
            }
            if (row.getVol() != null) {
                item.setVol(row.getVol());
            }
            if (row.getAmount() != null) {
                item.setAmount(row.getAmount());
            }
            response.addItems(item);
        }
        return response.build();
    }

    @Override
    public StockStkAhByTsCodeAndDateRangeResponse getStkAhByTsCodeAndDateRange(
            StockStkAhByTsCodeAndDateRangeRequest request) {
        List<StkAh> rows = stockQueryService.getStkAhByTsCodeAndDateRange(
                request.getTsCode(), request.getStartDate(), request.getEndDate());
        StockStkAhByTsCodeAndDateRangeResponse.Builder response =
                StockStkAhByTsCodeAndDateRangeResponse.newBuilder();
        for (StkAh row : rows) {
            StockStkAhItem.Builder item = StockStkAhItem.newBuilder()
                    .setTsCode(nvl(row.getTsCode()))
                    .setHkCode(nvl(row.getHkCode()))
                    .setTradeDate(row.getTradeDate() == null ? 0L : row.getTradeDate());
            if (row.getClose() != null) {
                item.setClose(row.getClose());
            }
            if (row.getHkClose() != null) {
                item.setHkClose(row.getHkClose());
            }
            if (row.getPctChg() != null) {
                item.setPctChg(row.getPctChg());
            }
            if (row.getHkPctChg() != null) {
                item.setHkPctChg(row.getHkPctChg());
            }
            if (row.getAhComparison() != null) {
                item.setAhComparison(row.getAhComparison());
            }
            if (row.getAhPremium() != null) {
                item.setAhPremium(row.getAhPremium());
            }
            response.addItems(item);
        }
        return response.build();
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

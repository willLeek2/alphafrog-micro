package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.IndexQueryService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexInfoByTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexInfoByTsCodeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexInfoFullItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexInfoSimpleItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexSearchResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByConCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByConCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDaysCountRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDaysCountResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDayStatusRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDayStatusResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DubboDomesticIndexServiceTriple;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDailyBasic;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexWeight;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 旧契约 DomesticIndexService 的兼容实现：请求转内部领域调用，结果转回旧 proto。
 *
 * 只做 proto 映射，不写业务 SQL。旧契约的语义保持：
 * - 日线按代码查询在数据库异常时返回空响应；
 * - 成分股权重查询在数据库异常时抛 RuntimeException（旧实现行为）；
 * - 可空数值字段取不到时保持 proto 默认值 0，可空字符串给空串，不能抛空指针。
 *
 * 本次补齐旧契约从未实现的 getDomesticIndexDailyByTradeDate：
 * 请求复用按代码+日期范围的消息，语义是按单一交易日（取 startDate，为空时取 endDate）
 * 查询全部指数日线。
 */
@Slf4j
@DubboService
public class DomesticIndexServiceCompatImpl
        extends DubboDomesticIndexServiceTriple.DomesticIndexServiceImplBase {

    private final IndexQueryService indexQueryService;

    public DomesticIndexServiceCompatImpl(IndexQueryService indexQueryService) {
        this.indexQueryService = indexQueryService;
    }

    @Override
    public DomesticIndexInfoByTsCodeResponse getDomesticIndexInfoByTsCode(DomesticIndexInfoByTsCodeRequest request) {
        IndexInfo indexInfo = indexQueryService.findIndexInfoByTsCode(request.getTsCode());
        if (indexInfo == null) {
            log.warn("Index info not found for tsCode: {}", request.getTsCode());
            return DomesticIndexInfoByTsCodeResponse.newBuilder().build();
        }

        DomesticIndexInfoFullItem.Builder builder = DomesticIndexInfoFullItem.newBuilder()
                .setTsCode(stringValue(indexInfo.getTsCode()))
                .setName(stringValue(indexInfo.getName()))
                // fullname 在数据库里可空；旧实现直接 setFullname(null) 会抛空指针，这里统一转空串
                .setFullname(stringValue(indexInfo.getFullName()))
                .setMarket(stringValue(indexInfo.getMarket()));
        if (indexInfo.getPublisher() != null) {
            builder.setPublisher(indexInfo.getPublisher());
        }
        if (indexInfo.getIndexType() != null) {
            builder.setIndexType(indexInfo.getIndexType());
        }
        if (indexInfo.getCategory() != null) {
            builder.setCategory(indexInfo.getCategory());
        }
        if (indexInfo.getBaseDate() != null) {
            builder.setBaseDate(indexInfo.getBaseDate());
        }
        if (indexInfo.getBasePoint() != null) {
            builder.setBasePoint(indexInfo.getBasePoint());
        }
        if (indexInfo.getListDate() != null) {
            builder.setListDate(indexInfo.getListDate());
        }
        if (indexInfo.getWeightRule() != null) {
            builder.setWeightRule(indexInfo.getWeightRule());
        }
        if (indexInfo.getDesc() != null) {
            builder.setDesc(indexInfo.getDesc());
        }
        if (indexInfo.getExpDate() != null) {
            builder.setExpDate(indexInfo.getExpDate());
        }
        return DomesticIndexInfoByTsCodeResponse.newBuilder().setItem(builder.build()).build();
    }

    @Override
    public DomesticIndexSearchResponse searchDomesticIndex(DomesticIndexSearchRequest request) {
        String query = request.getQuery();
        if (query == null || query.isBlank()) {
            return DomesticIndexSearchResponse.newBuilder().build();
        }
        DomesticIndexSearchResponse.Builder builder = DomesticIndexSearchResponse.newBuilder();
        for (IndexInfo indexInfo : indexQueryService.searchIndices(query, 200, request.getIncludeNoQuoteIndices())) {
            if (indexInfo == null) {
                continue;
            }
            builder.addItems(DomesticIndexInfoSimpleItem.newBuilder()
                    .setTsCode(stringValue(indexInfo.getTsCode()))
                    .setName(stringValue(indexInfo.getName()))
                    .setFullname(stringValue(indexInfo.getFullName()))
                    .setMarket(stringValue(indexInfo.getMarket()))
                    .setHasDaily(resolveHasDaily(indexInfo))
                    .build());
        }
        return builder.build();
    }

    @Override
    public DomesticIndexDailyByTsCodeAndDateRangeResponse getDomesticIndexDailyByTsCodeAndDateRange(
            DomesticIndexDailyByTsCodeAndDateRangeRequest request) {
        List<IndexDaily> indexDailies;
        try {
            indexDailies = indexQueryService.getIndexDailyByTsCodeAndDateRange(
                    request.getTsCode(), request.getStartDate(), request.getEndDate());
        } catch (RuntimeException e) {
            log.error("Error occurred while getting index daily data for tsCode: {}, dateRange: {}-{}",
                    request.getTsCode(), request.getStartDate(), request.getEndDate(), e);
            return DomesticIndexDailyByTsCodeAndDateRangeResponse.newBuilder().build();
        }
        if (indexDailies == null || indexDailies.isEmpty()) {
            log.warn("Index daily data not found for tsCode: {}, dateRange: {}-{}",
                    request.getTsCode(), request.getStartDate(), request.getEndDate());
            return DomesticIndexDailyByTsCodeAndDateRangeResponse.newBuilder().build();
        }

        List<String> includeColumns = request.getIncludeColumnsList();
        boolean wantPeTtm = includeColumns.contains("pe_ttm");
        boolean wantPb = includeColumns.contains("pb");
        Map<Long, IndexDailyBasic> basicByTradeDate = new HashMap<>();
        if (wantPeTtm || wantPb) {
            try {
                for (IndexDailyBasic basic : indexQueryService.getIndexDailyBasicsByTsCodeAndDateRange(
                        request.getTsCode(), request.getStartDate(), request.getEndDate())) {
                    if (basic != null && basic.getTradeDate() != null) {
                        basicByTradeDate.put(basic.getTradeDate(), basic);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Index daily basic fetch failed for tsCode: {}, continuing without valuation columns: {}",
                        request.getTsCode(), e.getMessage());
            }
        }

        DomesticIndexDailyByTsCodeAndDateRangeResponse.Builder builder =
                DomesticIndexDailyByTsCodeAndDateRangeResponse.newBuilder();
        for (IndexDaily indexDaily : indexDailies) {
            if (indexDaily != null) {
                builder.addItems(toDailyItem(indexDaily, wantPeTtm, wantPb, basicByTradeDate));
            }
        }

        IndexQueryService.IndexCompleteness completeness = indexQueryService.getIndexCompleteness(
                request.getTsCode(), request.getStartDate(), request.getEndDate());
        builder.setComplete(completeness.isComplete())
                .setExpectedTradingDays(completeness.getExpectedTradingDays())
                .setActualTradingDays(completeness.getActualTradingDays())
                .setMissingCount(completeness.getMissingCount())
                .setUpstreamGap(completeness.isUpstreamGap());
        if (completeness.getMissingDates() != null && !completeness.getMissingDates().isEmpty()) {
            builder.addAllMissingDates(completeness.getMissingDates());
        }
        return builder.build();
    }

    @Override
    public DomesticIndexDailyByTsCodeAndDateRangeResponse getDomesticIndexDailyByTradeDate(
            DomesticIndexDailyByTsCodeAndDateRangeRequest request) {
        // 旧消息没有独立的 tradeDate 字段：按约定取 startDate，为空时退到 endDate
        long tradeDate = request.getStartDate() != 0 ? request.getStartDate() : request.getEndDate();
        DomesticIndexDailyByTsCodeAndDateRangeResponse.Builder builder =
                DomesticIndexDailyByTsCodeAndDateRangeResponse.newBuilder();
        List<IndexDaily> indexDailies = indexQueryService.getIndexDailyByTradeDate(tradeDate);
        if (indexDailies == null) {
            return builder.build();
        }
        for (IndexDaily indexDaily : indexDailies) {
            if (indexDaily != null) {
                builder.addItems(toDailyItem(indexDaily, false, false, Map.of()));
            }
        }
        return builder.build();
    }

    @Override
    public DomesticTradingDaysCountResponse getTradingDaysCountByDateRange(DomesticTradingDaysCountRequest request) {
        IndexQueryService.TradingDaysCount count = indexQueryService.getTradingDaysCountByDateRange(
                request.getExchange(), request.getStartDate(), request.getEndDate());
        return DomesticTradingDaysCountResponse.newBuilder()
                .setExchange(count.getExchange())
                .setStartDate(count.getStartDate())
                .setEndDate(count.getEndDate())
                .setTradingDaysCount(count.getTradingDaysCount())
                .setFirstTradingDate(count.getFirstTradingDate())
                .setLastTradingDate(count.getLastTradingDate())
                .build();
    }

    @Override
    public DomesticTradingDayStatusResponse isTradingDay(DomesticTradingDayStatusRequest request) {
        IndexQueryService.TradingDayStatus status =
                indexQueryService.isTradingDay(request.getExchange(), request.getDate());
        return DomesticTradingDayStatusResponse.newBuilder()
                .setExchange(status.getExchange())
                .setDate(status.getDate())
                .setTradingDay(status.isTradingDay())
                .setCalendarRecordFound(status.isCalendarRecordFound())
                .build();
    }

    @Override
    public DomesticIndexWeightByTsCodeAndDateRangeResponse getDomesticIndexWeightByTsCodeAndDateRange(
            DomesticIndexWeightByTsCodeAndDateRangeRequest request) {
        List<IndexWeight> indexWeights;
        try {
            indexWeights = indexQueryService.getIndexWeightsByTsCodeAndDateRange(
                    request.getTsCode(), request.getStartDate(), request.getEndDate());
        } catch (Exception e) {
            log.error("Error occurred while getting index weight data for tsCode: {}, dateRange: {}-{}",
                    request.getTsCode(), request.getStartDate(), request.getEndDate(), e);
            // 旧实现行为：成分股权重查询失败向调用方抛 RuntimeException
            throw new RuntimeException("Failed to get index weight data for tsCode: " + request.getTsCode(), e);
        }
        if (indexWeights == null || indexWeights.isEmpty()) {
            log.warn("Index weight data not found for tsCode: {}, dateRange: {}-{}",
                    request.getTsCode(), request.getStartDate(), request.getEndDate());
            return DomesticIndexWeightByTsCodeAndDateRangeResponse.newBuilder().build();
        }
        DomesticIndexWeightByTsCodeAndDateRangeResponse.Builder builder =
                DomesticIndexWeightByTsCodeAndDateRangeResponse.newBuilder();
        for (IndexWeight indexWeight : indexWeights) {
            if (indexWeight != null) {
                builder.addItems(toWeightItem(indexWeight));
            }
        }
        return builder.build();
    }

    @Override
    public DomesticIndexWeightByConCodeAndDateRangeResponse getDomesticIndexWeightByConCodeAndDateRange(
            DomesticIndexWeightByConCodeAndDateRangeRequest request) {
        List<IndexWeight> indexWeights;
        try {
            indexWeights = indexQueryService.getIndexWeightsByConCodeAndDateRange(
                    request.getConCode(), request.getStartDate(), request.getEndDate());
        } catch (Exception e) {
            log.error("Error occurred while getting index weight data for conCode: {}, dateRange: {}-{}",
                    request.getConCode(), request.getStartDate(), request.getEndDate(), e);
            throw new RuntimeException("Failed to get index weight data for conCode: " + request.getConCode(), e);
        }
        if (indexWeights == null || indexWeights.isEmpty()) {
            log.warn("Index weight data not found for conCode: {}, dateRange: {}-{}",
                    request.getConCode(), request.getStartDate(), request.getEndDate());
            return DomesticIndexWeightByConCodeAndDateRangeResponse.newBuilder().build();
        }
        DomesticIndexWeightByConCodeAndDateRangeResponse.Builder builder =
                DomesticIndexWeightByConCodeAndDateRangeResponse.newBuilder();
        for (IndexWeight indexWeight : indexWeights) {
            if (indexWeight != null) {
                builder.addItems(toWeightItem(indexWeight));
            }
        }
        return builder.build();
    }

    private DomesticIndexDailyItem toDailyItem(IndexDaily indexDaily,
                                               boolean wantPeTtm,
                                               boolean wantPb,
                                               Map<Long, IndexDailyBasic> basicByTradeDate) {
        List<String> missingFields = new ArrayList<>();
        DomesticIndexDailyItem.Builder builder = DomesticIndexDailyItem.newBuilder()
                .setTsCode(stringValue(indexDaily.getTsCode()));
        setLongIfPresent(builder::setTradeDate, indexDaily.getTradeDate(), "trade_date", missingFields);
        // close / pre_close / change / pct_chg 在旧 proto 里不是 optional，但数据库列可空：
        // 值与旧实现一致地先判空，缺值记入 missingFields，字段保持 proto 默认值 0
        setDoubleIfPresent(builder::setClose, indexDaily.getClose(), "close", missingFields);
        setDoubleIfPresent(builder::setOpen, indexDaily.getOpen(), "open", missingFields);
        setDoubleIfPresent(builder::setHigh, indexDaily.getHigh(), "high", missingFields);
        setDoubleIfPresent(builder::setLow, indexDaily.getLow(), "low", missingFields);
        setDoubleIfPresent(builder::setPreClose, indexDaily.getPreClose(), "pre_close", missingFields);
        setDoubleIfPresent(builder::setChange, indexDaily.getChange(), "change", missingFields);
        setDoubleIfPresent(builder::setPctChg, indexDaily.getPctChg(), "pct_chg", missingFields);
        setDoubleIfPresent(builder::setVol, indexDaily.getVol(), "vol", missingFields);
        setDoubleIfPresent(builder::setAmount, indexDaily.getAmount(), "amount", missingFields);

        IndexDailyBasic basic = indexDaily.getTradeDate() == null
                ? null : basicByTradeDate.get(indexDaily.getTradeDate());
        if (wantPeTtm) {
            if (basic != null && basic.getPeTtm() != null) {
                builder.setPeTtm(basic.getPeTtm());
            } else {
                missingFields.add("pe_ttm");
            }
        }
        if (wantPb) {
            if (basic != null && basic.getPb() != null) {
                builder.setPb(basic.getPb());
            } else {
                missingFields.add("pb");
            }
        }
        builder.addAllMissingFields(missingFields);
        return builder.build();
    }

    private DomesticIndexWeightItem toWeightItem(IndexWeight indexWeight) {
        DomesticIndexWeightItem.Builder builder = DomesticIndexWeightItem.newBuilder()
                .setIndexCode(stringValue(indexWeight.getIndexCode()))
                .setConCode(stringValue(indexWeight.getConCode()));
        // 旧 proto 的 trade_date / weight 不是 optional，数据库列可空：缺值保持默认 0
        if (indexWeight.getTradeDate() != null) {
            builder.setTradeDate(indexWeight.getTradeDate());
        }
        if (indexWeight.getWeight() != null) {
            builder.setWeight(indexWeight.getWeight());
        }
        return builder.build();
    }

    private static void setDoubleIfPresent(Consumer<Double> setter,
                                           Double value,
                                           String field,
                                           List<String> missingFields) {
        if (value == null) {
            missingFields.add(field);
            return;
        }
        setter.accept(value);
    }

    private static void setLongIfPresent(Consumer<Long> setter,
                                         Long value,
                                         String field,
                                         List<String> missingFields) {
        if (value == null) {
            missingFields.add(field);
            return;
        }
        setter.accept(value);
    }

    private static int resolveHasDaily(IndexInfo indexInfo) {
        Integer hasDaily = indexInfo.getHasDaily();
        if (hasDaily == null) {
            return 0;
        }
        return hasDaily > 0 ? 1 : 0;
    }

    private static String stringValue(String value) {
        return Objects.toString(value, "");
    }
}

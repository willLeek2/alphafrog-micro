package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDaysCountRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDaysCountResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.DubboOnExchangeIndexCalendarServiceTriple;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTradeDateRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTradeDateResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByConCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByConCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockSwIndustryInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockSwIndustryInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockSwIndustryInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMemberItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersResponse;
import world.willfrog.alphafrogmicro.asset.onexchange.query.IndexQueryService;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDailyBasic;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexWeight;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.SwIndustryMember;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 新契约 OnExchangeIndexCalendarService 的 Dubbo 实现：只做 proto 与领域对象的映射。
 *
 * 数据库可空的数值 / 时间戳字段用 proto 的 optional 语义表达：有值才 set；
 * 非 optional 的字符串字段（tsCode / name / fullname / market 等）数据库可能为 null，
 * 统一转为空串，避免 setter 拆箱或 null 赋值抛异常。
 */
@Slf4j
@DubboService
public class OnExchangeIndexCalendarServiceImpl
        extends DubboOnExchangeIndexCalendarServiceTriple.OnExchangeIndexCalendarServiceImplBase {

    private final IndexQueryService indexQueryService;

    public OnExchangeIndexCalendarServiceImpl(IndexQueryService indexQueryService) {
        this.indexQueryService = indexQueryService;
    }

    @Override
    public IndexInfoResponse getIndexInfo(IndexInfoRequest request) {
        IndexInfo indexInfo = indexQueryService.findIndexInfoByTsCode(request.getTsCode());
        if (indexInfo == null) {
            return IndexInfoResponse.newBuilder().build();
        }
        return IndexInfoResponse.newBuilder()
                .setItem(toIndexInfoItem(indexInfo))
                .build();
    }

    @Override
    public IndexSearchResponse searchIndices(IndexSearchRequest request) {
        String query = request.getQuery();
        if (query == null || query.isBlank()) {
            return IndexSearchResponse.newBuilder().build();
        }
        IndexSearchResponse.Builder builder = IndexSearchResponse.newBuilder();
        for (IndexInfo indexInfo : indexQueryService.searchIndices(query, 200)) {
            if (indexInfo == null) {
                continue;
            }
            builder.addItems(IndexSearchItem.newBuilder()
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
    public IndexDailyByTsCodeAndDateRangeResponse getIndexDailyByTsCodeAndDateRange(
            IndexDailyByTsCodeAndDateRangeRequest request) {
        OffsetDateTime cutoff = AvailabilityCutoff.resolve(
                request.getDecisionTime(), request.getAvailableBefore());
        List<IndexDaily> indexDailies;
        try {
            indexDailies = indexQueryService.getIndexDailyByTsCodeAndDateRange(
                    request.getTsCode(), request.getStartDate(), request.getEndDate());
        } catch (RuntimeException e) {
            log.error("Error occurred while getting index daily data for tsCode: {}, dateRange: {}-{}",
                    request.getTsCode(), request.getStartDate(), request.getEndDate(), e);
            return IndexDailyByTsCodeAndDateRangeResponse.newBuilder().build();
        }
        if (indexDailies == null || indexDailies.isEmpty()) {
            return IndexDailyByTsCodeAndDateRangeResponse.newBuilder().build();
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
                // 估值列是附加信息，取不到时继续返回基础行情（与旧实现一致）
                log.warn("Index daily basic fetch failed for tsCode: {}, continuing without valuation columns: {}",
                        request.getTsCode(), e.getMessage());
            }
        }

        IndexDailyByTsCodeAndDateRangeResponse.Builder builder =
                IndexDailyByTsCodeAndDateRangeResponse.newBuilder();
        for (IndexDaily indexDaily : indexDailies) {
            if (indexDaily != null
                    && AvailabilityCutoff.visible(cutoff, AvailabilityCutoff.fromShanghai(indexDaily.getWrittenAt()))) {
                builder.addItems(toIndexDailyItem(indexDaily, wantPeTtm, wantPb, basicByTradeDate));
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
    public IndexDailyByTradeDateResponse getIndexDailyByTradeDate(IndexDailyByTradeDateRequest request) {
        IndexDailyByTradeDateResponse.Builder builder = IndexDailyByTradeDateResponse.newBuilder();
        List<IndexDaily> indexDailies = indexQueryService.getIndexDailyByTradeDate(request.getTradeDate());
        if (indexDailies == null) {
            return builder.build();
        }
        int from = Math.max(0, request.getOffset());
        for (int i = from; i < indexDailies.size(); i++) {
            if (request.getLimit() > 0 && i >= from + request.getLimit()) {
                break;
            }
            IndexDaily indexDaily = indexDailies.get(i);
            if (indexDaily != null) {
                builder.addItems(toIndexDailyItem(indexDaily, false, false, Map.of()));
            }
        }
        return builder.build();
    }

    @Override
    public IndexWeightByTsCodeAndDateRangeResponse getIndexWeightByTsCodeAndDateRange(
            IndexWeightByTsCodeAndDateRangeRequest request) {
        IndexWeightByTsCodeAndDateRangeResponse.Builder builder =
                IndexWeightByTsCodeAndDateRangeResponse.newBuilder();
        List<IndexWeight> indexWeights = indexQueryService.getIndexWeightsByTsCodeAndDateRange(
                request.getTsCode(), request.getStartDate(), request.getEndDate());
        if (indexWeights == null) {
            return builder.build();
        }
        for (IndexWeight indexWeight : indexWeights) {
            if (indexWeight != null) {
                builder.addItems(toIndexWeightItem(indexWeight));
            }
        }
        return builder.build();
    }

    @Override
    public IndexWeightByConCodeAndDateRangeResponse getIndexWeightByConCodeAndDateRange(
            IndexWeightByConCodeAndDateRangeRequest request) {
        IndexWeightByConCodeAndDateRangeResponse.Builder builder =
                IndexWeightByConCodeAndDateRangeResponse.newBuilder();
        List<IndexWeight> indexWeights = indexQueryService.getIndexWeightsByConCodeAndDateRange(
                request.getConCode(), request.getStartDate(), request.getEndDate());
        if (indexWeights == null) {
            return builder.build();
        }
        for (IndexWeight indexWeight : indexWeights) {
            if (indexWeight != null) {
                builder.addItems(toIndexWeightItem(indexWeight));
            }
        }
        return builder.build();
    }

    @Override
    public CalendarTradingDayStatusResponse isTradingDay(CalendarTradingDayStatusRequest request) {
        IndexQueryService.TradingDayStatus status =
                indexQueryService.isTradingDay(request.getExchange(), request.getDate());
        return CalendarTradingDayStatusResponse.newBuilder()
                .setExchange(status.getExchange())
                .setDate(status.getDate())
                .setTradingDay(status.isTradingDay())
                .setCalendarRecordFound(status.isCalendarRecordFound())
                .build();
    }

    @Override
    public CalendarTradingDaysCountResponse getTradingDaysCountByDateRange(
            CalendarTradingDaysCountRequest request) {
        AvailabilityCutoff.resolve(request.getDecisionTime(), request.getAvailableBefore());
        IndexQueryService.TradingDaysCount count = indexQueryService.getTradingDaysCountByDateRange(
                request.getExchange(), request.getStartDate(), request.getEndDate());
        return CalendarTradingDaysCountResponse.newBuilder()
                .setExchange(count.getExchange())
                .setStartDate(count.getStartDate())
                .setEndDate(count.getEndDate())
                .setTradingDaysCount(count.getTradingDaysCount())
                .setFirstTradingDate(count.getFirstTradingDate())
                .setLastTradingDate(count.getLastTradingDate())
                .build();
    }

    @Override
    public SwIndustryMembersResponse getSwIndustryMembers(SwIndustryMembersRequest request) {
        SwIndustryMembersResponse.Builder builder = SwIndustryMembersResponse.newBuilder();
        for (SwIndustryMember member : indexQueryService.getSwIndustryMembers(
                request.getTsCode(),
                request.getIndustryCode(),
                request.getLevel(),
                request.getIsNew(),
                request.getOffset(),
                request.getLimit())) {
            if (member != null) {
                builder.addItems(toSwIndustryMemberItem(member, request.getLevel()));
            }
        }
        return builder.build();
    }

    @Override
    public StockSwIndustryInfoResponse getStockSwIndustryInfo(StockSwIndustryInfoRequest request) {
        StockSwIndustryInfoResponse.Builder builder = StockSwIndustryInfoResponse.newBuilder();
        for (IndexQueryService.StockSwIndustryInfo info : indexQueryService.getStockSwIndustryInfo(
                request.getTsCode(),
                request.getIndustryCode(),
                request.getLevel(),
                request.getOffset(),
                request.getLimit())) {
            if (info == null) {
                continue;
            }
            builder.addItems(StockSwIndustryInfoItem.newBuilder()
                    .setTsCode(stringValue(info.getTsCode()))
                    .setIndexCode(stringValue(info.getIndexCode()))
                    .setIndustryCode(stringValue(info.getIndustryCode()))
                    .setIndustryName(stringValue(info.getIndustryName()))
                    .setLevel(stringValue(info.getLevel()))
                    .setParentCode(stringValue(info.getParentCode()))
                    .setIsPub(stringValue(info.getIsPub()))
                    .setSrc(stringValue(info.getSrc()))
                    .setExtended(stringValue(info.getExtended()))
                    .build());
        }
        return builder.build();
    }

    private IndexInfoItem toIndexInfoItem(IndexInfo indexInfo) {
        IndexInfoItem.Builder builder = IndexInfoItem.newBuilder()
                .setTsCode(stringValue(indexInfo.getTsCode()))
                .setName(stringValue(indexInfo.getName()))
                // fullname 在 alphafrog_index_info 里可空，proto 字段非 optional，null 必须转空串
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
        return builder.build();
    }

    private IndexDailyItem toIndexDailyItem(IndexDaily indexDaily,
                                            boolean wantPeTtm,
                                            boolean wantPb,
                                            Map<Long, IndexDailyBasic> basicByTradeDate) {
        List<String> missingFields = new ArrayList<>();
        IndexDailyItem.Builder builder = IndexDailyItem.newBuilder()
                .setTsCode(stringValue(indexDaily.getTsCode()));
        if (indexDaily.getTradeDate() == null) {
            missingFields.add("trade_date");
        } else {
            builder.setTradeDate(indexDaily.getTradeDate());
        }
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
        AvailabilityCutoff.setWrittenAtIfPresent(builder::setWrittenAt, indexDaily.getWrittenAt());
        if (indexDaily.getDataRevision() != null) {
            builder.setDataRevision(indexDaily.getDataRevision());
        }
        return builder.build();
    }

    private IndexWeightItem toIndexWeightItem(IndexWeight indexWeight) {
        IndexWeightItem.Builder builder = IndexWeightItem.newBuilder()
                .setIndexCode(stringValue(indexWeight.getIndexCode()))
                .setConCode(stringValue(indexWeight.getConCode()));
        if (indexWeight.getTradeDate() != null) {
            builder.setTradeDate(indexWeight.getTradeDate());
        }
        if (indexWeight.getWeight() != null) {
            builder.setWeight(indexWeight.getWeight());
        }
        return builder.build();
    }

    private SwIndustryMemberItem toSwIndustryMemberItem(SwIndustryMember member, String requestedLevel) {
        SwIndustryMemberItem.Builder builder = SwIndustryMemberItem.newBuilder()
                .setTsCode(stringValue(member.getTsCode()))
                .setName(stringValue(member.getName()))
                .setL1Code(stringValue(member.getL1Code()))
                .setL1Name(stringValue(member.getL1Name()))
                .setL2Code(stringValue(member.getL2Code()))
                .setL2Name(stringValue(member.getL2Name()))
                .setL3Code(stringValue(member.getL3Code()))
                .setL3Name(stringValue(member.getL3Name()))
                .setLevel(resolveMemberLevel(member, requestedLevel))
                .setIsNew(stringValue(member.getIsNew()))
                .setExtended(stringValue(member.getExtended()));
        if (member.getInDate() != null) {
            builder.setInDate(member.getInDate());
        }
        if (member.getOutDate() != null) {
            builder.setOutDate(member.getOutDate());
        }
        return builder.build();
    }

    /** 请求指定层级时回填该层级；未指定时取该行最细一级的非空行业 */
    private static String resolveMemberLevel(SwIndustryMember member, String requestedLevel) {
        if (requestedLevel != null && !requestedLevel.isBlank()) {
            String normalized = requestedLevel.trim().toUpperCase(Locale.ROOT);
            if ("L1".equals(normalized) || "L2".equals(normalized) || "L3".equals(normalized)) {
                return normalized;
            }
        }
        if (member.getL3Code() != null && !member.getL3Code().isBlank()) {
            return "L3";
        }
        if (member.getL2Code() != null && !member.getL2Code().isBlank()) {
            return "L2";
        }
        if (member.getL1Code() != null && !member.getL1Code().isBlank()) {
            return "L1";
        }
        return "";
    }

    private static int resolveHasDaily(IndexInfo indexInfo) {
        Integer hasDaily = indexInfo.getHasDaily();
        if (hasDaily == null) {
            return 0;
        }
        return hasDaily > 0 ? 1 : 0;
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

    private static String stringValue(String value) {
        return Objects.toString(value, "");
    }
}

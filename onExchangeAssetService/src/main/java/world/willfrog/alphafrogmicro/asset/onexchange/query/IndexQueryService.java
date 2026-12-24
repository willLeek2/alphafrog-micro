package world.willfrog.alphafrogmicro.asset.onexchange.query;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDailyBasic;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexWeight;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.SwIndustryMember;

import java.util.List;

/**
 * 指数查询的领域服务接口：只返回数据库实体或本文件定义的 POJO，不出现任何 proto 类型。
 *
 * 新的 OnExchangeIndexCalendarService 与旧的 DomesticIndexService 兼容实现都调用这里，
 * 业务逻辑只写一份。
 *
 * 目前只列出其他实现要用的最小方法集；实现类可以继续扩展，
 * 但不要修改或删除已有方法签名。
 */
public interface IndexQueryService {

    /** 按指数代码精确查询；没有命中返回 null */
    IndexInfo findIndexInfoByTsCode(String tsCode);

    /**
     * 指数检索：MeiliSearch 优先，引擎调用异常时回退数据库按关键词模糊查询。
     * 引擎正常返回零条时也以引擎结果为准，不再查库（与旧 searchDomesticIndex 语义一致）。
     * 默认只返回有行情数据的指数。
     */
    List<IndexInfo> searchIndices(String keyword, int limit);

    /**
     * 指数检索。{@code includeNoQuoteIndices} 为 false 时只返回有行情数据的指数；
     * 为 true 时把没有行情的指数也包含进来。全文检索与数据库回退使用同一筛选条件。
     */
    List<IndexInfo> searchIndices(String keyword, int limit, boolean includeNoQuoteIndices);

    /** 按代码与日期范围查询指数日线；数据库里可空行情列在实体里保持 null */
    List<IndexDaily> getIndexDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /** 按代码与日期范围查询指数每日指标（估值列）；调用方只在请求指定 pe_ttm / pb 时使用 */
    List<IndexDailyBasic> getIndexDailyBasicsByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /**
     * 评估指数日线在给定区间内的完整度：以 SSE 交易日历为准统计应有交易日、实有交易日与缺失日期。
     * 与旧 IndexDataCompletenessService 的统计口径一致，但不带 Redis 状态缓存，
     * 因此不会进入「上游缺口」冷却，upstreamGap 恒为 false。
     */
    IndexCompleteness getIndexCompleteness(String tsCode, long startDate, long endDate);

    /** 按单一交易日查询全部指数日线（不做分页，分页由契约层处理） */
    List<IndexDaily> getIndexDailyByTradeDate(long tradeDate);

    /** 按指数代码与日期范围查询成分股（权重） */
    List<IndexWeight> getIndexWeightsByTsCodeAndDateRange(String tsCode, long startDate, long endDate);

    /** 按成分股代码与日期范围反查其所属指数 */
    List<IndexWeight> getIndexWeightsByConCodeAndDateRange(String conCode, long startDate, long endDate);

    /**
     * 查询指定日期是否为交易日。
     * exchange 为交易所标识（SSE / NYSE / NASDAQ 等），空值按旧实现回落 SSE；
     * 不同交易所的日历记录在 alphafrog_trade_calendar 里按 exchange 列区分。
     */
    TradingDayStatus isTradingDay(String exchange, long date);

    /** 按交易所与日期范围统计交易日数量以及首末交易日 */
    TradingDaysCount getTradingDaysCountByDateRange(String exchange, long startDate, long endDate);

    /**
     * 查询申万行业成分股。
     *
     * tsCode 非空时先按股票代码取行；industryCode 非空时按 level 选择对应的行业代码列；
     * isNew 非空时按 'Y' / 'N' 过滤；offset / limit 控制分页，limit <= 0 表示不限制条数。
     */
    List<SwIndustryMember> getSwIndustryMembers(String tsCode,
                                                String industryCode,
                                                String level,
                                                String isNew,
                                                int offset,
                                                int limit);

    /**
     * 按股票代码反查申万行业分类：股票所属的 L1/L2/L3 行业记录，
     * 行业代码、上级代码、是否发布、数据来源等字段取自 alphafrog_index_sw_classify。
     */
    List<StockSwIndustryInfo> getStockSwIndustryInfo(String tsCode,
                                                     String industryCode,
                                                     String level,
                                                     int offset,
                                                     int limit);

    /** 单日交易日状态（对应 proto 的 CalendarTradingDayStatusResponse） */
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    class TradingDayStatus {
        private String exchange;
        private long date;
        private boolean calendarRecordFound;
        private boolean tradingDay;
    }

    /** 交易日区间统计（对应 proto 的 CalendarTradingDaysCountResponse） */
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    class TradingDaysCount {
        private String exchange;
        private long startDate;
        private long endDate;
        private int tradingDaysCount;
        private long firstTradingDate;
        private long lastTradingDate;
    }

    /** 指数日线完整度（对应 proto 响应里的 complete / expected / actual / missing / upstreamGap 字段） */
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    class IndexCompleteness {
        private boolean complete;
        private int expectedTradingDays;
        private int actualTradingDays;
        private int missingCount;
        private List<Long> missingDates;
        private boolean upstreamGap;
    }

    /** 股票申万行业归属（对应 proto 的 StockSwIndustryInfoItem） */
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    class StockSwIndustryInfo {
        private String tsCode;
        private String indexCode;
        private String industryCode;
        private String industryName;
        private String level;
        private String parentCode;
        private String isPub;
        private String src;
        private String extended;
    }
}

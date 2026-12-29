package world.willfrog.alphafrogmicro.domestic.fetch;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 每个上海交易日 21:30 拉取当日分红、涨跌停价、曾用名，并回填近 30 个开市日里涨跌停价为空白的日期。
 */
@Component
@Slf4j
public class CorporateActionCloseAuctionJob {

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.BASIC_ISO_DATE;
    private static final int BLANK_DAY_LOOKBACK = 30;
    private static final int DIVIDEND_LOOKBACK_OPEN_DAYS = 8;
    private static final String LISTED_CODE_SQL =
            "SELECT ts_code FROM alphafrog_stock_info "
                    + "WHERE ts_code NOT LIKE '%.BJ' AND ts_code NOT LIKE '%.BSE' "
                    + "AND (delist_date IS NULL OR delist_date = 0 OR delist_date > ?) "
                    + "UNION "
                    + "SELECT ts_code FROM alphafrog_domestic_etf "
                    + "WHERE ts_code NOT LIKE '%.BJ' AND ts_code NOT LIKE '%.BSE' "
                    + "AND (list_status IS NULL OR list_status = 'L') "
                    + "AND (list_date IS NULL OR list_date = 0 OR list_date <= ?)";

    private final DomesticStockFetchServiceImpl fetchService;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    @Autowired
    public CorporateActionCloseAuctionJob(DomesticStockFetchServiceImpl fetchService,
                                          JdbcTemplate jdbcTemplate) {
        this(fetchService, jdbcTemplate, Clock.system(SHANGHAI));
    }

    CorporateActionCloseAuctionJob(DomesticStockFetchServiceImpl fetchService,
                                   JdbcTemplate jdbcTemplate,
                                   Clock clock) {
        this.fetchService = fetchService;
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    @Scheduled(cron = "0 30 21 * * MON-FRI", zone = "Asia/Shanghai")
    public void runCloseAuction() {
        LocalDate today = LocalDate.now(clock.withZone(SHANGHAI));
        String todayYmd = today.format(YYYYMMDD);
        if (!isSseOpenDay(todayYmd)) {
            log.info("关盘调度跳过：{} 不是上交所开市日", todayYmd);
            return;
        }
        int dividend = fetchDividendAnnDates(todayYmd);
        int limits = ingestStkLimitForDay(todayYmd);
        String windowStart = today.minusDays(3).format(YYYYMMDD);
        int names = 0;
        if (shouldSkipLeaf("stock_namechange", jsonParams("start_date", windowStart, "end_date", todayYmd), todayYmd)) {
            log.info("关盘调度跳过曾用名窗口：已有进行中或当日已成功叶子 windowStart={} today={}", windowStart, todayYmd);
        } else {
            names = fetchService.fetchStockNamechangeByDateWindow(
                    windowStart, todayYmd, 0, 5000);
            if (names == DomesticStockFetchServiceImpl.PAGE_TRUNCATED) {
                log.warn("曾用名窗口拉取命中 5000 行上限，本窗结果作废 date={} windowStart={}", todayYmd, windowStart);
                names = 0;
            }
        }
        log.info("关盘日更完成 date={} dividend={} stk_limit={} namechange={}", todayYmd, dividend, limits, names);
        backfillBlankLimitDays(todayYmd);
    }

    int fetchDividendAnnDates(String todayYmd) {
        int total = 0;
        for (String day : listOpenDaysInclusive(todayYmd, DIVIDEND_LOOKBACK_OPEN_DAYS)) {
            if (shouldSkipLeaf("stock_dividend", jsonParams("ann_date", day), todayYmd)) {
                log.info("关盘调度跳过分红公告日叶子：已有进行中或当日已成功 ann_date={}", day);
                continue;
            }
            int stored = fetchService.fetchStockDividendByAnnDate(
                    day, 0, DomesticStockFetchServiceImpl.DIVIDEND_PAGE_LIMIT);
            if (stored == DomesticStockFetchServiceImpl.PAGE_TRUNCATED) {
                log.warn("分红公告日拉取命中 2000 行上限，本页作废 date={}", day);
                continue;
            }
            if (stored > 0) {
                total += stored;
            }
        }
        if (shouldSkipLeaf("stock_dividend", jsonParams("imp_ann_date", todayYmd), todayYmd)) {
            log.info("关盘调度跳过实施公告日叶子：已有进行中或当日已成功 imp_ann_date={}", todayYmd);
            return total;
        }
        int implemented = fetchService.fetchStockDividendByImpAnnDate(
                todayYmd, 0, DomesticStockFetchServiceImpl.DIVIDEND_PAGE_LIMIT);
        if (implemented == DomesticStockFetchServiceImpl.PAGE_TRUNCATED) {
            log.warn("分红实施公告日拉取命中 2000 行上限，本页作废 date={}", todayYmd);
            return total;
        }
        return implemented > 0 ? total + implemented : total;
    }

    int ingestStkLimitForDay(String dayYmd) {
        if (shouldSkipLeaf("stk_limit", jsonParams("trade_date", dayYmd), dayYmd)) {
            log.info("关盘调度跳过涨跌停叶子：已有进行中或当日已成功 trade_date={}", dayYmd);
            return 0;
        }
        int stored = fetchService.fetchStkLimitByTradeDate(
                dayYmd, 0, DomesticStockFetchServiceImpl.STK_LIMIT_PAGE_LIMIT);
        if (stored == DomesticStockFetchServiceImpl.PAGE_TRUNCATED) {
            log.warn("涨跌停价按日拉取命中 5800 行上限，作废该日改逐只补拉 date={}", dayYmd);
            return fetchStkLimitByListedCodes(dayYmd);
        }
        if (stored < 0) {
            return stored;
        }
        if (rowCountOffByMoreThanOnePercent(dayYmd, stored)) {
            log.warn("涨跌停价按日行数与在市股票数相差超过 1%，改逐只补拉 date={} stored={}", dayYmd, stored);
            return fetchStkLimitByListedCodes(dayYmd);
        }
        return stored;
    }

    int fetchStkLimitByListedCodes(String dayYmd) {
        int total = 0;
        for (String tsCode : listListedTsCodes(dayYmd)) {
            int stored = fetchService.fetchStkLimitByTsCode(tsCode, dayYmd, dayYmd, 0,
                    DomesticStockFetchServiceImpl.STK_LIMIT_PAGE_LIMIT);
            if (stored > 0) {
                total += stored;
            }
        }
        return total;
    }

    void backfillBlankLimitDays(String todayYmd) {
        List<String> blankDays = listBlankStkLimitOpenDays(todayYmd);
        for (String day : blankDays) {
            int stored = ingestStkLimitForDay(day);
            log.info("空白日回填 stk_limit date={} stored={}", day, stored);
        }
    }

    boolean isSseOpenDay(String yyyymmdd) {
        Long timestamp = DateConvertUtils.convertDateStrToLong(yyyymmdd, "yyyyMMdd");
        if (timestamp == null || timestamp < 0) {
            return false;
        }
        Integer open = jdbcTemplate.query(
                "SELECT is_open FROM alphafrog_trade_calendar WHERE exchange = 'SSE' AND cal_date_timestamp = ? LIMIT 1",
                rs -> rs.next() ? rs.getInt(1) : null,
                timestamp);
        return open != null && open == 1;
    }

    boolean shouldSkipLeaf(String taskName, String paramsJson, String todayYmd) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM alphafrog_admin_fetch_task "
                            + "WHERE task_name = ? AND input_params @> ?::jsonb "
                            + "AND (status IN ('PENDING','RUNNING','CANCELLING') "
                            + "OR (status = 'SUCCESS' AND ((COALESCE(finished_at, updated_at) "
                            + "AT TIME ZONE 'Asia/Shanghai')::date = to_date(?, 'YYYYMMDD'))))",
                    Integer.class, taskName, paramsJson, todayYmd);
            return count != null && count > 0;
        } catch (Exception ignored) {
            return true;
        }
    }

    static String jsonParams(String... keysAndValues) {
        if (keysAndValues.length % 2 != 0) {
            throw new IllegalArgumentException("jsonParams 需要成对的键值");
        }
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i < keysAndValues.length; i += 2) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(keysAndValues[i]).append("\":\"")
                    .append(keysAndValues[i + 1]).append('"');
        }
        return json.append('}').toString();
    }

    boolean rowCountOffByMoreThanOnePercent(String dayYmd, int stored) {
        List<String> listed = listListedTsCodes(dayYmd);
        if (listed.isEmpty()) {
            return false;
        }
        return Math.abs(stored - listed.size()) > listed.size() / 100.0;
    }

    List<String> listListedTsCodes(String dayYmd) {
        Long endMs = DateConvertUtils.convertDateStrToLong(dayYmd, "yyyyMMdd");
        if (endMs == null) {
            return List.of();
        }
        long dayEnd = endMs + 24L * 60 * 60 * 1000 - 1;
        return jdbcTemplate.query(LISTED_CODE_SQL, (rs, rowNum) -> rs.getString(1), dayEnd, endMs);
    }

    List<String> listOpenDaysInclusive(String todayYmd, int count) {
        List<String> days = new ArrayList<>();
        if (isSseOpenDay(todayYmd)) {
            days.add(todayYmd);
        }
        if (days.size() >= count) {
            return days;
        }
        days.addAll(listRecentOpenDaysBefore(todayYmd, count - days.size()));
        return days;
    }

    List<String> listBlankStkLimitOpenDays(String todayYmd) {
        List<String> recentOpenDays = listRecentOpenDaysBefore(todayYmd, BLANK_DAY_LOOKBACK);
        List<String> blank = new ArrayList<>();
        for (String day : recentOpenDays) {
            Long compact = CorporateActionStore.parseCompactDate(day);
            Integer rows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM alphafrog_stk_limit WHERE trade_date = ?",
                    Integer.class, compact);
            if (rows == null || rows == 0) {
                blank.add(day);
            }
        }
        return blank;
    }

    List<String> listRecentOpenDaysBefore(String todayYmd, int limit) {
        Long todayTs = DateConvertUtils.convertDateStrToLong(todayYmd, "yyyyMMdd");
        return jdbcTemplate.query(
                "SELECT cal_date_timestamp FROM alphafrog_trade_calendar "
                        + "WHERE exchange = 'SSE' AND is_open = 1 AND cal_date_timestamp < ? "
                        + "ORDER BY cal_date_timestamp DESC LIMIT ?",
                (rs, rowNum) -> DateConvertUtils.convertTimestampToString(rs.getLong(1), "yyyyMMdd"),
                todayTs, limit);
    }
}

package world.willfrog.alphafrogmicro.domestic.fetch;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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

    private final DomesticStockFetchServiceImpl fetchService;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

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
        if (hasInProgressLeaves()) {
            log.info("关盘调度跳过：分红/涨跌停/曾用名叶子任务仍在执行");
            return;
        }
        int dividend = fetchService.fetchStockDividendByImpAnnDate(todayYmd, 0, DomesticStockFetchServiceImpl.DIVIDEND_PAGE_LIMIT);
        int limits = fetchService.fetchStkLimitByTradeDate(todayYmd, 0, DomesticStockFetchServiceImpl.STK_LIMIT_PAGE_LIMIT);
        String windowStart = today.minusDays(3).format(YYYYMMDD);
        int names = fetchService.fetchStockNamechangeByDateWindow(windowStart, todayYmd, 0, 5000);
        log.info("关盘日更完成 date={} dividend={} stk_limit={} namechange={}", todayYmd, dividend, limits, names);
        backfillBlankLimitDays(todayYmd);
    }

    void backfillBlankLimitDays(String todayYmd) {
        List<String> blankDays = listBlankStkLimitOpenDays(todayYmd);
        for (String day : blankDays) {
            int stored = fetchService.fetchStkLimitByTradeDate(day, 0, DomesticStockFetchServiceImpl.STK_LIMIT_PAGE_LIMIT);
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

    boolean hasInProgressLeaves() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM alphafrog_admin_fetch_task "
                            + "WHERE task_name IN ('stock_dividend','stk_limit','stock_namechange') "
                            + "AND status IN ('PENDING','RUNNING','DISPATCHED','LEASED')",
                    Integer.class);
            return count != null && count > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    List<String> listBlankStkLimitOpenDays(String todayYmd) {
        Long todayTs = DateConvertUtils.convertDateStrToLong(todayYmd, "yyyyMMdd");
        List<String> recentOpenDays = jdbcTemplate.query(
                "SELECT cal_date_timestamp FROM alphafrog_trade_calendar "
                        + "WHERE exchange = 'SSE' AND is_open = 1 AND cal_date_timestamp < ? "
                        + "ORDER BY cal_date_timestamp DESC LIMIT ?",
                (rs, rowNum) -> DateConvertUtils.convertTimestampToString(rs.getLong(1), "yyyyMMdd"),
                todayTs, BLANK_DAY_LOOKBACK);
        List<String> blank = new java.util.ArrayList<>();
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
}

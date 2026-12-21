package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchLimitGuard;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchTaskContext;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchUpstreamError;
import world.willfrog.alphafrogmicro.domestic.fetch.LimitExceededException;
import world.willfrog.alphafrogmicro.domestic.fetch.TaskCancelledException;
import world.willfrog.alphafrogmicro.domestic.fetch.UpstreamRequestFailedException;
import world.willfrog.alphafrogmicro.domestic.fetch.config.FetchJobsConfig;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.calendar.TradeCalendarDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.crypto.CryptoDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.fx.FxDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsCorporateActionDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.rag.UsMarketNewsDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.calendar.TradeCalendar;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.crypto.CryptoDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.fx.FxDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsCorporateAction;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.rag.UsMarketNews;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 美东 20:15 窗口一：代码表、交易日历、美股日线。
 * 美东 01:15 窗口二：共同基金净值、外汇、加密、新闻，公司行为在探测通过时拉取。
 */
@Component
@Slf4j
public class TiingoUsMarketFetchJob {

    public static final String JOB_WINDOW1 = "tiingoUsWindow1";
    public static final String JOB_WINDOW2 = "tiingoUsWindow2";
    public static final int NEWS_PAGE_LIMIT = 1000;
    public static final int NEWS_MAX_PAGES = 15;
    public static final String SPY_TICKER = "SPY";
    public static final String SPY_TS_CODE = "SPY.US";
    private static final Instant NEWS_PUBLISHED_FLOOR =
            TiingoBackfillPlanner.DEFAULT_HISTORY_START.atStartOfDay(ZoneOffset.UTC).toInstant();

    private final TiingoSettings settings;
    private final TiingoClient client;
    private final TiingoRetryPolicy retryPolicy;
    private final TiingoCursorStore cursorStore;
    private final TiingoAvailabilityProbe probe;
    private final TiingoRateLimiter rateLimiter;
    private final FetchJobsConfig fetchJobsConfig;
    private final UsStockInfoDao usStockInfoDao;
    private final UsStockDailyDao usStockDailyDao;
    private final UsFundInfoDao usFundInfoDao;
    private final UsFundNavDao usFundNavDao;
    private final TradeCalendarDao tradeCalendarDao;
    private final FxDailyDao fxDailyDao;
    private final CryptoDailyDao cryptoDailyDao;
    private final UsCorporateActionDao usCorporateActionDao;
    private final UsMarketNewsDao usMarketNewsDao;
    private final TiingoIndexSyncClient indexSyncClient;
    private final Clock clock;
    private final Object runLock = new Object();

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired
    public TiingoUsMarketFetchJob(TiingoSettings settings,
                                  TiingoClient client,
                                  TiingoRetryPolicy retryPolicy,
                                  TiingoCursorStore cursorStore,
                                  TiingoAvailabilityProbe probe,
                                  TiingoRateLimiter rateLimiter,
                                  FetchJobsConfig fetchJobsConfig,
                                  UsStockInfoDao usStockInfoDao,
                                  UsStockDailyDao usStockDailyDao,
                                  UsFundInfoDao usFundInfoDao,
                                  UsFundNavDao usFundNavDao,
                                  TradeCalendarDao tradeCalendarDao,
                                  FxDailyDao fxDailyDao,
                                  CryptoDailyDao cryptoDailyDao,
                                  UsCorporateActionDao usCorporateActionDao,
                                  UsMarketNewsDao usMarketNewsDao,
                                  TiingoIndexSyncClient indexSyncClient) {
        this(settings, client, retryPolicy, cursorStore, probe, rateLimiter, fetchJobsConfig,
                usStockInfoDao, usStockDailyDao, usFundInfoDao, usFundNavDao, tradeCalendarDao,
                fxDailyDao, cryptoDailyDao, usCorporateActionDao, usMarketNewsDao, indexSyncClient,
                Clock.system(MarketDateMillis.NEW_YORK));
    }

    public TiingoUsMarketFetchJob(TiingoSettings settings,
                                  TiingoClient client,
                                  TiingoRetryPolicy retryPolicy,
                                  TiingoCursorStore cursorStore,
                                  TiingoAvailabilityProbe probe,
                                  TiingoRateLimiter rateLimiter,
                                  FetchJobsConfig fetchJobsConfig,
                                  UsStockInfoDao usStockInfoDao,
                                  UsStockDailyDao usStockDailyDao,
                                  UsFundInfoDao usFundInfoDao,
                                  UsFundNavDao usFundNavDao,
                                  TradeCalendarDao tradeCalendarDao,
                                  FxDailyDao fxDailyDao,
                                  CryptoDailyDao cryptoDailyDao,
                                  UsCorporateActionDao usCorporateActionDao,
                                  UsMarketNewsDao usMarketNewsDao,
                                  TiingoIndexSyncClient indexSyncClient,
                                  Clock clock) {
        this.settings = settings;
        this.client = client;
        this.retryPolicy = retryPolicy;
        this.cursorStore = cursorStore;
        this.probe = probe;
        this.rateLimiter = rateLimiter;
        this.fetchJobsConfig = fetchJobsConfig;
        this.usStockInfoDao = usStockInfoDao;
        this.usStockDailyDao = usStockDailyDao;
        this.usFundInfoDao = usFundInfoDao;
        this.usFundNavDao = usFundNavDao;
        this.tradeCalendarDao = tradeCalendarDao;
        this.fxDailyDao = fxDailyDao;
        this.cryptoDailyDao = cryptoDailyDao;
        this.usCorporateActionDao = usCorporateActionDao;
        this.usMarketNewsDao = usMarketNewsDao;
        this.indexSyncClient = indexSyncClient;
        this.clock = clock;
    }

    @Scheduled(cron = "0 15 20 * * *", zone = "America/New_York")
    public void scheduledWindow1() {
        if (!fetchJobsConfig.isJobEnabled(JOB_WINDOW1)) {
            log.info("Tiingo 窗口一定时任务已禁用");
            return;
        }
        FetchLaneScope.run(fetchJobsConfig.getLaneTrafficScopeId(),
                () -> runWindow1(TiingoFetchParams.scheduled()));
    }

    @Scheduled(cron = "0 15 1 * * *", zone = "America/New_York")
    public void scheduledWindow2() {
        if (!fetchJobsConfig.isJobEnabled(JOB_WINDOW2)) {
            log.info("Tiingo 窗口二定时任务已禁用");
            return;
        }
        FetchLaneScope.run(fetchJobsConfig.getLaneTrafficScopeId(),
                () -> runWindow2(TiingoFetchParams.scheduled()));
    }

    public int runWindow1(TiingoFetchParams params) {
        synchronized (runLock) {
            if (!settings.hasToken()) {
                log.warn("TIINGO_TOKEN 为空，跳过 tiingo_us_window1");
                failOnMissingToken();
                return 0;
            }
            Instant deadline = TiingoWindowDeadlines.hardStop(clock, TiingoWindow.WINDOW1);
            retryPolicy.clearDeferred();
            FetchLimitGuard.checkpoint();
            int written = 0;
            try {
                List<TiingoTickerUniverse.TickerRow> parsed = downloadUniverse(deadline);
                List<TiingoTickerUniverse.TickerRow> stocks = new ArrayList<>();
                List<TiingoTickerUniverse.TickerRow> funds = new ArrayList<>();
                for (TiingoTickerUniverse.TickerRow row : parsed) {
                    if (TiingoTickerUniverse.acceptStockOrEtf(row)) {
                        stocks.add(row);
                    } else if (TiingoTickerUniverse.acceptMutualFund(row)) {
                        funds.add(row);
                    }
                }
                written += upsertStockInfo(stocks);
                written += upsertFundInfo(funds);
                written += writeSpyCalendar(deadline, params);
                LocalDate today = nyToday();
                boolean requireActive = params.tsCode() == null || params.tsCode().isBlank();
                for (TiingoTickerUniverse.TickerRow row : stocks) {
                    FetchLimitGuard.checkpoint();
                    if (!params.matches(row.tsCode())) {
                        continue;
                    }
                    if (requireActive && !TiingoTickerUniverse.isActiveOn(row, today)) {
                        continue;
                    }
                    if (!rateLimiter.hasBudget(deadline)) {
                        log.info("Tiingo 额度或硬停到达，停止美股日线回补");
                        break;
                    }
                    written += fetchStockDaily(row, params, deadline);
                }
                written += fillMissingNames(params, deadline);
                failIfUpstreamError("Tiingo 窗口一");
                return written;
            } catch (TaskCancelledException | LimitExceededException e) {
                throw e;
            } catch (TiingoQuotaExhaustedException e) {
                log.info("Tiingo 窗口一因额度或硬停结束: {}", e.getMessage());
                failIfUpstreamError("Tiingo 窗口一");
                return written;
            } catch (RuntimeException e) {
                if (FetchTaskContext.current() != null) {
                    if (e instanceof UpstreamRequestFailedException up) {
                        throw up;
                    }
                    throw new UpstreamRequestFailedException("Tiingo 窗口一执行失败: " + e.getMessage(), e);
                }
                log.warn("Tiingo 窗口一解析或调用异常，已写入部分保留: {}", e.getMessage());
                return written;
            } finally {
                if (written > 0) {
                    indexSyncClient.triggerUsStocksAsync();
                }
            }
        }
    }

    public int runWindow2(TiingoFetchParams params) {
        synchronized (runLock) {
            if (!settings.hasToken()) {
                log.warn("TIINGO_TOKEN 为空，跳过 tiingo_us_window2");
                failOnMissingToken();
                return 0;
            }
            Instant deadline = TiingoWindowDeadlines.hardStop(clock, TiingoWindow.WINDOW2);
            retryPolicy.clearDeferred();
            FetchLimitGuard.checkpoint();
            probe.retryIfDisabled();
            int written = 0;
            int fundWritten = 0;
            try {
                fundWritten += fetchFundNavs(params, deadline);
                written += fundWritten;
                if (probe.isFxEnabled()) {
                    written += fetchFx(params, deadline);
                } else {
                    log.info("外汇接口本轮不可用，跳过 fx");
                }
                written += fetchCrypto(params, deadline);
                written += fetchNews(deadline);
                if (probe.isCorporateActionsEnabled()) {
                    written += fetchCorporateActions(params, deadline);
                } else {
                    log.info("公司行为接口本轮不可用，跳过 corporate-actions");
                }
                failIfUpstreamError("Tiingo 窗口二");
                return written;
            } catch (TaskCancelledException | LimitExceededException e) {
                throw e;
            } catch (TiingoQuotaExhaustedException e) {
                log.info("Tiingo 窗口二因额度或硬停结束: {}", e.getMessage());
                failIfUpstreamError("Tiingo 窗口二");
                return written;
            } catch (RuntimeException e) {
                if (FetchTaskContext.current() != null) {
                    if (e instanceof UpstreamRequestFailedException up) {
                        throw up;
                    }
                    throw new UpstreamRequestFailedException("Tiingo 窗口二执行失败: " + e.getMessage(), e);
                }
                log.warn("Tiingo 窗口二解析或调用异常，已写入部分保留: {}", e.getMessage());
                return written;
            } finally {
                if (fundWritten > 0) {
                    indexSyncClient.triggerUsFundsAsync();
                }
            }
        }
    }

    /** 队列任务里缺少 Tiingo token 属于本地配置错误，必须上报失败而不是静默成功 0 条。 */
    private void failOnMissingToken() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        ctx.recordUpstreamError(new FetchUpstreamError(FetchUpstreamError.Kind.CONFIG_MISSING_TOKEN,
                TiingoClient.DATA_SOURCE, "tiingo", null, "Tiingo token 未配置", null, null,
                "tiingo", System.currentTimeMillis()));
        throw new UpstreamRequestFailedException("Tiingo token 未配置");
    }

    /** 队列任务上下文里，若客户端记录了上游错误（如 401/403），在窗口结束前按失败上报。 */
    private void failIfUpstreamError(String label) {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx != null && ctx.hasUpstreamError()) {
            String message = ctx.getLastUpstreamError().getUpstreamErrorMessage();
            throw new UpstreamRequestFailedException(label + " 收到上游错误: "
                    + (message == null ? ctx.getLastUpstreamError().getKind() : message));
        }
    }

    private List<TiingoTickerUniverse.TickerRow> downloadUniverse(Instant deadline) {
        TiingoHttpResponse response = retryPolicy.execute("supported_tickers", deadline,
                () -> client.getAbsolute(settings.getSupportedTickersUrl(), deadline));
        if (response == null || !response.isOk()) {
            log.warn("下载 supported_tickers.zip 失败 status={}", response == null ? null : response.status());
            return List.of();
        }
        return TiingoTickerUniverse.parseZip(response.body());
    }

    private int upsertStockInfo(List<TiingoTickerUniverse.TickerRow> stocks) {
        int count = 0;
        LocalDate today = nyToday();
        for (TiingoTickerUniverse.TickerRow row : stocks) {
            FetchLimitGuard.checkpoint();
            UsStockInfo info = new UsStockInfo();
            info.setTsCode(row.tsCode());
            info.setTicker(row.ticker());
            info.setPermaTicker(row.permaTicker());
            info.setOpenFigi(row.openFigi());
            info.setName(row.name());
            info.setExchangeCode(row.exchange());
            info.setAssetType(row.assetType());
            info.setPriceCurrency(row.priceCurrency() == null ? "USD" : row.priceCurrency());
            info.setDescription(row.description());
            info.setStartDate(row.startDate());
            info.setEndDate(row.endDate());
            info.setIsActive(TiingoTickerUniverse.isActiveEndDate(row.endDate(), today));
            usStockInfoDao.upsert(info);
            count++;
            FetchLimitGuard.addItems(1);
        }
        return count;
    }

    private int upsertFundInfo(List<TiingoTickerUniverse.TickerRow> funds) {
        int count = 0;
        LocalDate today = nyToday();
        for (TiingoTickerUniverse.TickerRow row : funds) {
            FetchLimitGuard.checkpoint();
            UsFundInfo info = new UsFundInfo();
            info.setTsCode(row.tsCode());
            info.setTicker(row.ticker());
            info.setPermaTicker(row.permaTicker());
            info.setOpenFigi(row.openFigi());
            info.setName(row.name());
            info.setExchangeCode(row.exchange());
            info.setAssetType("Mutual Fund");
            info.setPriceCurrency(row.priceCurrency() == null ? "USD" : row.priceCurrency());
            info.setDescription(row.description());
            info.setStartDate(row.startDate());
            info.setEndDate(row.endDate());
            info.setIsActive(TiingoTickerUniverse.isActiveEndDate(row.endDate(), today));
            usFundInfoDao.upsert(info);
            count++;
            FetchLimitGuard.addItems(1);
        }
        return count;
    }

    private int writeSpyCalendar(Instant deadline, TiingoFetchParams params) {
        LocalDate today = nyToday();
        LocalDate end = params.endDate() != null ? params.endDate() : today;
        LocalDate start = TiingoBackfillPlanner.effectiveHistoryStart(null, params.startDate());
        LocalDate lastCompleted = cursorStore.getSpyCalendarDate().orElse(null);
        int count = 0;
        LocalDate cursor = lastCompleted;
        for (TiingoBackfillPlanner.DateSegment segment :
                TiingoBackfillPlanner.remainingSegments(start, end, lastCompleted)) {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            TiingoHttpResponse response = retryPolicy.execute(SPY_TICKER, deadline,
                    () -> client.getDailyPrices(SPY_TICKER, segment.start(), segment.end(), deadline));
            if (response == null || !response.isOk()) {
                log.warn("拉取 SPY 日历行情失败 status={} range={}..{}",
                        response == null ? null : response.status(), segment.start(), segment.end());
                break;
            }
            Set<java.time.LocalDate> openDates = new java.util.LinkedHashSet<>(
                    TiingoQuoteMappers.tradeDates(response.bodyUtf8()));
            LocalDate coverageEnd = TiingoCalendarFactory.coverageEnd(segment.end(), today, openDates);
            if (coverageEnd == null || coverageEnd.isBefore(segment.start())) {
                log.warn("SPY 日历分段尚未有已确认日期，不写休市、不推进游标 range={}..{}",
                        segment.start(), segment.end());
                break;
            }
            if (!TiingoCalendarFactory.coversThrough(openDates, segment.start(), coverageEnd)) {
                log.warn("SPY 日历分段未覆盖段首/段中/段末，不写休市、不推进游标 range={}..{} coverageEnd={} openDays={}",
                        segment.start(), segment.end(), coverageEnd, openDates.size());
                break;
            }
            LocalDate writeEnd = TiingoCalendarFactory.maxOpenOnOrBefore(openDates, coverageEnd);
            if (writeEnd == null || writeEnd.isBefore(segment.start())) {
                log.warn("SPY 日历分段没有落在覆盖区间内的开市日，不写休市、不推进游标 range={}..{}",
                        segment.start(), coverageEnd);
                break;
            }
            Long previousOpenTs = tradeCalendarDao.getActualPreviousTradingDayTimestamp(
                    "NYSE", MarketDateMillis.toNewYorkEpochMilli(segment.start()));
            List<TradeCalendar> rows = TiingoCalendarFactory.fromSpyOpenDates(
                    openDates, segment.start(), writeEnd, previousOpenTs);
            for (TradeCalendar row : rows) {
                tradeCalendarDao.upsertTradeCalendar(row);
                count++;
            }
            FetchLimitGuard.addItems(rows.size());
            cursorStore.saveSpyCalendar(writeEnd);
            cursor = writeEnd;
            if (writeEnd.isBefore(segment.end())) {
                log.info("SPY 日历分段只写到已确认日期 {}，早于段末 {}，本轮停止以便下次从下一天继续",
                        writeEnd, segment.end());
                break;
            }
        }
        log.info("已写入 NYSE/NASDAQ 交易日历 rows={} spyCursor={}", count, cursor);
        return count;
    }

    private int fetchStockDaily(TiingoTickerUniverse.TickerRow row,
                                TiingoFetchParams params,
                                Instant deadline) {
        String ticker = row.ticker();
        String tsCode = row.tsCode();
        LocalDate today = nyToday();
        LocalDate end = params.endDate() != null ? params.endDate() : today;
        int count = 0;
        LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(row.startDate(), params.startDate());
        LocalDate lastCompleted = cursorStore.getDailyDate(tsCode).orElse(null);
        for (TiingoBackfillPlanner.DateSegment segment :
                TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            int stored = storeStockSegment(ticker, tsCode, segment.start(), segment.end(), deadline, true);
            count += stored;
            FetchLimitGuard.addItems(stored);
            if (retryPolicy.isDeferred(ticker)) {
                break;
            }
        }
        return count;
    }

    private int storeStockSegment(String ticker,
                                  String tsCode,
                                  LocalDate start,
                                  LocalDate end,
                                  Instant deadline,
                                  boolean advanceCursor) {
        TiingoHttpResponse response = retryPolicy.execute(ticker, deadline,
                () -> client.getDailyPrices(ticker, start, end, deadline));
        if (response == null) {
            return 0;
        }
        if (!response.isOk()) {
            log.warn("美股日线 HTTP {} ticker={}，不推进游标", response.status(), ticker);
            if (advanceCursor && response.status() == 404) {
                markPriceCursor(tsCode, start, end, null, nyToday());
            }
            return 0;
        }
        List<UsStockDaily> rows;
        try {
            rows = TiingoQuoteMappers.stockDailies(tsCode, response.bodyUtf8());
        } catch (RuntimeException e) {
            log.warn("美股日线解析失败 ticker={} error={}", ticker, e.getMessage());
            return 0;
        }
        for (UsStockDaily row : rows) {
            runInRowTransaction(() -> usStockDailyDao.upsert(row));
        }
        if (advanceCursor) {
            markPriceCursor(tsCode, start, end, latestTradeDate(rows), nyToday());
        }
        return rows.size();
    }

    private int fillMissingNames(TiingoFetchParams params, Instant deadline) {
        if (params != null && params.tsCode() != null && !params.tsCode().isBlank()) {
            return 0;
        }
        int count = 0;
        int remaining = rateLimiter.remainingDayRequests();
        if (remaining <= 0 || !rateLimiter.hasBudget(deadline)) {
            return 0;
        }
        List<UsStockInfo> missingStocks = usStockInfoDao.listActiveMissingName(remaining);
        for (UsStockInfo info : missingStocks) {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker(info.getTsCode());
            if (retryPolicy.isDeferred("meta:" + ticker)) {
                continue;
            }
            if (cursorStore.getMetaDate(info.getTsCode()).filter(date -> !date.isBefore(nyToday())).isPresent()) {
                continue;
            }
            TiingoHttpResponse response = retryPolicy.execute("meta:" + ticker, deadline,
                    () -> client.getDailyMeta(ticker, deadline));
            if (response == null || !response.isOk()) {
                continue;
            }
            try {
                JSONObject meta = JSON.parseObject(response.bodyUtf8());
                TiingoQuoteMappers.applyMeta(meta, info);
            } catch (RuntimeException e) {
                log.warn("名称元数据解析失败 ticker={} error={}", ticker, e.getMessage());
                continue;
            }
            if (info.getName() == null || info.getName().isBlank()) {
                continue;
            }
            usStockInfoDao.upsert(info);
            cursorStore.saveMeta(info.getTsCode(), nyToday());
            count++;
            FetchLimitGuard.addItems(1);
        }
        remaining = rateLimiter.remainingDayRequests();
        if (remaining <= 0 || !rateLimiter.hasBudget(deadline)) {
            return count;
        }
        List<UsFundInfo> missingFunds = usFundInfoDao.listActiveMissingName(remaining);
        for (UsFundInfo info : missingFunds) {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker(info.getTsCode());
            if (retryPolicy.isDeferred("meta:" + ticker)) {
                continue;
            }
            if (cursorStore.getMetaDate(info.getTsCode()).filter(date -> !date.isBefore(nyToday())).isPresent()) {
                continue;
            }
            TiingoHttpResponse response = retryPolicy.execute("meta:" + ticker, deadline,
                    () -> client.getDailyMeta(ticker, deadline));
            if (response == null || !response.isOk()) {
                continue;
            }
            try {
                JSONObject meta = JSON.parseObject(response.bodyUtf8());
                TiingoQuoteMappers.applyMeta(meta, info);
            } catch (RuntimeException e) {
                log.warn("名称元数据解析失败 ticker={} error={}", ticker, e.getMessage());
                continue;
            }
            if (info.getName() == null || info.getName().isBlank()) {
                continue;
            }
            usFundInfoDao.upsert(info);
            cursorStore.saveMeta(info.getTsCode(), nyToday());
            count++;
            FetchLimitGuard.addItems(1);
        }
        return count;
    }

    private int fetchFundNavs(TiingoFetchParams params, Instant deadline) {
        int count = 0;
        int offset = 0;
        int limit = 500;
        while (true) {
            FetchLimitGuard.checkpoint();
            List<UsFundInfo> batch = usFundInfoDao.getAll(offset, limit);
            if (batch == null || batch.isEmpty()) {
                break;
            }
            boolean requireActive = params.tsCode() == null || params.tsCode().isBlank();
            for (UsFundInfo info : batch) {
                FetchLimitGuard.checkpoint();
                if (requireActive && info.getIsActive() != null && !info.getIsActive()) {
                    continue;
                }
                if (!params.matches(info.getTsCode())) {
                    continue;
                }
                if (!rateLimiter.hasBudget(deadline)) {
                    return count;
                }
                count += fetchOneFundNav(info, params, deadline);
            }
            if (batch.size() < limit) {
                break;
            }
            offset += limit;
        }
        return count;
    }

    private int fetchOneFundNav(UsFundInfo info, TiingoFetchParams params, Instant deadline) {
        String ticker = info.getTicker() == null
                ? TiingoTsCodeNormalizer.toTiingoUsTicker(info.getTsCode())
                : info.getTicker();
        String tsCode = info.getTsCode();
        LocalDate fundCutoff = nyToday().minusDays(1);
        LocalDate end = params.endDate() != null ? params.endDate() : fundCutoff;
        int count = 0;
        LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(info.getStartDate(), params.startDate());
        String deferredKey = "nav:" + ticker;
        LocalDate lastCompleted = cursorStore.getNavDate(tsCode).orElse(null);
        for (TiingoBackfillPlanner.DateSegment segment :
                TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            if (retryPolicy.isDeferred(deferredKey)) {
                break;
            }
            int stored = storeFundNavSegment(ticker, tsCode, segment.start(), segment.end(), deadline, true, fundCutoff);
            count += stored;
            FetchLimitGuard.addItems(stored);
            if (retryPolicy.isDeferred(deferredKey)) {
                break;
            }
        }
        return count;
    }

    private int storeFundNavSegment(String ticker,
                                    String tsCode,
                                    LocalDate start,
                                    LocalDate end,
                                    Instant deadline,
                                    boolean advanceCursor,
                                    LocalDate publishedCutoff) {
        TiingoHttpResponse response = retryPolicy.execute("nav:" + ticker, deadline,
                () -> client.getDailyPrices(ticker, start, end, deadline));
        if (response == null) {
            return 0;
        }
        if (!response.isOk()) {
            if (advanceCursor && response.status() == 404) {
                markNavCursor(tsCode, start, end, null, publishedCutoff);
            }
            return 0;
        }
        List<UsFundNav> rows;
        try {
            rows = TiingoQuoteMappers.fundNavs(tsCode, response.bodyUtf8());
        } catch (RuntimeException e) {
            log.warn("基金净值解析失败 ticker={} error={}", ticker, e.getMessage());
            return 0;
        }
        for (UsFundNav row : rows) {
            runInRowTransaction(() -> usFundNavDao.upsert(row));
        }
        if (advanceCursor) {
            markNavCursor(tsCode, start, end, latestNavDate(rows), publishedCutoff);
        }
        return rows.size();
    }

    private int fetchFx(TiingoFetchParams params, Instant deadline) {
        int count = 0;
        LocalDate end = params.endDate() != null ? params.endDate() : lastClosedUtcDate();
        for (String raw : settings.fxTickers()) {
            FetchLimitGuard.checkpoint();
            String tsCode = TiingoTsCodeNormalizer.normalizeFx(raw);
            String ticker = TiingoTsCodeNormalizer.toTiingoFxTicker(tsCode);
            if (params.tsCode() != null && !params.matches(tsCode) && !params.tsCode().equalsIgnoreCase(ticker)) {
                continue;
            }
            String deferredKey = "fx:" + ticker;
            if (retryPolicy.isDeferred(deferredKey)) {
                continue;
            }
            LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(null, params.startDate());
            LocalDate lastCompleted = cursorStore.getDailyDate(tsCode).orElse(null);
            for (TiingoBackfillPlanner.DateSegment segment :
                    TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
                FetchLimitGuard.checkpoint();
                if (!rateLimiter.hasBudget(deadline)) {
                    break;
                }
                if (retryPolicy.isDeferred(deferredKey)) {
                    break;
                }
                int stored = storeFx(ticker, tsCode, segment.start(), segment.end(), deadline, true);
                count += stored;
                FetchLimitGuard.addItems(stored);
            }
        }
        return count;
    }

    private int storeFx(String ticker, String tsCode, LocalDate start, LocalDate end,
                        Instant deadline, boolean advanceCursor) {
        TiingoHttpResponse response = retryPolicy.execute("fx:" + ticker, deadline,
                () -> client.getFxPrices(ticker, start, end, deadline));
        if (response == null) {
            return 0;
        }
        if (!response.isOk()) {
            if (advanceCursor && response.status() == 404) {
                markPriceCursor(tsCode, start, end, null, lastClosedUtcDate());
            }
            return 0;
        }
        List<FxDaily> rows;
        try {
            rows = TiingoQuoteMappers.fxDailies(tsCode, ticker, response.bodyUtf8());
        } catch (RuntimeException e) {
            log.warn("外汇日线解析失败 ticker={} error={}", ticker, e.getMessage());
            return 0;
        }
        LocalDate cutoff = lastClosedUtcDate();
        rows = new ArrayList<>(rows);
        rows.removeIf(row -> row.getTradeDate() != null && row.getTradeDate().isAfter(cutoff));
        for (FxDaily row : rows) {
            fxDailyDao.upsert(row);
        }
        if (advanceCursor) {
            markPriceCursor(tsCode, start, end, latestFxDate(rows), cutoff);
        }
        return rows.size();
    }

    private int fetchCrypto(TiingoFetchParams params, Instant deadline) {
        int count = 0;
        LocalDate end = params.endDate() != null ? params.endDate() : lastClosedUtcDate();
        for (String raw : settings.cryptoTickers()) {
            FetchLimitGuard.checkpoint();
            String tsCode = TiingoTsCodeNormalizer.normalizeCrypto(raw);
            String ticker = TiingoTsCodeNormalizer.toTiingoCryptoTicker(tsCode);
            if (params.tsCode() != null && !params.matches(tsCode) && !params.tsCode().equalsIgnoreCase(ticker)) {
                continue;
            }
            String deferredKey = "crypto:" + ticker;
            if (retryPolicy.isDeferred(deferredKey)) {
                continue;
            }
            LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(null, params.startDate());
            LocalDate lastCompleted = cursorStore.getDailyDate(tsCode).orElse(null);
            for (TiingoBackfillPlanner.DateSegment segment :
                    TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
                FetchLimitGuard.checkpoint();
                if (!rateLimiter.hasBudget(deadline)) {
                    break;
                }
                if (retryPolicy.isDeferred(deferredKey)) {
                    break;
                }
                int stored = storeCrypto(ticker, tsCode, segment.start(), segment.end(), deadline, true);
                count += stored;
                FetchLimitGuard.addItems(stored);
            }
        }
        return count;
    }

    private int storeCrypto(String ticker, String tsCode, LocalDate start, LocalDate end,
                            Instant deadline, boolean advanceCursor) {
        TiingoHttpResponse response = retryPolicy.execute("crypto:" + ticker, deadline,
                () -> client.getCryptoPrices(ticker, start, end, deadline));
        if (response == null) {
            return 0;
        }
        if (!response.isOk()) {
            if (advanceCursor && response.status() == 404) {
                markPriceCursor(tsCode, start, end, null, lastClosedUtcDate());
            }
            return 0;
        }
        List<CryptoDaily> rows;
        try {
            rows = TiingoQuoteMappers.cryptoDailies(tsCode, response.bodyUtf8());
        } catch (RuntimeException e) {
            log.warn("加密日线解析失败 ticker={} error={}", ticker, e.getMessage());
            return 0;
        }
        LocalDate cutoff = lastClosedUtcDate();
        rows = new ArrayList<>(rows);
        rows.removeIf(row -> row.getTradeDate() != null && row.getTradeDate().isAfter(cutoff));
        for (CryptoDaily row : rows) {
            cryptoDailyDao.upsert(row);
        }
        if (advanceCursor) {
            markPriceCursor(tsCode, start, end, latestCryptoDate(rows), cutoff);
        }
        return rows.size();
    }

    private int fetchNews(Instant deadline) {
        LocalDate utcToday = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        Instant watermark = cursorStore.getNewsCrawlDate().orElse(null);
        LocalDate batchStart = cursorStore.getNewsBatchStart().orElse(null);
        LocalDate batchEnd = cursorStore.getNewsBatchEnd().orElse(null);
        Instant batchCreatedAt = cursorStore.getNewsBatchCreatedAt().orElse(null);
        int offset = cursorStore.getNewsOffset().orElse(0);
        boolean hadSuccessfulPage = cursorStore.getNewsBatchMaxCrawl().isPresent();
        boolean stopOnWatermark = watermark != null;
        if (batchStart == null || batchStart.isBefore(TiingoBackfillPlanner.DEFAULT_HISTORY_START)) {
            if (offset > 0 || hadSuccessfulPage || batchEnd != null || batchCreatedAt != null) {
                // 旧批次没有 2010-01-01 起始下限，offset 对应的是另一份结果集；清掉旧分页位置后重开一批。
                log.info("新闻续跑批次缺少 2010-01-01 起始下限（offset={}），清除旧分页位置后重新开始", offset);
                cursorStore.clearNewsPaging();
                offset = 0;
                hadSuccessfulPage = false;
            }
            batchStart = null;
            batchEnd = null;
            batchCreatedAt = null;
        }
        if (offset == 0 && !hadSuccessfulPage) {
            batchStart = TiingoBackfillPlanner.DEFAULT_HISTORY_START;
            batchEnd = utcToday;
            batchCreatedAt = clock.instant();
            offset = 0;
        }
        Instant maxCrawl = cursorStore.getNewsBatchMaxCrawl().orElse(watermark);
        boolean allOk = true;
        boolean reachedEnd = false;
        boolean overlapped = false;
        int count = 0;
        int nextOffset = offset;
        for (int page = 0; page < NEWS_MAX_PAGES; page++) {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.hasBudget(deadline)) {
                allOk = false;
                break;
            }
            int requestOffset = offset + page * NEWS_PAGE_LIMIT;
            LocalDate frozenStart = batchStart;
            LocalDate frozenEnd = batchEnd;
            TiingoHttpResponse response = retryPolicy.execute("news", deadline,
                    () -> client.getNews(NEWS_PAGE_LIMIT, requestOffset, frozenStart, frozenEnd, deadline));
            if (response == null || !response.isOk()) {
                allOk = false;
                break;
            }
            TiingoNewsMapper.Page parsed;
            try {
                parsed = TiingoNewsMapper.parsePage(response.bodyUtf8());
            } catch (RuntimeException e) {
                log.warn("新闻页解析失败 offset={} error={}", requestOffset, e.getMessage());
                allOk = false;
                break;
            }
            if (parsed.skipped() > 0) {
                log.warn("新闻页跳过坏记录 count={} offset={}", parsed.skipped(), requestOffset);
            }
            boolean pageOverlappedWatermark = false;
            int acceptedRows = 0;
            int filteredOldRows = 0;
            for (UsMarketNews row : parsed.rows()) {
                if (row.getPublishedDate() != null && row.getPublishedDate().isBefore(NEWS_PUBLISHED_FLOOR)) {
                    filteredOldRows++;
                    continue;
                }
                acceptedRows++;
                usMarketNewsDao.upsert(row);
                if (row.getCrawlDate() != null && (maxCrawl == null || row.getCrawlDate().isAfter(maxCrawl))) {
                    maxCrawl = row.getCrawlDate();
                }
                if (stopOnWatermark && row.getCrawlDate() != null && !row.getCrawlDate().isAfter(watermark)) {
                    pageOverlappedWatermark = true;
                }
            }
            if (filteredOldRows > 0) {
                log.warn("新闻页过滤 {} 条早于 2010-01-01 的记录 offset={}", filteredOldRows, requestOffset);
            }
            count += acceptedRows;
            FetchLimitGuard.addItems(acceptedRows);
            nextOffset = requestOffset + parsed.rawCount();
            persistNewsBatchWindow(batchStart, batchEnd, batchCreatedAt, maxCrawl);
            if (parsed.rawCount() < NEWS_PAGE_LIMIT) {
                reachedEnd = true;
                break;
            }
            if (pageOverlappedWatermark) {
                overlapped = true;
                break;
            }
        }
        if (!allOk) {
            log.warn("新闻分页未全部成功，保留本批 startDate/endDate 与 offset，不推进 news:crawlDate");
        } else if (reachedEnd || overlapped) {
            if (maxCrawl != null) {
                cursorStore.saveNewsCrawlDate(earlierInstant(maxCrawl, batchCreatedAt));
            }
            cursorStore.clearNewsPaging();
        } else {
            cursorStore.saveNewsOffset(nextOffset);
            persistNewsBatchWindow(batchStart, batchEnd, batchCreatedAt, maxCrawl);
            log.info("新闻已满 {} 页，本批过滤条件不变，offset 推进到 {}", NEWS_MAX_PAGES, nextOffset);
        }
        return count;
    }

    private void persistNewsBatchWindow(LocalDate batchStart, LocalDate batchEnd,
                                        Instant batchCreatedAt, Instant maxCrawl) {
        if (batchEnd != null) {
            cursorStore.saveNewsBatchEnd(batchEnd);
        }
        if (batchStart != null) {
            cursorStore.saveNewsBatchStart(batchStart);
        }
        if (batchCreatedAt != null) {
            cursorStore.saveNewsBatchCreatedAt(batchCreatedAt);
        }
        if (maxCrawl != null) {
            cursorStore.saveNewsBatchMaxCrawl(maxCrawl);
        }
    }

    static Instant earlierInstant(Instant left, Instant right) {
        if (left == null) {
            return right;
        }
        if (right == null || !left.isAfter(right)) {
            return left;
        }
        return right;
    }

    private int fetchCorporateActions(TiingoFetchParams params, Instant deadline) {
        FetchLimitGuard.checkpoint();
        int count = 0;
        LocalDate today = nyToday();
        if (params.tsCode() != null && !params.tsCode().isBlank()) {
            String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker(params.tsCode());
            LocalDate requestedStart = params.startDate() != null ? params.startDate() : today.minusDays(7);
            LocalDate start = requestedStart.isBefore(TiingoBackfillPlanner.DEFAULT_HISTORY_START)
                    ? TiingoBackfillPlanner.DEFAULT_HISTORY_START
                    : requestedStart;
            LocalDate end = params.endDate() != null ? params.endDate() : today;
            if (start.isAfter(end)) {
                log.info("公司行为人工查询区间早于 2010-01-01，跳过 ticker={} start={} end={}",
                        ticker, start, end);
                return 0;
            }
            count += storeSplits(retryPolicy.execute("corp-splits-" + ticker, deadline,
                    () -> client.getTickerSplits(ticker, start, end, deadline)));
            count += storeDistributions(retryPolicy.execute("corp-div-" + ticker, deadline,
                    () -> client.getTickerDistributions(ticker, start, end, deadline)));
            return count;
        }
        count += storeSplits(retryPolicy.execute("corp-splits", deadline,
                () -> client.getSplitsByExDate(today, deadline)));
        count += storeDistributions(retryPolicy.execute("corp-div", deadline,
                () -> client.getDistributionsByExDate(today, deadline)));
        LocalDate yesterday = today.minusDays(1);
        if (rateLimiter.hasBudget(deadline)) {
            count += storeSplits(retryPolicy.execute("corp-splits-y", deadline,
                    () -> client.getSplitsByExDate(yesterday, deadline)));
            count += storeDistributions(retryPolicy.execute("corp-div-y", deadline,
                    () -> client.getDistributionsByExDate(yesterday, deadline)));
        }
        return count;
    }

    private int storeSplits(TiingoHttpResponse response) {
        if (response == null || !response.isOk()) {
            return 0;
        }
        List<UsCorporateAction> rows;
        try {
            rows = TiingoQuoteMappers.splits(response.bodyUtf8());
        } catch (RuntimeException e) {
            log.warn("拆分记录解析失败 error={}", e.getMessage());
            return 0;
        }
        for (UsCorporateAction row : rows) {
            usCorporateActionDao.upsert(row);
        }
        FetchLimitGuard.addItems(rows.size());
        return rows.size();
    }

    private int storeDistributions(TiingoHttpResponse response) {
        if (response == null || !response.isOk()) {
            return 0;
        }
        List<UsCorporateAction> rows;
        try {
            rows = TiingoQuoteMappers.distributions(response.bodyUtf8());
        } catch (RuntimeException e) {
            log.warn("分红记录解析失败 error={}", e.getMessage());
            return 0;
        }
        for (UsCorporateAction row : rows) {
            usCorporateActionDao.upsert(row);
        }
        FetchLimitGuard.addItems(rows.size());
        return rows.size();
    }

    private void markPriceCursor(String tsCode, LocalDate start, LocalDate end,
                                 LocalDate observedMax, LocalDate publishedCutoff) {
        LocalDate next = checkedCursorAdvance(cursorStore.getDailyDate(tsCode).orElse(null),
                start, end, observedMax, publishedCutoff);
        if (next != null) {
            cursorStore.saveDaily(tsCode, next);
        }
    }

    private void markNavCursor(String tsCode, LocalDate start, LocalDate end,
                               LocalDate observedMax, LocalDate publishedCutoff) {
        LocalDate next = checkedCursorAdvance(cursorStore.getNavDate(tsCode).orElse(null),
                start, end, observedMax, publishedCutoff);
        if (next != null) {
            cursorStore.saveNav(tsCode, next);
        }
    }

    static LocalDate checkedCursorAdvance(LocalDate previous, LocalDate start, LocalDate end,
                                          LocalDate observedMax, LocalDate publishedCutoff) {
        if (observedMax != null) {
            return cursorAdvanceTo(previous, observedMax, end);
        }
        if (end != null && publishedCutoff != null && end.isBefore(publishedCutoff)) {
            if (start != null && end.isBefore(start)) {
                return null;
            }
            if (previous != null && !end.isAfter(previous)) {
                return null;
            }
            return end;
        }
        return null;
    }

    static LocalDate cursorAdvanceTo(LocalDate previous, LocalDate observedMax, LocalDate requestedEnd) {
        if (observedMax == null) {
            return null;
        }
        LocalDate capped = observedMax;
        if (requestedEnd != null && capped.isAfter(requestedEnd)) {
            capped = requestedEnd;
        }
        if (previous != null && !capped.isAfter(previous)) {
            return null;
        }
        return capped;
    }

    private static LocalDate latestTradeDate(List<UsStockDaily> rows) {
        LocalDate max = null;
        for (UsStockDaily row : rows) {
            if (row.getTradeDate() != null && (max == null || row.getTradeDate().isAfter(max))) {
                max = row.getTradeDate();
            }
        }
        return max;
    }

    private static LocalDate latestNavDate(List<UsFundNav> rows) {
        LocalDate max = null;
        for (UsFundNav row : rows) {
            if (row.getNavDate() != null && (max == null || row.getNavDate().isAfter(max))) {
                max = row.getNavDate();
            }
        }
        return max;
    }

    private static LocalDate latestFxDate(List<FxDaily> rows) {
        LocalDate max = null;
        for (FxDaily row : rows) {
            if (row.getTradeDate() != null && (max == null || row.getTradeDate().isAfter(max))) {
                max = row.getTradeDate();
            }
        }
        return max;
    }

    private static LocalDate latestCryptoDate(List<CryptoDaily> rows) {
        LocalDate max = null;
        for (CryptoDaily row : rows) {
            if (row.getTradeDate() != null && (max == null || row.getTradeDate().isAfter(max))) {
                max = row.getTradeDate();
            }
        }
        return max;
    }

    private void runInRowTransaction(Runnable action) {
        if (transactionManager == null) {
            action.run();
            return;
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> action.run());
    }

    private LocalDate nyToday() {
        return clock.instant().atZone(MarketDateMillis.NEW_YORK).toLocalDate();
    }

    private LocalDate lastClosedUtcDate() {
        return clock.instant().atZone(ZoneOffset.UTC).toLocalDate().minusDays(1);
    }
}

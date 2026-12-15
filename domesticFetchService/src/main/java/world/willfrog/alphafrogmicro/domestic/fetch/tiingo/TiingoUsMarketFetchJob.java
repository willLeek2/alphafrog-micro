package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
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
        runWindow1(TiingoFetchParams.scheduled());
    }

    @Scheduled(cron = "0 15 1 * * *", zone = "America/New_York")
    public void scheduledWindow2() {
        if (!fetchJobsConfig.isJobEnabled(JOB_WINDOW2)) {
            log.info("Tiingo 窗口二定时任务已禁用");
            return;
        }
        runWindow2(TiingoFetchParams.scheduled());
    }

    public int runWindow1(TiingoFetchParams params) {
        synchronized (runLock) {
            if (!settings.hasToken()) {
                log.warn("TIINGO_TOKEN 为空，跳过 tiingo_us_window1");
                return 0;
            }
            Instant deadline = TiingoWindowDeadlines.hardStop(clock, TiingoWindow.WINDOW1);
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
                for (TiingoTickerUniverse.TickerRow row : stocks) {
                    if (!params.matches(row.tsCode())) {
                        continue;
                    }
                    if (!rateLimiter.hasBudget(deadline)) {
                        log.info("Tiingo 额度或硬停到达，停止美股日线回补");
                        break;
                    }
                    written += fetchStockDaily(row, params, deadline);
                }
                written += fillMissingNames(deadline);
                if (written > 0) {
                    indexSyncClient.triggerUsStocksAsync();
                }
                return written;
            } catch (TiingoQuotaExhaustedException e) {
                log.info("Tiingo 窗口一因额度或硬停结束: {}", e.getMessage());
                if (written > 0) {
                    indexSyncClient.triggerUsStocksAsync();
                }
                return written;
            }
        }
    }

    public int runWindow2(TiingoFetchParams params) {
        synchronized (runLock) {
            if (!settings.hasToken()) {
                log.warn("TIINGO_TOKEN 为空，跳过 tiingo_us_window2");
                return 0;
            }
            Instant deadline = TiingoWindowDeadlines.hardStop(clock, TiingoWindow.WINDOW2);
            probe.ensureProbed();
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
                if (fundWritten > 0) {
                    indexSyncClient.triggerUsFundsAsync();
                }
                return written;
            } catch (TiingoQuotaExhaustedException e) {
                log.info("Tiingo 窗口二因额度或硬停结束: {}", e.getMessage());
                if (fundWritten > 0) {
                    indexSyncClient.triggerUsFundsAsync();
                }
                return written;
            }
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
            info.setIsActive(row.endDate() == null || !row.endDate().isBefore(today));
            usStockInfoDao.upsert(info);
            count++;
        }
        return count;
    }

    private int upsertFundInfo(List<TiingoTickerUniverse.TickerRow> funds) {
        int count = 0;
        LocalDate today = nyToday();
        for (TiingoTickerUniverse.TickerRow row : funds) {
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
            info.setIsActive(row.endDate() == null || !row.endDate().isBefore(today));
            usFundInfoDao.upsert(info);
            count++;
        }
        return count;
    }

    private int writeSpyCalendar(Instant deadline, TiingoFetchParams params) {
        LocalDate today = nyToday();
        LocalDate end = params.endDate() != null ? params.endDate() : today;
        LocalDate start = TiingoBackfillPlanner.effectiveHistoryStart(null, params.startDate());
        Set<java.time.LocalDate> openDates = new java.util.LinkedHashSet<>();
        LocalDate cursor = null;
        for (TiingoBackfillPlanner.DateSegment segment :
                TiingoBackfillPlanner.remainingSegments(start, end, null)) {
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            TiingoHttpResponse response = retryPolicy.execute(SPY_TICKER, deadline,
                    () -> client.getDailyPrices(SPY_TICKER, segment.start(), segment.end(), deadline));
            if (response == null || !response.isOk()) {
                log.warn("拉取 SPY 日历行情失败 status={}", response == null ? null : response.status());
                break;
            }
            openDates.addAll(TiingoQuoteMappers.tradeDates(response.bodyUtf8()));
            cursor = segment.end();
        }
        if (openDates.isEmpty()) {
            return 0;
        }
        LocalDate rangeStart = start;
        LocalDate rangeEnd = end;
        List<TradeCalendar> rows = TiingoCalendarFactory.fromSpyOpenDates(openDates, rangeStart, rangeEnd);
        int count = 0;
        for (TradeCalendar row : rows) {
            tradeCalendarDao.upsertTradeCalendar(row);
            count++;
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
        count += storeStockSegment(ticker, tsCode, end, end, deadline, false);
        if (retryPolicy.isDeferred(ticker) || !rateLimiter.hasBudget(deadline)) {
            return count;
        }
        LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(row.startDate(), params.startDate());
        LocalDate lastCompleted = cursorStore.getDailyDate(tsCode).orElse(null);
        for (TiingoBackfillPlanner.DateSegment segment :
                TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            int stored = storeStockSegment(ticker, tsCode, segment.start(), segment.end(), deadline, true);
            count += stored;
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
            return 0;
        }
        List<UsStockDaily> rows = TiingoQuoteMappers.stockDailies(tsCode, response.bodyUtf8());
        for (UsStockDaily row : rows) {
            usStockDailyDao.upsert(row);
        }
        if (advanceCursor) {
            cursorStore.saveDaily(tsCode, end);
        }
        return rows.size();
    }

    private int fillMissingNames(Instant deadline) {
        int remaining = Math.min(rateLimiter.remainingDayRequests(), 80);
        if (remaining <= 0 || !rateLimiter.hasBudget(deadline)) {
            return 0;
        }
        int count = 0;
        List<UsStockInfo> missingStocks = usStockInfoDao.listActiveMissingName(remaining);
        for (UsStockInfo info : missingStocks) {
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker(info.getTsCode());
            TiingoHttpResponse response = retryPolicy.execute("meta:" + ticker, deadline,
                    () -> client.getDailyMeta(ticker, deadline));
            if (response == null || !response.isOk()) {
                continue;
            }
            JSONObject meta = JSON.parseObject(response.bodyUtf8());
            TiingoQuoteMappers.applyMeta(meta, info);
            usStockInfoDao.upsert(info);
            cursorStore.saveMeta(info.getTsCode(), nyToday());
            count++;
        }
        remaining = Math.min(rateLimiter.remainingDayRequests(), 40);
        if (remaining <= 0) {
            return count;
        }
        List<UsFundInfo> missingFunds = usFundInfoDao.listActiveMissingName(remaining);
        for (UsFundInfo info : missingFunds) {
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker(info.getTsCode());
            TiingoHttpResponse response = retryPolicy.execute("meta:" + ticker, deadline,
                    () -> client.getDailyMeta(ticker, deadline));
            if (response == null || !response.isOk()) {
                continue;
            }
            JSONObject meta = JSON.parseObject(response.bodyUtf8());
            TiingoQuoteMappers.applyMeta(meta, info);
            usFundInfoDao.upsert(info);
            cursorStore.saveMeta(info.getTsCode(), nyToday());
            count++;
        }
        return count;
    }

    private int fetchFundNavs(TiingoFetchParams params, Instant deadline) {
        int count = 0;
        int offset = 0;
        int limit = 500;
        while (true) {
            List<UsFundInfo> batch = usFundInfoDao.getAll(offset, limit);
            if (batch == null || batch.isEmpty()) {
                break;
            }
            for (UsFundInfo info : batch) {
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
        LocalDate today = nyToday();
        LocalDate end = params.endDate() != null ? params.endDate() : today;
        int count = storeFundNavSegment(ticker, tsCode, end, end, deadline, false);
        if (retryPolicy.isDeferred(ticker) || !rateLimiter.hasBudget(deadline)) {
            return count;
        }
        LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(info.getStartDate(), params.startDate());
        LocalDate lastCompleted = cursorStore.getNavDate(tsCode).orElse(null);
        for (TiingoBackfillPlanner.DateSegment segment :
                TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
            if (!rateLimiter.hasBudget(deadline)) {
                break;
            }
            count += storeFundNavSegment(ticker, tsCode, segment.start(), segment.end(), deadline, true);
            if (retryPolicy.isDeferred(ticker)) {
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
                                    boolean advanceCursor) {
        TiingoHttpResponse response = retryPolicy.execute("nav:" + ticker, deadline,
                () -> client.getDailyPrices(ticker, start, end, deadline));
        if (response == null || !response.isOk()) {
            return 0;
        }
        List<UsFundNav> rows = TiingoQuoteMappers.fundNavs(tsCode, response.bodyUtf8());
        for (UsFundNav row : rows) {
            usFundNavDao.upsert(row);
        }
        if (advanceCursor) {
            cursorStore.saveNav(tsCode, end);
        }
        return rows.size();
    }

    private int fetchFx(TiingoFetchParams params, Instant deadline) {
        int count = 0;
        LocalDate today = nyToday();
        LocalDate end = params.endDate() != null ? params.endDate() : today;
        for (String raw : settings.fxTickers()) {
            String tsCode = TiingoTsCodeNormalizer.normalizeFx(raw);
            String ticker = TiingoTsCodeNormalizer.toTiingoFxTicker(tsCode);
            if (params.tsCode() != null && !params.matches(tsCode) && !params.tsCode().equalsIgnoreCase(ticker)) {
                continue;
            }
            LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(null, params.startDate());
            LocalDate lastCompleted = cursorStore.getDailyDate(tsCode).orElse(null);
            count += storeFx(ticker, tsCode, end, end, deadline, false);
            for (TiingoBackfillPlanner.DateSegment segment :
                    TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
                if (!rateLimiter.hasBudget(deadline)) {
                    break;
                }
                count += storeFx(ticker, tsCode, segment.start(), segment.end(), deadline, true);
            }
        }
        return count;
    }

    private int storeFx(String ticker, String tsCode, LocalDate start, LocalDate end,
                        Instant deadline, boolean advanceCursor) {
        TiingoHttpResponse response = retryPolicy.execute("fx:" + ticker, deadline,
                () -> client.getFxPrices(ticker, start, end, deadline));
        if (response == null || !response.isOk()) {
            return 0;
        }
        List<FxDaily> rows = TiingoQuoteMappers.fxDailies(tsCode, ticker, response.bodyUtf8());
        for (FxDaily row : rows) {
            fxDailyDao.upsert(row);
        }
        if (advanceCursor) {
            cursorStore.saveDaily(tsCode, end);
        }
        return rows.size();
    }

    private int fetchCrypto(TiingoFetchParams params, Instant deadline) {
        int count = 0;
        LocalDate today = nyToday();
        LocalDate end = params.endDate() != null ? params.endDate() : today;
        for (String raw : settings.cryptoTickers()) {
            String tsCode = TiingoTsCodeNormalizer.normalizeCrypto(raw);
            String ticker = TiingoTsCodeNormalizer.toTiingoCryptoTicker(tsCode);
            if (params.tsCode() != null && !params.matches(tsCode) && !params.tsCode().equalsIgnoreCase(ticker)) {
                continue;
            }
            LocalDate historyStart = TiingoBackfillPlanner.effectiveHistoryStart(null, params.startDate());
            LocalDate lastCompleted = cursorStore.getDailyDate(tsCode).orElse(null);
            count += storeCrypto(ticker, tsCode, end, end, deadline, false);
            for (TiingoBackfillPlanner.DateSegment segment :
                    TiingoBackfillPlanner.remainingSegments(historyStart, end, lastCompleted)) {
                if (!rateLimiter.hasBudget(deadline)) {
                    break;
                }
                count += storeCrypto(ticker, tsCode, segment.start(), segment.end(), deadline, true);
            }
        }
        return count;
    }

    private int storeCrypto(String ticker, String tsCode, LocalDate start, LocalDate end,
                            Instant deadline, boolean advanceCursor) {
        TiingoHttpResponse response = retryPolicy.execute("crypto:" + ticker, deadline,
                () -> client.getCryptoPrices(ticker, start, end, deadline));
        if (response == null || !response.isOk()) {
            return 0;
        }
        List<CryptoDaily> rows = TiingoQuoteMappers.cryptoDailies(tsCode, response.bodyUtf8());
        for (CryptoDaily row : rows) {
            cryptoDailyDao.upsert(row);
        }
        if (advanceCursor) {
            cursorStore.saveDaily(tsCode, end);
        }
        return rows.size();
    }

    private int fetchNews(Instant deadline) {
        Instant maxCrawl = null;
        boolean allOk = true;
        int count = 0;
        for (int page = 0; page < NEWS_MAX_PAGES; page++) {
            if (!rateLimiter.hasBudget(deadline)) {
                allOk = false;
                break;
            }
            int offset = page * NEWS_PAGE_LIMIT;
            TiingoHttpResponse response = retryPolicy.execute("news", deadline,
                    () -> client.getNews(NEWS_PAGE_LIMIT, offset, deadline));
            if (response == null || !response.isOk()) {
                allOk = false;
                break;
            }
            List<UsMarketNews> rows = TiingoNewsMapper.parse(response.bodyUtf8());
            if (rows.isEmpty()) {
                break;
            }
            for (UsMarketNews row : rows) {
                usMarketNewsDao.upsert(row);
                if (row.getCrawlDate() != null && (maxCrawl == null || row.getCrawlDate().isAfter(maxCrawl))) {
                    maxCrawl = row.getCrawlDate();
                }
            }
            count += rows.size();
            if (rows.size() < NEWS_PAGE_LIMIT) {
                break;
            }
        }
        if (allOk && maxCrawl != null) {
            cursorStore.saveNewsCrawlDate(maxCrawl);
        } else if (!allOk) {
            log.warn("新闻分页未全部成功，不推进 news:crawlDate 游标");
        }
        return count;
    }

    private int fetchCorporateActions(TiingoFetchParams params, Instant deadline) {
        int count = 0;
        LocalDate today = nyToday();
        if (params.tsCode() != null && !params.tsCode().isBlank()) {
            String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker(params.tsCode());
            LocalDate start = params.startDate() != null ? params.startDate() : today.minusDays(7);
            LocalDate end = params.endDate() != null ? params.endDate() : today;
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
        List<UsCorporateAction> rows = TiingoQuoteMappers.splits(response.bodyUtf8());
        for (UsCorporateAction row : rows) {
            usCorporateActionDao.upsert(row);
        }
        return rows.size();
    }

    private int storeDistributions(TiingoHttpResponse response) {
        if (response == null || !response.isOk()) {
            return 0;
        }
        List<UsCorporateAction> rows = TiingoQuoteMappers.distributions(response.bodyUtf8());
        for (UsCorporateAction row : rows) {
            usCorporateActionDao.upsert(row);
        }
        return rows.size();
    }

    private LocalDate nyToday() {
        return clock.instant().atZone(MarketDateMillis.NEW_YORK).toLocalDate();
    }
}

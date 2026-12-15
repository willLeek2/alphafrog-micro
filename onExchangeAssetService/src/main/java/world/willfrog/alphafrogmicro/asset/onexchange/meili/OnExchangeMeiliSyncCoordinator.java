package world.willfrog.alphafrogmicro.asset.onexchange.meili;

import com.meilisearch.sdk.Client;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.component.MeiliSearchDataSyncService;
import world.willfrog.alphafrogmicro.common.component.MeiliSearchIndexManager;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 场内资产服务的 MeiliSearch 启动同步与定时同步协调器。
 *
 * 需求 09 之前四个旧服务各自在 ServiceImpl 的 @PostConstruct 里建客户端、建索引、触发全量同步；
 * 合并后只保留这一份：
 * - 用 {@link MeiliClientProvider} 取唯一的客户端；
 * - 监听 {@link ApplicationReadyEvent}（Spring 与 MyBatis 完全就绪后）再初始化索引与同步；
 * - 三个境内索引的字段配置、文档字段与旧实现保持一致，差异只在文档主键：
 *   新增 id 字段（{@code stock_000001__DOT__SZ}），同时保留原始 ts_code。
 *
 * 美股 {@code us_stocks} 索引在 Tiingo 美股信息表存在时初始化，主键固定为 {@code id}，
 * 文档 id 使用 {@link MeiliSearchDataSyncService#toMeiliDotId(String)}（{@code BRK-A.US}
 * → {@code BRK-A__DOT__US}），不加 {@code us_stock_} 前缀。采集写库后通过
 * {@link #triggerUsStocksFullSync()} 触发全量同步；{@code isSyncing()} 为 true 时跳过，
 * 避免与启动、定时任务重叠。
 */
@Slf4j
@Component
public class OnExchangeMeiliSyncCoordinator {

    static final String STOCK_INDEX = "stocks";
    static final String INDEX_INDEX = "indices";
    static final String ETF_INDEX = "etfs";
    static final String US_STOCK_INDEX = "us_stocks";

    private static final int SYNC_BATCH_SIZE = 500;

    /** Tiingo 新增的六张表（美股 2 张、外汇 1 张、加密 1 张、场外美国基金 2 张） */
    private static final String[] TIINGO_TABLES = {
            "public.alphafrog_us_stock_info",
            "public.alphafrog_us_stock_daily",
            "public.alphafrog_fx_daily",
            "public.alphafrog_crypto_daily",
            "public.alphafrog_us_fund_info",
            "public.alphafrog_us_fund_nav"
    };

    private final MeiliClientProvider meiliClientProvider;
    private final StockInfoDao stockInfoDao;
    private final IndexInfoDao indexInfoDao;
    private final EtfInfoDao etfInfoDao;
    private final UsStockInfoDao usStockInfoDao;
    private final JdbcTemplate jdbcTemplate;

    private volatile MeiliSearchDataSyncService stockSyncService;
    private volatile MeiliSearchDataSyncService indexSyncService;
    private volatile MeiliSearchDataSyncService etfSyncService;
    private volatile MeiliSearchDataSyncService usStockSyncService;

    public OnExchangeMeiliSyncCoordinator(MeiliClientProvider meiliClientProvider,
                                          StockInfoDao stockInfoDao,
                                          IndexInfoDao indexInfoDao,
                                          EtfInfoDao etfInfoDao,
                                          UsStockInfoDao usStockInfoDao,
                                          JdbcTemplate jdbcTemplate) {
        this.meiliClientProvider = meiliClientProvider;
        this.stockInfoDao = stockInfoDao;
        this.indexInfoDao = indexInfoDao;
        this.etfInfoDao = etfInfoDao;
        this.usStockInfoDao = usStockInfoDao;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 应用就绪后初始化境内三个索引；美股信息表存在时再初始化 {@code us_stocks}。
     * 索引初始化与同步各自隔离，单个索引失败不影响其它索引。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!meiliClientProvider.enabled()) {
            log.info("MeiliSearch 已禁用，跳过场内资产索引初始化与同步");
            return;
        }
        checkTiingoTables();
        initializeIndices();
        if (usStockInfoTableExists()) {
            initializeUsStocksIndex();
        }
        if (!meiliClientProvider.autoSyncEnabled()) {
            log.info("MeiliSearch 自动同步已禁用，跳过启动全量同步");
            return;
        }
        triggerStockFullSync();
        triggerIndexFullSync();
        triggerEtfFullSync();
        triggerUsStocksFullSync();
    }

    private void initializeIndices() {
        Client client = meiliClientProvider.getClient();
        try {
            MeiliSearchIndexManager stockIndexManager = new MeiliSearchIndexManager(
                    client,
                    STOCK_INDEX,
                    new String[]{"name", "symbol", "ts_code", "full_name", "en_name", "area", "industry"},
                    new String[]{"market", "exchange", "area", "industry"},
                    new String[]{"name", "ts_code"});
            stockSyncService = initializeIndex(stockIndexManager, STOCK_INDEX, client);
        } catch (Exception e) {
            log.error("初始化 MeiliSearch {} 索引失败: {}", STOCK_INDEX, e.getMessage(), e);
        }
        try {
            MeiliSearchIndexManager indexIndexManager = new MeiliSearchIndexManager(
                    client,
                    INDEX_INDEX,
                    new String[]{"name", "ts_code", "full_name", "market", "publisher"},
                    new String[]{"market", "publisher", "has_daily"},
                    new String[]{"has_daily", "name", "ts_code"});
            indexSyncService = initializeIndex(indexIndexManager, INDEX_INDEX, client);
        } catch (Exception e) {
            log.error("初始化 MeiliSearch {} 索引失败: {}", INDEX_INDEX, e.getMessage(), e);
        }
        try {
            MeiliSearchIndexManager etfIndexManager = new MeiliSearchIndexManager(
                    client,
                    ETF_INDEX,
                    new String[]{"name", "ts_code", "full_name", "index_code", "index_name", "mgr_name", "etf_type"},
                    new String[]{"exchange", "etf_type", "list_status"},
                    new String[]{"name", "ts_code"});
            etfSyncService = initializeIndex(etfIndexManager, ETF_INDEX, client);
        } catch (Exception e) {
            log.error("初始化 MeiliSearch {} 索引失败: {}", ETF_INDEX, e.getMessage(), e);
        }
    }

    /**
     * 初始化单个境内索引；成功时创建对应的同步服务，失败返回 null。
     * 注意：initializeIndex() 现在按旧主键 ts_code 建索引（为旧服务回滚安全），
     * 新主键 id 由同步组件在数据拉取成功后自行迁移。
     */
    private MeiliSearchDataSyncService initializeIndex(MeiliSearchIndexManager indexManager,
                                                       String indexName,
                                                       Client client) {
        if (!indexManager.initializeIndex()) {
            log.error("MeiliSearch {} 索引初始化失败", indexName);
            return null;
        }
        log.info("MeiliSearch {} 索引初始化成功", indexName);
        return new MeiliSearchDataSyncService(client, indexName, SYNC_BATCH_SIZE);
    }

    /**
     * 美股 {@code us_stocks} 必须按主键 {@code id} 建索引，不能走 {@code initializeIndex()}。
     * 采集写库后触发同步时若启动阶段尚未建索引，这里会补一次初始化。
     */
    private synchronized void initializeUsStocksIndex() {
        if (usStockSyncService != null) {
            return;
        }
        try {
            Client client = meiliClientProvider.getClient();
            MeiliSearchIndexManager usStockIndexManager = new MeiliSearchIndexManager(
                    client,
                    US_STOCK_INDEX,
                    new String[]{"name", "ticker", "ts_code", "symbol"},
                    new String[]{"exchange_code", "asset_type", "is_active"},
                    new String[]{"name", "ts_code"});
            if (!usStockIndexManager.initializeIndexWithPrimaryKey("id")) {
                log.error("MeiliSearch {} 索引初始化失败", US_STOCK_INDEX);
                return;
            }
            log.info("MeiliSearch {} 索引初始化成功", US_STOCK_INDEX);
            usStockSyncService = new MeiliSearchDataSyncService(client, US_STOCK_INDEX, SYNC_BATCH_SIZE);
        } catch (Exception e) {
            log.error("初始化 MeiliSearch {} 索引失败: {}", US_STOCK_INDEX, e.getMessage(), e);
        }
    }

    /**
     * 预检 Tiingo 六张新表是否存在。缺表只记录日志，不影响境内三个索引。
     */
    void checkTiingoTables() {
        List<String> missingTables = new ArrayList<>();
        try {
            for (String table : TIINGO_TABLES) {
                // 表名来自上面的常量数组，不拼接外部输入
                String existingTable = jdbcTemplate.queryForObject(
                        "SELECT to_regclass('" + table + "')", String.class);
                if (existingTable == null) {
                    missingTables.add(table);
                }
            }
        } catch (Exception e) {
            log.warn("Tiingo 表存在性预检失败，跳过 Tiingo 相关同步: {}", e.getMessage());
            return;
        }
        if (missingTables.isEmpty()) {
            log.info("Tiingo 六张新表均已建表: {}", String.join(", ", TIINGO_TABLES));
        } else {
            log.info("Tiingo 表尚未建表，跳过对应同步: {}", String.join(", ", missingTables));
        }
    }

    boolean usStockInfoTableExists() {
        try {
            String existingTable = jdbcTemplate.queryForObject(
                    "SELECT to_regclass('public.alphafrog_us_stock_info')", String.class);
            return existingTable != null;
        } catch (Exception e) {
            log.warn("美股信息表存在性预检失败: {}", e.getMessage());
            return false;
        }
    }

    // ========== 全量同步触发 ==========

    void triggerStockFullSync() {
        MeiliSearchDataSyncService syncService = stockSyncService;
        if (syncService == null || syncService.isSyncing()) {
            return;
        }
        try {
            int totalCount = stockInfoDao.getStockInfoCount();
            MeiliSearchDataSyncService.FetchFunction<StockInfo> fetchFunction =
                    (offset, limit) -> stockInfoDao.getAllStockInfo(offset, limit);
            syncService.asyncFullSync(fetchFunction,
                            OnExchangeMeiliSyncCoordinator::convertStockToMeiliDocument, totalCount)
                    .thenAccept(result -> logSyncResult(STOCK_INDEX, result));
        } catch (Exception e) {
            log.error("[{}] 触发全量同步失败: {}", STOCK_INDEX, e.getMessage(), e);
        }
    }

    void triggerIndexFullSync() {
        MeiliSearchDataSyncService syncService = indexSyncService;
        if (syncService == null || syncService.isSyncing()) {
            return;
        }
        try {
            int totalCount = indexInfoDao.getIndexInfoCount();
            MeiliSearchDataSyncService.FetchFunction<IndexInfo> fetchFunction =
                    (offset, limit) -> indexInfoDao.getAllIndexInfoWithDaily(offset, limit);
            syncService.asyncFullSync(fetchFunction,
                            OnExchangeMeiliSyncCoordinator::convertIndexToMeiliDocument, totalCount)
                    .thenAccept(result -> logSyncResult(INDEX_INDEX, result));
        } catch (Exception e) {
            log.error("[{}] 触发全量同步失败: {}", INDEX_INDEX, e.getMessage(), e);
        }
    }

    void triggerEtfFullSync() {
        MeiliSearchDataSyncService syncService = etfSyncService;
        if (syncService == null || syncService.isSyncing()) {
            return;
        }
        try {
            int totalCount = etfInfoDao.getEtfInfoCount();
            MeiliSearchDataSyncService.FetchFunction<EtfInfo> fetchFunction =
                    (offset, limit) -> etfInfoDao.getAllEtfInfo(offset, limit);
            syncService.asyncFullSync(fetchFunction,
                            OnExchangeMeiliSyncCoordinator::convertEtfToMeiliDocument, totalCount)
                    .thenAccept(result -> logSyncResult(ETF_INDEX, result));
        } catch (Exception e) {
            log.error("[{}] 触发全量同步失败: {}", ETF_INDEX, e.getMessage(), e);
        }
    }

    /**
     * 触发 {@code us_stocks} 全量同步。正在同步、Meili 未启用或索引不可用时返回 false。
     * 采集写库后的 RPC 与启动、定时任务共用本方法，内部用 {@code isSyncing()} 避免重叠。
     */
    public record SyncTriggerResult(boolean accepted, String reason) {
    }

    public boolean triggerUsStocksFullSync() {
        return triggerUsStocksFullSyncDetailed().accepted();
    }

    public SyncTriggerResult triggerUsStocksFullSyncDetailed() {
        if (!meiliClientProvider.enabled()) {
            return new SyncTriggerResult(false, "meili is not enabled");
        }
        if (usStockSyncService == null) {
            initializeUsStocksIndex();
        }
        MeiliSearchDataSyncService syncService = usStockSyncService;
        if (syncService == null) {
            return new SyncTriggerResult(false, "us_stocks index is unavailable");
        }
        if (syncService.isSyncing()) {
            return new SyncTriggerResult(false, "us_stocks sync is already running");
        }
        try {
            int totalCount = usStockInfoDao.getCount();
            MeiliSearchDataSyncService.FetchFunction<UsStockInfo> fetchFunction =
                    (offset, limit) -> usStockInfoDao.getAll(offset, limit);
            syncService.asyncFullSync(fetchFunction,
                            OnExchangeMeiliSyncCoordinator::convertUsStockToMeiliDocument, totalCount)
                    .thenAccept(result -> logSyncResult(US_STOCK_INDEX, result));
            return new SyncTriggerResult(true, "");
        } catch (Exception e) {
            log.error("[{}] 触发全量同步失败: {}", US_STOCK_INDEX, e.getMessage(), e);
            String message = e.getMessage() == null ? "us_stocks sync failed" : e.getMessage();
            return new SyncTriggerResult(false, message);
        }
    }

    private void logSyncResult(String indexName, MeiliSearchDataSyncService.SyncResult result) {
        if (result.isSuccess()) {
            log.info("[{}] MeiliSearch 同步完成: {}", indexName, result.getMessage());
        } else {
            log.error("[{}] MeiliSearch 同步失败: {}", indexName, result.getErrorMessage());
        }
    }

    @Scheduled(cron = "${advanced.meili-sync-cron:0 0 3 * * ?}")
    public void scheduledStockFullSync() {
        if (!isScheduledSyncEnabled()) {
            return;
        }
        log.info("[{}] 定时同步任务触发", STOCK_INDEX);
        triggerStockFullSync();
    }

    @Scheduled(cron = "${advanced.meili-sync-cron-indices:0 30 3 * * ?}")
    public void scheduledIndexFullSync() {
        if (!isScheduledSyncEnabled()) {
            return;
        }
        log.info("[{}] 定时同步任务触发", INDEX_INDEX);
        triggerIndexFullSync();
    }

    @Scheduled(cron = "${advanced.meili-sync-cron-etfs:0 45 3 * * ?}")
    public void scheduledEtfFullSync() {
        if (!isScheduledSyncEnabled()) {
            return;
        }
        log.info("[{}] 定时同步任务触发", ETF_INDEX);
        triggerEtfFullSync();
    }

    @Scheduled(cron = "${advanced.meili-sync-cron-us-stocks:0 15 3 * * ?}")
    public void scheduledUsStocksFullSync() {
        if (!isScheduledSyncEnabled()) {
            return;
        }
        log.info("[{}] 定时同步任务触发", US_STOCK_INDEX);
        triggerUsStocksFullSync();
    }

    private boolean isScheduledSyncEnabled() {
        return meiliClientProvider.enabled() && meiliClientProvider.autoSyncEnabled();
    }

    void setUsStockSyncService(MeiliSearchDataSyncService usStockSyncService) {
        this.usStockSyncService = usStockSyncService;
    }

    // ========== 文档转换（字段与旧实现一致，新增 id 并保留原始 ts_code） ==========

    static Map<String, Object> convertStockToMeiliDocument(StockInfo stock) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliId("stock", stock.getTsCode()));
        doc.put("ts_code", stock.getTsCode());
        doc.put("symbol", stock.getSymbol());
        doc.put("name", stock.getName());
        doc.put("full_name", stock.getFullName());
        doc.put("en_name", stock.getEnName());
        doc.put("area", stock.getArea());
        doc.put("industry", stock.getIndustry());
        doc.put("market", stock.getMarket());
        doc.put("exchange", stock.getExchange());
        doc.put("cnspell", stock.getCnspell());
        return doc;
    }

    static Map<String, Object> convertIndexToMeiliDocument(IndexInfo index) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliId("index", index.getTsCode()));
        doc.put("ts_code", index.getTsCode());
        doc.put("name", index.getName());
        doc.put("full_name", index.getFullName());
        doc.put("market", index.getMarket());
        doc.put("publisher", index.getPublisher());
        doc.put("index_type", index.getIndexType());
        doc.put("category", index.getCategory());
        doc.put("has_daily", resolveHasDaily(index));
        return doc;
    }

    static Map<String, Object> convertEtfToMeiliDocument(EtfInfo etf) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliId("etf", etf.getTsCode()));
        doc.put("ts_code", etf.getTsCode());
        doc.put("name", etf.getName());
        doc.put("full_name", etf.getFullName());
        doc.put("exchange", etf.getExchange());
        doc.put("etf_type", etf.getEtfType());
        doc.put("index_code", etf.getIndexCode());
        doc.put("index_name", etf.getIndexName());
        doc.put("mgr_name", etf.getMgrName());
        doc.put("list_status", etf.getListStatus());
        return doc;
    }

    /**
     * 美股文档主键只用 {@code toMeiliDotId}：{@code BRK-A.US} → {@code BRK-A__DOT__US}，
     * 不加 {@code us_stock_} 前缀；原始 {@code ts_code} 作为普通属性保留。
     */
    static Map<String, Object> convertUsStockToMeiliDocument(UsStockInfo stock) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliDotId(stock.getTsCode()));
        doc.put("ts_code", stock.getTsCode());
        doc.put("ticker", stock.getTicker());
        doc.put("symbol", stock.getTicker());
        doc.put("name", stock.getName());
        doc.put("exchange_code", stock.getExchangeCode());
        doc.put("asset_type", stock.getAssetType());
        doc.put("is_active", stock.getIsActive());
        doc.put("price_currency", stock.getPriceCurrency());
        doc.put("description", stock.getDescription());
        return doc;
    }

    private static int resolveHasDaily(IndexInfo index) {
        Integer hasDaily = index.getHasDaily();
        return hasDaily != null && hasDaily > 0 ? 1 : 0;
    }
}

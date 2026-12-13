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
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;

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
 * - 三个索引的字段配置、文档字段与旧实现保持一致，差异只在文档主键：
 *   新增 id 字段（{@code stock_000001__DOT__SZ}），同时保留原始 ts_code。
 *
 * Tiingo 六张新表本轮不建表，这里只做启动预检；缺表时仅记录日志，不影响境内三个索引。
 */
@Slf4j
@Component
public class OnExchangeMeiliSyncCoordinator {

    static final String STOCK_INDEX = "stocks";
    static final String INDEX_INDEX = "indices";
    static final String ETF_INDEX = "etfs";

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
    private final JdbcTemplate jdbcTemplate;

    private volatile MeiliSearchDataSyncService stockSyncService;
    private volatile MeiliSearchDataSyncService indexSyncService;
    private volatile MeiliSearchDataSyncService etfSyncService;

    public OnExchangeMeiliSyncCoordinator(MeiliClientProvider meiliClientProvider,
                                          StockInfoDao stockInfoDao,
                                          IndexInfoDao indexInfoDao,
                                          EtfInfoDao etfInfoDao,
                                          JdbcTemplate jdbcTemplate) {
        this.meiliClientProvider = meiliClientProvider;
        this.stockInfoDao = stockInfoDao;
        this.indexInfoDao = indexInfoDao;
        this.etfInfoDao = etfInfoDao;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 应用就绪后初始化三个索引，并在开启自动同步时触发全量同步。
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
        if (!meiliClientProvider.autoSyncEnabled()) {
            log.info("MeiliSearch 自动同步已禁用，跳过启动全量同步");
            return;
        }
        triggerStockFullSync();
        triggerIndexFullSync();
        triggerEtfFullSync();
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
     * 初始化单个索引；成功时创建对应的同步服务，失败返回 null。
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
     * 预检 Tiingo 六张新表是否存在。
     * 本轮不执行 Tiingo 同步，缺表只记录日志；建表与抓取写入属于需求 10。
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
            log.info("Tiingo 表尚未建表，跳过对应同步（本轮不执行 Tiingo 抓取与同步）: {}",
                    String.join(", ", missingTables));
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

    private boolean isScheduledSyncEnabled() {
        return meiliClientProvider.enabled() && meiliClientProvider.autoSyncEnabled();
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

    private static int resolveHasDaily(IndexInfo index) {
        Integer hasDaily = index.getHasDaily();
        return hasDaily != null && hasDaily > 0 ? 1 : 0;
    }
}

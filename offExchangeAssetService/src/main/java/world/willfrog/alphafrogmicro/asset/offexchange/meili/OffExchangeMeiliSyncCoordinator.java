package world.willfrog.alphafrogmicro.asset.offexchange.meili;

import com.meilisearch.sdk.Client;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.component.MeiliSearchDataSyncService;
import world.willfrog.alphafrogmicro.common.component.MeiliSearchIndexManager;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 场外资产服务的 MeiliSearch 启动同步与定时同步协调器。
 *
 * 旧基金服务在 {@code DomesticFundServiceImpl} 的 {@code @PostConstruct} 里建客户端、建索引、
 * 触发全量同步；合并后只保留这一份：
 * - 用 {@link OffExchangeMeiliClientProvider} 取唯一的客户端；
 * - 监听 {@link ApplicationReadyEvent}（Spring 与 MyBatis 完全就绪后）再初始化索引与同步；
 * - {@code funds} 索引的字段配置与旧实现一致，差异只在文档主键：
 *   新增 id 字段（{@code fund_000001__DOT__OF}），同时保留原始 ts_code；
 * - {@code us_funds} 索引主键为 {@code id}（{@code VFIAX.US} → {@code VFIAX__DOT__US}），
 *   启动时两张美国共同基金表都存在才初始化并同步；采集写库后可通过
 *   {@link #triggerUsFundsFullSync()} 再触发全量同步。
 */
@Slf4j
@Component
public class OffExchangeMeiliSyncCoordinator {

    static final String FUND_INDEX = "funds";
    static final String US_FUND_INDEX = "us_funds";

    private static final int SYNC_BATCH_SIZE = 500;

    /** Tiingo 美国共同基金两张表 */
    private static final String[] US_FUND_TABLES = {
            "public.alphafrog_us_fund_info",
            "public.alphafrog_us_fund_nav"
    };

    private final OffExchangeMeiliClientProvider meiliClientProvider;
    private final FundInfoDao fundInfoDao;
    private final UsFundInfoDao usFundInfoDao;
    private final JdbcTemplate jdbcTemplate;

    private volatile MeiliSearchIndexManager fundIndexManager;
    private volatile MeiliSearchDataSyncService fundSyncService;
    volatile MeiliSearchDataSyncService usFundSyncService;

    public OffExchangeMeiliSyncCoordinator(OffExchangeMeiliClientProvider meiliClientProvider,
                                           FundInfoDao fundInfoDao,
                                           UsFundInfoDao usFundInfoDao,
                                           JdbcTemplate jdbcTemplate) {
        this.meiliClientProvider = meiliClientProvider;
        this.fundInfoDao = fundInfoDao;
        this.usFundInfoDao = usFundInfoDao;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 应用就绪后初始化 funds 索引；美国共同基金两张表都存在时再初始化 us_funds。
     * 索引初始化、同步触发各自 try/catch 隔离，失败不影响服务启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!meiliClientProvider.enabled()) {
            log.info("MeiliSearch 已禁用，跳过场外资产索引初始化与同步");
            return;
        }
        boolean usFundTablesReady = checkUsFundTables();
        boolean fundsIndexReady = initializeIndex();
        boolean usFundsIndexReady = usFundTablesReady && initializeUsFundsIndex();
        if (!meiliClientProvider.autoSyncEnabled()) {
            log.info("MeiliSearch 自动同步已禁用，跳过启动全量同步");
            return;
        }
        if (fundsIndexReady) {
            triggerFullSync();
        }
        if (usFundsIndexReady) {
            triggerUsFundsFullSync();
        }
    }

    /**
     * 初始化 funds 索引；成功时创建同步服务。
     *
     * @return true 表示索引可用
     */
    private boolean initializeIndex() {
        try {
            Client client = meiliClientProvider.getClient();
            MeiliSearchIndexManager indexManager = new MeiliSearchIndexManager(
                    client,
                    FUND_INDEX,
                    new String[]{"name", "ts_code", "management", "fund_type"},
                    new String[]{"fund_type", "market"},
                    new String[]{"name", "ts_code"});
            fundIndexManager = indexManager;
            if (!indexManager.initializeIndex()) {
                log.error("MeiliSearch {} 索引初始化失败", FUND_INDEX);
                return false;
            }
            log.info("MeiliSearch {} 索引初始化成功", FUND_INDEX);
            fundSyncService = new MeiliSearchDataSyncService(client, FUND_INDEX, SYNC_BATCH_SIZE);
            return true;
        } catch (Exception e) {
            log.error("初始化 MeiliSearch {} 索引失败: {}", FUND_INDEX, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 按主键 id 初始化 us_funds 索引。美国基金文档 ID 不能走 funds 那套 ts_code 主键。
     *
     * @return true 表示索引可用
     */
    boolean initializeUsFundsIndex() {
        if (usFundSyncService != null) {
            return true;
        }
        try {
            Client client = meiliClientProvider.getClient();
            MeiliSearchIndexManager indexManager = new MeiliSearchIndexManager(
                    client,
                    US_FUND_INDEX,
                    new String[]{"ts_code", "ticker", "name", "exchange_code", "asset_type"},
                    new String[]{"asset_type", "exchange_code"},
                    new String[]{"name", "ts_code"});
            if (!indexManager.initializeIndexWithPrimaryKey("id")) {
                log.error("MeiliSearch {} 索引初始化失败", US_FUND_INDEX);
                return false;
            }
            log.info("MeiliSearch {} 索引初始化成功", US_FUND_INDEX);
            usFundSyncService = new MeiliSearchDataSyncService(client, US_FUND_INDEX, SYNC_BATCH_SIZE);
            return true;
        } catch (Exception e) {
            log.error("初始化 MeiliSearch {} 索引失败: {}", US_FUND_INDEX, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 预检美国共同基金两张表是否存在。缺表只记录日志，不初始化 us_funds。
     *
     * @return 两张表都存在时返回 true
     */
    boolean checkUsFundTables() {
        List<String> missingTables = new ArrayList<>();
        try {
            for (String table : US_FUND_TABLES) {
                // 表名来自上面的常量数组，不拼接外部输入
                String existingTable = jdbcTemplate.queryForObject(
                        "SELECT to_regclass('" + table + "')", String.class);
                if (existingTable == null) {
                    missingTables.add(table);
                }
            }
        } catch (Exception e) {
            log.warn("美国共同基金表存在性预检失败，跳过美国基金同步: {}", e.getMessage());
            return false;
        }
        if (missingTables.isEmpty()) {
            log.info("Tiingo 美国共同基金两张表均已建表: {}", String.join(", ", US_FUND_TABLES));
            return true;
        }
        log.info("Tiingo 美国共同基金表尚未建表，跳过美国基金索引初始化与同步: {}",
                String.join(", ", missingTables));
        return false;
    }

    /**
     * 触发 funds 索引全量同步。
     */
    void triggerFullSync() {
        MeiliSearchDataSyncService syncService = fundSyncService;
        if (syncService == null || syncService.isSyncing()) {
            return;
        }
        try {
            int totalCount = fundInfoDao.getFundInfoCount();
            MeiliSearchDataSyncService.FetchFunction<FundInfo> fetchFunction =
                    (offset, limit) -> fundInfoDao.getAllFundInfo(offset, limit);
            syncService.asyncFullSync(fetchFunction,
                            OffExchangeMeiliSyncCoordinator::convertToMeiliDocument, totalCount)
                    .thenAccept(result -> {
                        if (result.isSuccess()) {
                            log.info("[{}] MeiliSearch 同步完成: {}", FUND_INDEX, result.getMessage());
                        } else {
                            log.error("[{}] MeiliSearch 同步失败: {}", FUND_INDEX, result.getErrorMessage());
                        }
                    });
        } catch (Exception e) {
            log.error("[{}] 触发全量同步失败: {}", FUND_INDEX, e.getMessage(), e);
        }
    }

    /**
     * 触发 us_funds 全量同步。正在同步时 accepted=false，不重复提交。
     * 采集写库后可再次调用；启动时若尚未建表，这里会补做索引初始化。
     */
    public TriggerResult triggerUsFundsFullSync() {
        if (!meiliClientProvider.enabled()) {
            return TriggerResult.rejected("MeiliSearch 已禁用");
        }
        if (!initializeUsFundsIndex()) {
            return TriggerResult.rejected("us_funds 索引未初始化");
        }
        MeiliSearchDataSyncService syncService = usFundSyncService;
        if (syncService == null) {
            return TriggerResult.rejected("us_funds 索引未初始化");
        }
        if (syncService.isSyncing()) {
            return TriggerResult.rejected("同步任务已在进行中");
        }
        try {
            startUsFundsFullSync(syncService);
            return TriggerResult.ok();
        } catch (Exception e) {
            log.error("[{}] 触发全量同步失败: {}", US_FUND_INDEX, e.getMessage(), e);
            String message = e.getMessage() == null ? "触发全量同步失败" : e.getMessage();
            return TriggerResult.rejected(message);
        }
    }

    private void startUsFundsFullSync(MeiliSearchDataSyncService syncService) {
        int totalCount = usFundInfoDao.getCount();
        MeiliSearchDataSyncService.FetchFunction<UsFundInfo> fetchFunction =
                (offset, limit) -> usFundInfoDao.getAll(offset, limit);
        syncService.asyncFullSync(fetchFunction,
                        OffExchangeMeiliSyncCoordinator::convertUsFundToMeiliDocument, totalCount)
                .thenAccept(result -> {
                    if (result.isSuccess()) {
                        log.info("[{}] MeiliSearch 同步完成: {}", US_FUND_INDEX, result.getMessage());
                    } else {
                        log.error("[{}] MeiliSearch 同步失败: {}", US_FUND_INDEX, result.getErrorMessage());
                    }
                });
    }

    /**
     * 定时全量同步（每天凌晨 4:00）。境内 funds 与美国 us_funds 共用这一次触发。
     */
    @Scheduled(cron = "${advanced.meili-sync-cron-funds:0 0 4 * * ?}")
    public void scheduledFullSync() {
        if (!meiliClientProvider.enabled() || !meiliClientProvider.autoSyncEnabled()) {
            return;
        }
        log.info("[{}] 定时同步任务触发", FUND_INDEX);
        triggerFullSync();
        log.info("[{}] 定时同步任务触发", US_FUND_INDEX);
        triggerUsFundsFullSync();
    }

    /**
     * 将 FundInfo 转换为 MeiliSearch 文档。
     * 字段与旧实现一致，另外新增文档主键 id，ts_code 保留原始值（如 000001.OF）。
     */
    static Map<String, Object> convertToMeiliDocument(FundInfo fund) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliId("fund", fund.getTsCode()));
        doc.put("ts_code", fund.getTsCode());
        doc.put("name", fund.getName());
        doc.put("management", fund.getManagement());
        doc.put("fund_type", fund.getFundType());
        doc.put("market", fund.getMarket());
        doc.put("benchmark", fund.getBenchmark());
        return doc;
    }

    /**
     * 将美国共同基金档案转为 us_funds 文档。
     * 主键是 {@code toMeiliDotId(tsCode)}，例如 {@code VFIAX.US} → {@code VFIAX__DOT__US}，不加 us_fund_ 前缀。
     */
    static Map<String, Object> convertUsFundToMeiliDocument(UsFundInfo fund) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliDotId(fund.getTsCode()));
        doc.put("ts_code", fund.getTsCode());
        doc.put("ticker", fund.getTicker());
        doc.put("name", fund.getName());
        doc.put("exchange_code", fund.getExchangeCode());
        doc.put("asset_type", fund.getAssetType());
        return doc;
    }

    MeiliSearchIndexManager getFundIndexManager() {
        return fundIndexManager;
    }

    /**
     * us_funds 同步触发结果，给 Dubbo 实现映射 {@code accepted}/{@code reason}。
     */
    public static final class TriggerResult {
        private final boolean accepted;
        private final String reason;

        private TriggerResult(boolean accepted, String reason) {
            this.accepted = accepted;
            this.reason = reason == null ? "" : reason;
        }

        public static TriggerResult ok() {
            return new TriggerResult(true, "");
        }

        public static TriggerResult rejected(String reason) {
            return new TriggerResult(false, reason);
        }

        public boolean isAccepted() {
            return accepted;
        }

        public String reason() {
            return reason;
        }
    }
}

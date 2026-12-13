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
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;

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
 *   新增 id 字段（{@code fund_000001__DOT__OF}），同时保留原始 ts_code。
 *
 * Tiingo 美国共同基金两张新表本轮不建表，这里只做启动预检；缺表时仅记录日志，
 * 不执行美国基金同步，也不影响境内基金索引。
 */
@Slf4j
@Component
public class OffExchangeMeiliSyncCoordinator {

    static final String FUND_INDEX = "funds";

    private static final int SYNC_BATCH_SIZE = 500;

    /** Tiingo 新增的美国共同基金两张表 */
    private static final String[] US_FUND_TABLES = {
            "public.alphafrog_us_fund_info",
            "public.alphafrog_us_fund_nav"
    };

    private final OffExchangeMeiliClientProvider meiliClientProvider;
    private final FundInfoDao fundInfoDao;
    private final JdbcTemplate jdbcTemplate;

    private volatile MeiliSearchIndexManager fundIndexManager;
    private volatile MeiliSearchDataSyncService fundSyncService;

    public OffExchangeMeiliSyncCoordinator(OffExchangeMeiliClientProvider meiliClientProvider,
                                           FundInfoDao fundInfoDao,
                                           JdbcTemplate jdbcTemplate) {
        this.meiliClientProvider = meiliClientProvider;
        this.fundInfoDao = fundInfoDao;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 应用就绪后初始化 funds 索引，并在开启自动同步时触发全量同步。
     * 索引初始化、同步触发各自 try/catch 隔离，失败不影响服务启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!meiliClientProvider.enabled()) {
            log.info("MeiliSearch 已禁用，跳过场外资产索引初始化与同步");
            return;
        }
        checkUsFundTables();
        if (!initializeIndex()) {
            return;
        }
        if (!meiliClientProvider.autoSyncEnabled()) {
            log.info("MeiliSearch 自动同步已禁用，跳过启动全量同步");
            return;
        }
        triggerFullSync();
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
     * 预检 Tiingo 美国共同基金两张新表是否存在。
     * 本轮不执行美国基金同步，缺表只记录日志；建表与抓取写入属于需求 10。
     */
    void checkUsFundTables() {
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
            return;
        }
        if (missingTables.isEmpty()) {
            log.info("Tiingo 美国共同基金两张表均已建表: {}", String.join(", ", US_FUND_TABLES));
        } else {
            log.info("Tiingo 美国共同基金表尚未建表，跳过美国基金同步（本轮不执行 Tiingo 抓取与同步）: {}",
                    String.join(", ", missingTables));
        }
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
     * 定时全量同步（每天凌晨 4:00），开关判断与旧实现一致。
     */
    @Scheduled(cron = "${advanced.meili-sync-cron-funds:0 0 4 * * ?}")
    public void scheduledFullSync() {
        if (!meiliClientProvider.enabled() || !meiliClientProvider.autoSyncEnabled()) {
            return;
        }
        log.info("[{}] 定时同步任务触发", FUND_INDEX);
        triggerFullSync();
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

    MeiliSearchIndexManager getFundIndexManager() {
        return fundIndexManager;
    }
}

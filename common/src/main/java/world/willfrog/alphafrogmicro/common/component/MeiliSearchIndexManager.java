package world.willfrog.alphafrogmicro.common.component;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.model.IndexesQuery;
import com.meilisearch.sdk.model.Results;
import com.meilisearch.sdk.model.Settings;
import com.meilisearch.sdk.model.TaskInfo;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;

/**
 * MeiliSearch 索引管理器
 * 负责索引的创建、配置和检查
 *
 * 新服务的文档主键使用 `id` 字段（只包含字母、数字、连字符和下划线），
 * 原始 ts_code（可能带点号）作为普通属性保留，避免把带点号的代码直接用作文档 ID。
 * 四个旧服务仍按老格式写入（文档没有 id），所以「不存在就创建」保持旧主键 ts_code，
 * 由新服务在数据拉取成功后调用 {@link #ensurePrimaryKey(String)} 迁移到 id。
 */
@Slf4j
public class MeiliSearchIndexManager {

    /**
     * 新服务使用的文档主键字段。
     * MeiliSearch 的文档 ID 不能包含 '.'，因此主键字段不能是 ts_code。
     */
    public static final String DEFAULT_PRIMARY_KEY = "id";

    /** 需求 09 之前四个旧服务建索引时使用的主键；旧服务回滚或新环境仍然依赖它 */
    private static final String LEGACY_PRIMARY_KEY = "ts_code";

    /** 重建索引时等待 MeiliSearch 任务完成的超时时间（毫秒） */
    private static final long REBUILD_TASK_TIMEOUT_MS = 60_000L;

    /** 重建索引时轮询 MeiliSearch 任务的间隔（毫秒） */
    private static final long REBUILD_TASK_POLL_INTERVAL_MS = 100L;

    private final Client meiliClient;
    private final String indexName;
    private final String[] searchableAttributes;
    private final String[] filterableAttributes;
    private final String[] sortableAttributes;

    /**
     * 创建索引管理器
     *
     * @param meiliClient          MeiliSearch 客户端
     * @param indexName            索引名称
     * @param searchableAttributes 可搜索字段（按优先级排序）
     * @param filterableAttributes 可过滤字段
     * @param sortableAttributes   可排序字段
     */
    public MeiliSearchIndexManager(Client meiliClient, String indexName,
                                   String[] searchableAttributes,
                                   String[] filterableAttributes,
                                   String[] sortableAttributes) {
        this.meiliClient = meiliClient;
        this.indexName = indexName;
        this.searchableAttributes = searchableAttributes != null ? searchableAttributes : new String[0];
        this.filterableAttributes = filterableAttributes != null ? filterableAttributes : new String[0];
        this.sortableAttributes = sortableAttributes != null ? sortableAttributes : new String[0];
    }

    /**
     * 检查索引是否存在
     */
    public boolean indexExists() {
        try {
            IndexesQuery query = new IndexesQuery();
            Results<Index> indexes = meiliClient.getIndexes(query);
            if (indexes != null && indexes.getResults() != null) {
                for (Index idx : indexes.getResults()) {
                    if (indexName.equals(idx.getUid())) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            log.warn("检查索引 {} 存在性时出错: {}", indexName, e.getMessage());
            return false;
        }
    }

    /**
     * 创建索引（如果不存在），沿用需求 09 之前的 ts_code 主键。
     *
     * 四个旧服务在回滚或全新环境里仍会走本方法，它们的文档没有 id 字段；
     * 如果这里建成 id 主键，旧文档会被 MeiliSearch 拒绝写入。
     * 新服务不用本方法做迁移：它在数据成功拉取后调用 {@link #ensurePrimaryKey(String)}。
     *
     * @return true 表示创建成功或已存在
     */
    public boolean createIndexIfNotExists() {
        if (indexExists()) {
            log.info("MeiliSearch 索引 {} 已存在，跳过创建", indexName);
            return true;
        }
        return createIndex(LEGACY_PRIMARY_KEY);
    }

    /**
     * 创建索引并等待其可用。
     *
     * @param primaryKey 文档主键字段
     * @return true 表示创建成功
     */
    private boolean createIndex(String primaryKey) {
        try {
            log.info("正在创建 MeiliSearch 索引: {}（主键: {}）", indexName, primaryKey);
            TaskInfo task = meiliClient.createIndex(indexName, primaryKey);

            // 等待索引创建完成；任务等待失败时再轮询确认，保持原有容错风格
            try {
                meiliClient.waitForTask(task.getTaskUid());
            } catch (Exception e) {
                log.warn("等待索引 {} 创建任务完成时出错，改为轮询确认: {}", indexName, e.getMessage());
            }

            // 等待索引创建完成
            int maxRetries = 10;
            int retry = 0;
            while (!indexExists() && retry < maxRetries) {
                Thread.sleep(100);
                retry++;
            }

            if (!indexExists()) {
                log.error("索引 {} 创建后未能确认存在", indexName);
                return false;
            }

            log.info("MeiliSearch 索引 {} 创建成功", indexName);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("创建 MeiliSearch 索引 {} 被中断: {}", indexName, e.getMessage());
            return false;
        } catch (Exception e) {
            log.error("创建 MeiliSearch 索引 {} 失败: {}", indexName, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 读取索引当前的文档主键字段。
     *
     * @return 主键字段名；索引不存在时返回 null
     * @throws IllegalStateException 读取失败（例如 MeiliSearch 不可用）
     */
    public String getPrimaryKey() {
        try {
            if (!indexExists()) {
                return null;
            }
            Index index = meiliClient.getIndex(indexName);
            return index.getPrimaryKey();
        } catch (Exception e) {
            throw new IllegalStateException(
                    "读取 MeiliSearch 索引 " + indexName + " 主键失败: " + e.getMessage(), e);
        }
    }

    /**
     * 确保索引的文档主键为期望值。
     *
     * 如果索引不存在，按期望主键创建；如果已存在但主键不一致，删除索引并按期望主键重建。
     * 重建前会尽量保存原有索引设置（可搜索/可过滤/可排序字段等），重建后恢复。
     *
     * 该方法只应在“数据已经成功拉取并校验非空”之后调用，避免在旧服务的启动路径上触发删索引。
     *
     * @param expectedPrimaryKey 期望的文档主键字段
     * @return true 表示创建或重建了索引；false 表示主键已经符合期望，无需改动
     * @throws IllegalArgumentException 期望主键为空
     * @throws IllegalStateException    创建/重建失败
     */
    public boolean ensurePrimaryKey(String expectedPrimaryKey) {
        if (expectedPrimaryKey == null || expectedPrimaryKey.isBlank()) {
            throw new IllegalArgumentException("expectedPrimaryKey 不能为空");
        }

        try {
            if (!indexExists()) {
                log.warn("索引 {} 不存在，按主键 {} 创建", indexName, expectedPrimaryKey);
                if (!createIndex(expectedPrimaryKey)) {
                    throw new IllegalStateException("索引 " + indexName + " 创建失败");
                }
                configureIndex();
                verifyPrimaryKey(expectedPrimaryKey);
                return true;
            }

            String currentPrimaryKey = meiliClient.getIndex(indexName).getPrimaryKey();
            if (expectedPrimaryKey.equals(currentPrimaryKey)) {
                log.info("MeiliSearch 索引 {} 主键已是 {}，无需重建", indexName, expectedPrimaryKey);
                return false;
            }

            log.warn("MeiliSearch 索引 {} 当前主键为 {}，与期望值 {} 不一致，删除并按新主键重建",
                    indexName, currentPrimaryKey, expectedPrimaryKey);

            Index oldIndex = meiliClient.index(indexName);
            Settings previousSettings = null;
            try {
                previousSettings = oldIndex.getSettings();
            } catch (Exception e) {
                log.warn("重建前读取索引 {} 的设置失败，重建后将使用默认设置: {}", indexName, e.getMessage());
            }

            TaskInfo deleteTask = meiliClient.deleteIndex(indexName);
            oldIndex.waitForTask(deleteTask.getTaskUid(),
                    (int) REBUILD_TASK_TIMEOUT_MS, (int) REBUILD_TASK_POLL_INTERVAL_MS);

            TaskInfo createTask = meiliClient.createIndex(indexName, expectedPrimaryKey);
            Index newIndex = meiliClient.index(indexName);
            newIndex.waitForTask(createTask.getTaskUid(),
                    (int) REBUILD_TASK_TIMEOUT_MS, (int) REBUILD_TASK_POLL_INTERVAL_MS);

            if (previousSettings != null) {
                try {
                    TaskInfo settingsTask = newIndex.updateSettings(previousSettings);
                    newIndex.waitForTask(settingsTask.getTaskUid(),
                            (int) REBUILD_TASK_TIMEOUT_MS, (int) REBUILD_TASK_POLL_INTERVAL_MS);
                } catch (Exception e) {
                    log.warn("索引 {} 重建后恢复原有设置失败，请检查可搜索/可过滤字段配置: {}",
                            indexName, e.getMessage());
                }
            }

            // MeiliSearch 的 waitForTask 只保证任务结束，任务本身 FAILED 也不会抛异常；
            // 必须回读主键确认变更真的生效，否则后续写入会全部失败。
            verifyPrimaryKey(expectedPrimaryKey);

            log.info("MeiliSearch 索引 {} 已按主键 {} 重建完成", indexName, expectedPrimaryKey);
            return true;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "确保 MeiliSearch 索引 " + indexName + " 主键为 " + expectedPrimaryKey
                            + " 失败: " + e.getMessage(), e);
        }
    }

    /**
     * 创建/重建后重新读取索引主键，确认 MeiliSearch 真的执行了预期变更。
     *
     * MeiliSearch 的 waitForTask 只保证任务结束，任务状态为 FAILED 时也不会抛异常，
     * 因此只有回读主键与期望值一致，才能认为索引已经可以接受新格式文档的写入。
     *
     * @throws IllegalStateException 回读结果与期望值不一致
     */
    private void verifyPrimaryKey(String expectedPrimaryKey) {
        String actualPrimaryKey = meiliClient.getIndex(indexName).getPrimaryKey();
        if (!expectedPrimaryKey.equals(actualPrimaryKey)) {
            throw new IllegalStateException("索引 " + indexName + " 当前主键为 " + actualPrimaryKey
                    + "，与期望值 " + expectedPrimaryKey + " 不一致");
        }
    }

    /**
     * 配置索引设置
     */
    public boolean configureIndex() {
        try {
            Index index = meiliClient.index(indexName);
            Settings settings = new Settings();

            // 设置可搜索字段
            if (searchableAttributes.length > 0) {
                settings.setSearchableAttributes(searchableAttributes);
            }

            // 设置可过滤字段
            if (filterableAttributes.length > 0) {
                settings.setFilterableAttributes(filterableAttributes);
            }

            // 设置可排序字段
            if (sortableAttributes.length > 0) {
                settings.setSortableAttributes(sortableAttributes);
            }

            // 设置排名规则（默认 + 相关性优化）
            settings.setRankingRules(new String[]{
                "words",
                "typo",
                "proximity",
                "attribute",
                "sort",
                "exactness"
            });

            index.updateSettings(settings);
            log.info("MeiliSearch 索引 {} 配置更新成功", indexName);
            return true;
        } catch (Exception e) {
            log.error("配置 MeiliSearch 索引 {} 失败: {}", indexName, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 初始化索引（创建 + 配置）
     */
    public boolean initializeIndex() {
        if (!createIndexIfNotExists()) {
            return false;
        }
        return configureIndex();
    }

    /**
     * 按指定主键创建或对齐索引，再写入可搜索/可过滤/可排序字段。
     * 美股 {@code us_stocks} 与美国基金 {@code us_funds} 必须走这里，主键固定为 {@code id}，
     * 不能走 {@link #initializeIndex()}（默认 {@code ts_code} 主键）。
     */
    public boolean initializeIndexWithPrimaryKey(String primaryKey) {
        ensurePrimaryKey(primaryKey);
        return configureIndex();
    }

    /**
     * 获取索引统计信息
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new HashMap<>();
        try {
            if (!indexExists()) {
                stats.put("exists", false);
                stats.put("documentCount", 0);
                return stats;
            }

            Index index = meiliClient.index(indexName);
            stats.put("exists", true);
            stats.put("documentCount", index.getStats().getNumberOfDocuments());
            return stats;
        } catch (Exception e) {
            log.warn("获取索引 {} 统计信息失败: {}", indexName, e.getMessage());
            stats.put("exists", false);
            stats.put("error", e.getMessage());
            return stats;
        }
    }

    public String getIndexName() {
        return indexName;
    }
}

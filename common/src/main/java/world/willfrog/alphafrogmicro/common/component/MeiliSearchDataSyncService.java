package world.willfrog.alphafrogmicro.common.component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.model.DocumentsQuery;
import com.meilisearch.sdk.model.TaskInfo;
import com.meilisearch.sdk.model.TaskStatus;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * MeiliSearch 数据同步服务
 * 负责将数据库数据批量导入到 MeiliSearch
 *
 * 支持：
 * 1. 异步全量同步（服务启动时触发）
 * 2. 定时增量/全量同步
 * 3. 同步状态监控
 *
 * 文档 ID 规则：MeiliSearch 的文档 ID 只能包含字母、数字、连字符和下划线，也不能可靠地反推带下划线或连字符的代码。
 * 因此新格式文档使用 `id` 作为主键（assetPrefix + "_" + 编码后的 ts_code：点号换成 "__DOT__"，
 * 其余非法字符换成 "__u" + 十六进制码点 + "__"），并把原始 ts_code 作为普通属性保留，
 * 搜索时直接读取 ts_code，不再从文档 ID 反推。
 */
@Slf4j
public class MeiliSearchDataSyncService {

    /**
     * 旧的单参数编码方法，保留给四个旧服务编译使用。
     *
     * @deprecated 该编码把 '.' 替换为 '_'，无法区分原本的下划线，也无法可靠还原；
     * 新代码请使用 {@link #toMeiliId(String, String)}。
     */
    @Deprecated
    public static String toMeiliId(String tsCode) {
        if (tsCode == null) return "";
        return tsCode.replace('.', '_');
    }

    /**
     * 旧的单参数解码方法，保留给四个旧服务编译使用。
     *
     * @deprecated 该解码把 '_' 全部替换为 '.'，带下划线的代码无法还原；
     * 新代码请直接读取文档里的 ts_code 属性，不再从文档 ID 反推。
     */
    @Deprecated
    public static String fromMeiliId(String meiliId) {
        if (meiliId == null) return "";
        return meiliId.replace('_', '.');
    }

    /**
     * 生成新格式的 MeiliSearch 文档 ID。
     *
     * 规则：assetPrefix + "_" + encodeTsCodeForMeiliId(tsCode)。
     * 点号换成 {@code __DOT__}，以保持已经写入索引的合法主键不变；
     * 其余不被 MeiliSearch 接受的字符换成 {@code __u} + 小写十六进制码点 + {@code __}；
     * 字母、数字、连字符、下划线原样保留。
     * 例如：stock + 000001.SZ -> stock_000001__DOT__SZ。
     *
     * @param assetPrefix 资产类型前缀，例如 stock、fund、index
     * @param tsCode      原始代码，例如 000001.SZ
     * @return 编码后的文档 ID
     */
    public static String toMeiliId(String assetPrefix, String tsCode) {
        String encodedCode = encodeTsCodeForMeiliId(tsCode);
        if (assetPrefix == null || assetPrefix.isEmpty()) {
            return encodedCode;
        }
        return assetPrefix + "_" + encodedCode;
    }

    /**
     * 美股 {@code us_stocks} 与美国基金 {@code us_funds} 文档主键：与 {@link #toMeiliId(String, String)}
     * 使用同一套编码，不加资产类型前缀。
     * 例如 {@code BRK-A.US} → {@code BRK-A__DOT__US}。
     */
    public static String toMeiliDotId(String tsCode) {
        return toMeiliId("", tsCode);
    }

    /**
     * MeiliSearch 文档主键只接受字母、数字、连字符和下划线；点号继续编码为 {@code __DOT__}，
     * 避免已经合法的现有主键变成另一份文档。
     */
    static String encodeTsCodeForMeiliId(String tsCode) {
        if (tsCode == null || tsCode.isEmpty()) {
            return "";
        }
        StringBuilder encoded = new StringBuilder(tsCode.length());
        tsCode.codePoints().forEach(codePoint -> {
            if (codePoint == '.') {
                encoded.append("__DOT__");
            } else if (isMeiliSafeChar(codePoint)) {
                encoded.appendCodePoint(codePoint);
            } else {
                encoded.append("__u");
                encoded.append(String.format("%04x", codePoint));
                encoded.append("__");
            }
        });
        return encoded.toString();
    }

    static boolean isMeiliSafeChar(int codePoint) {
        return (codePoint >= 'A' && codePoint <= 'Z')
                || (codePoint >= 'a' && codePoint <= 'z')
                || (codePoint >= '0' && codePoint <= '9')
                || codePoint == '-'
                || codePoint == '_';
    }

    static boolean isMeiliSafeDocumentId(String documentId) {
        if (documentId == null || documentId.isEmpty() || documentId.length() >= 512) {
            return false;
        }
        return documentId.codePoints().allMatch(MeiliSearchDataSyncService::isMeiliSafeChar);
    }

    private static final int DEFAULT_BATCH_SIZE = 500;
    private static final int DEFAULT_THREAD_POOL_SIZE = 2;
    private static final long BATCH_SUBMIT_INTERVAL_MS = 100; // 每批提交间隔，避免打爆 MeiliSearch

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final String indexName;
    private final int batchSize;
    private final MeiliIndexOperations indexOperations;
    private final ExecutorService executorService;

    // 同步状态
    private final AtomicBoolean isSyncing = new AtomicBoolean(false);
    private final AtomicLong lastSyncTime = new AtomicLong(0);
    private final AtomicInteger lastSyncedCount = new AtomicInteger(0);
    private volatile String lastSyncStatus = "NEVER"; // NEVER / SYNCING / SUCCESS / FAILED
    private volatile String lastErrorMessage = null;

    public MeiliSearchDataSyncService(Client meiliClient, String indexName) {
        this(meiliClient, indexName, DEFAULT_BATCH_SIZE);
    }

    public MeiliSearchDataSyncService(Client meiliClient, String indexName, int batchSize) {
        this(indexName, batchSize, new SdkMeiliIndexOperations(meiliClient, indexName));
    }

    /**
     * 包内可见构造函数，用于注入假的索引操作实现做单元测试。
     */
    MeiliSearchDataSyncService(String indexName, int batchSize, MeiliIndexOperations indexOperations) {
        if (indexOperations == null) {
            throw new IllegalArgumentException("indexOperations 不能为空");
        }
        this.indexName = indexName;
        this.batchSize = batchSize;
        this.indexOperations = indexOperations;
        this.executorService = Executors.newFixedThreadPool(DEFAULT_THREAD_POOL_SIZE, r -> {
            Thread t = new Thread(r, "meili-sync-" + indexName);
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 异步全量同步
     *
     * @param dataFetcher 数据获取函数 (offset, limit) -> 数据列表
     * @param docConverter 文档转换函数 数据 -> MeiliSearch 文档 Map
     * @param totalCount 数据总数预估（仅用于日志）
     * @return CompletableFuture 可以链式处理结果
     */
    public <T> CompletableFuture<SyncResult> asyncFullSync(
            FetchFunction<T> dataFetcher,
            Function<T, Map<String, Object>> docConverter,
            int totalCount) {

        if (isSyncing.compareAndSet(false, true)) {
            lastSyncStatus = "SYNCING";
            lastErrorMessage = null;

            return CompletableFuture.supplyAsync(() -> {
                try {
                    log.info("[{}] 开始全量同步到 MeiliSearch，预估数据量: {}", indexName, totalCount);
                    SyncResult result = doFullSync(dataFetcher, docConverter, totalCount);

                    lastSyncTime.set(System.currentTimeMillis());
                    lastSyncedCount.set(result.getSyncedCount());
                    lastSyncStatus = result.isSuccess() ? "SUCCESS" : "FAILED";
                    if (!result.isSuccess()) {
                        lastErrorMessage = result.getErrorMessage();
                    }

                    log.info("[{}] 全量同步完成: 成功导入 {} 条文档", indexName, result.getSyncedCount());
                    return result;

                } catch (Exception e) {
                    log.error("[{}] 全量同步失败: {}", indexName, e.getMessage(), e);
                    lastSyncStatus = "FAILED";
                    lastErrorMessage = e.getMessage();
                    return SyncResult.failed(e.getMessage());
                } finally {
                    isSyncing.set(false);
                }
            }, executorService);
        } else {
            log.warn("[{}] 同步任务已在进行中，跳过本次请求", indexName);
            return CompletableFuture.completedFuture(SyncResult.skipped("同步任务已在进行中"));
        }
    }

    /**
     * 执行全量同步（内部方法）。
     *
     * 固定顺序：
     * 1. 先拉取全部数据；任何一批抛异常、有文档转换失败、实际条数与预估不一致或最终结果为空
     *    -> 直接返回失败/跳过，不删除、不重建、不写入；
     * 2. 数据校验非空后，确保索引主键为 id（旧主键 ts_code 时删除重建）；
     * 3. 批量写入/覆盖新文档，每批提交后等待 MeiliSearch 任务结束并检查任务状态，只有任务成功才计入成功；
     * 4. 只有全部写入任务都成功时才清理陈旧文档：删除 ts_code 不在本次数据集合里的现有文档。
     *    任一批写入任务失败时跳过本步并返回失败；存在旧格式文档（缺少 id）时也跳过本步，
     *    避免把仍可能被使用的文档删掉。
     */
    private <T> SyncResult doFullSync(
            FetchFunction<T> dataFetcher,
            Function<T, Map<String, Object>> docConverter,
            int totalCount) {

        try {
            // 第 1 步：先把数据全部拉取到内存。拉取过程中不动索引。
            List<Map<String, Object>> allDocuments = new ArrayList<>();
            Set<String> incomingTsCodes = new HashSet<>();
            int offset = 0;
            int fetchedBatches = 0;
            int conversionFailures = 0;

            while (true) {
                List<T> batch = dataFetcher.fetch(offset, batchSize);
                if (batch == null || batch.isEmpty()) {
                    break;
                }
                fetchedBatches++;

                for (T item : batch) {
                    try {
                        Map<String, Object> doc = docConverter.apply(item);
                        if (doc != null && !doc.isEmpty()) {
                            allDocuments.add(doc);
                            Object tsCode = doc.get("ts_code");
                            if (tsCode != null) {
                                incomingTsCodes.add(tsCode.toString());
                            }
                        }
                    } catch (Exception e) {
                        conversionFailures++;
                        log.warn("[{}] 文档转换失败: {}", indexName, e.getMessage());
                    }
                }

                if (batch.size() < batchSize) {
                    break; // 最后一批
                }
                offset += batchSize;
            }

            // 拉取阶段有任何一条转换失败时，本次数据集合不完整；继续同步会在第 4 步
            // 把这条记录对应的旧文档当成“陈旧文档”删掉，因此直接失败，索引保持原样。
            if (conversionFailures > 0) {
                log.error("[{}] 有 {} 条文档转换失败，跳过同步，索引保持不变", indexName, conversionFailures);
                return SyncResult.failed(String.format(
                        "文档转换失败 %d 条，已跳过同步，写入/重建/清理均未执行，索引保持不变", conversionFailures));
            }

            // 短页提前结束可能漏拉数据；预估总数已知时，用实际拉取条数交叉校验。
            // 数量对不上说明本次数据集合不完整，同样不能写入或清理，否则会误删已有文档。
            if (totalCount > 0 && allDocuments.size() != totalCount) {
                log.error("[{}] 拉取条数与预估不一致（实际 {} 条，预估 {} 条），跳过同步，索引保持不变",
                        indexName, allDocuments.size(), totalCount);
                return SyncResult.failed(String.format(
                        "拉取条数与预估不一致（实际 %d 条，预估 %d 条），已跳过同步，写入/重建/清理均未执行，索引保持不变",
                        allDocuments.size(), totalCount));
            }

            if (allDocuments.isEmpty()) {
                log.warn("[{}] 全量拉取结果为空（预估 {} 条，拉取 {} 批），跳过同步，索引保持不变",
                        indexName, totalCount, fetchedBatches);
                return SyncResult.skipped("拉取结果为空");
            }

            log.info("[{}] 数据拉取完成，共 {} 条待写入文档（拉取 {} 批）",
                    indexName, allDocuments.size(), fetchedBatches);

            // 第 2 步：数据已成功拉取并校验非空，确保索引主键为 id。
            // 只有全部文档都是新格式（带 id 字段）时才迁移主键：四个旧服务的转换器本轮没有 id，
            // 若强行迁移会让旧服务的写入全部失败，也会破坏旧服务已有的 ts_code 主键索引。
            boolean allDocumentsHaveId = allDocuments.stream()
                    .allMatch(doc -> doc.get("id") != null);
            if (!allDocumentsHaveId) {
                log.warn("[{}] 检测到旧格式文档（缺少 id 字段），本轮跳过主键迁移，沿用现有索引主键",
                        indexName);
            } else {
                String currentPrimaryKey = indexOperations.getPrimaryKey();
                if (!MeiliSearchIndexManager.DEFAULT_PRIMARY_KEY.equals(currentPrimaryKey)) {
                    log.warn("[{}] 索引主键为 {}，与期望值 {} 不一致，删除并按新主键重建",
                            indexName, currentPrimaryKey, MeiliSearchIndexManager.DEFAULT_PRIMARY_KEY);
                    boolean rebuilt = indexOperations.deleteIndexAndRecreateWithPrimaryKey(
                            MeiliSearchIndexManager.DEFAULT_PRIMARY_KEY);
                    if (rebuilt) {
                        log.info("[{}] 索引已按主键 {} 重建", indexName,
                                MeiliSearchIndexManager.DEFAULT_PRIMARY_KEY);
                    }
                }
            }

            // 第 3 步：批量写入/覆盖新文档。
            // 提交只是把任务放进 MeiliSearch 队列，必须等任务结束并检查状态：
            // 只有任务 SUCCEEDED 才把该批文档计入成功条数，否则累计 failedBatches。
            int syncedCount = 0;
            int batchNum = 0;
            int failedBatches = 0;

            for (int from = 0; from < allDocuments.size(); from += batchSize) {
                int to = Math.min(from + batchSize, allDocuments.size());
                List<Map<String, Object>> chunk = allDocuments.subList(from, to);
                try {
                    String documentsJson = convertToJson(chunk);
                    int taskUid = indexOperations.addDocumentsJson(documentsJson);
                    boolean taskSucceeded = indexOperations.waitForTask(taskUid);
                    if (!taskSucceeded) {
                        failedBatches++;
                        log.error("[{}] 第 {} 批写入任务 {} 未成功（状态不是 SUCCEEDED），该批 {} 条文档不计入成功",
                                indexName, batchNum + failedBatches, taskUid, chunk.size());
                        continue;
                    }

                    syncedCount += chunk.size();
                    batchNum++;

                    if (batchNum % 5 == 0) {
                        log.info("[{}] 已同步 {} 批，共 {} 条文档", indexName, batchNum, syncedCount);
                    }

                    // 控制提交速度，只对成功批次限速
                    Thread.sleep(BATCH_SUBMIT_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return SyncResult.failed("同步线程被中断");
                } catch (Exception e) {
                    failedBatches++;
                    log.error("[{}] 批量导入失败: {}", indexName, e.getMessage(), e);
                }
            }

            // 第 4 步：清理陈旧文档。
            // 只有全部写入任务都成功才允许清理；任一批失败时，索引里的内容可能不完整，
            // 此时删除“看起来陈旧”的文档会误删仍在索引中、只是本批没写成功的文档。
            if (failedBatches > 0) {
                return SyncResult.failed(String.format(
                        "有 %d 批写入任务失败（成功 %d 条），已跳过陈旧文档清理，避免误删索引中仍有数据的文档，等待下次同步重试",
                        failedBatches, syncedCount), syncedCount, batchNum);
            }

            // 旧格式文档没有 id，ts_code 是旧编码值（例如 000001_SZ），按 ts_code 差集清理会误删
            // 旧服务仍在使用的文档。只要不是所有文档都有 id，本轮就跳过清理，和“跳过主键迁移”保持同一安全边界。
            if (!allDocumentsHaveId) {
                log.warn("[{}] 存在旧格式文档（缺少 id 字段），跳过陈旧文档清理，避免误删旧服务仍在使用的文档",
                        indexName);
                return SyncResult.successWithSkippedCleanup(syncedCount, batchNum);
            }

            // 读取现有文档的 ts_code，删除不在本次数据集合里的文档。
            // 旧格式文档的 ts_code 是编码后的旧 ID（例如 000001_SZ），不会命中新集合（000001.SZ），会被这一步删掉。
            List<MeiliIndexOperations.DocumentRef> existingDocuments = indexOperations.listDocuments();
            List<String> staleIds = new ArrayList<>();
            for (MeiliIndexOperations.DocumentRef ref : existingDocuments) {
                if (ref.tsCode() == null || !incomingTsCodes.contains(ref.tsCode())) {
                    if (ref.id() != null) {
                        staleIds.add(ref.id());
                    }
                }
            }
            if (!staleIds.isEmpty()) {
                indexOperations.deleteDocumentsByIds(staleIds);
                log.info("[{}] 已清理陈旧文档 {} 条", indexName, staleIds.size());
            }

            return SyncResult.success(syncedCount, batchNum);

        } catch (Exception e) {
            log.error("[{}] 同步过程异常: {}", indexName, e.getMessage(), e);
            return SyncResult.failed(e.getMessage());
        }
    }

    /**
     * 将文档列表转换为 JSON 字符串
     */
    private String convertToJson(List<Map<String, Object>> documents) {
        StringBuilder sb = new StringBuilder();
        sb.append("[");
        for (int i = 0; i < documents.size(); i++) {
            Map<String, Object> doc = documents.get(i);
            if (i > 0) sb.append(",");
            sb.append(convertMapToJson(doc));
        }
        sb.append("]");
        return sb.toString();
    }

    /**
     * 将 Map 转换为 JSON 字符串（简化版）
     */
    private String convertMapToJson(Map<String, Object> map) {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(escapeJson(entry.getKey())).append("\":");
            Object value = entry.getValue();
            if (value == null) {
                sb.append("null");
            } else if (value instanceof Number) {
                sb.append(value);
            } else if (value instanceof Boolean) {
                sb.append(value);
            } else {
                sb.append("\"").append(escapeJson(value.toString())).append("\"");
            }
        }
        sb.append("}");
        return sb.toString();
    }

    /**
     * 转义 JSON 字符串中的特殊字符
     */
    private String escapeJson(String str) {
        if (str == null) return "";
        return str.replace("\\", "\\\\")
                  .replace("\"", "\\\"")
                  .replace("\b", "\\b")
                  .replace("\f", "\\f")
                  .replace("\n", "\\n")
                  .replace("\r", "\\r")
                  .replace("\t", "\\t");
    }

    /**
     * 获取同步状态
     */
    public Map<String, Object> getSyncStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("indexName", indexName);
        status.put("isSyncing", isSyncing.get());
        status.put("lastSyncStatus", lastSyncStatus);
        status.put("lastSyncTime", lastSyncTime.get() > 0 ?
            new java.util.Date(lastSyncTime.get()).toString() : "从未");
        status.put("lastSyncedCount", lastSyncedCount.get());
        status.put("lastErrorMessage", lastErrorMessage);
        return status;
    }

    /**
     * 是否正在同步中
     */
    public boolean isSyncing() {
        return isSyncing.get();
    }

    /**
     * 关闭服务（释放线程池）
     */
    public void shutdown() {
        executorService.shutdown();
    }

    // ========== 内部类 ==========

    /**
     * 同步所需的索引操作抽象，生产实现包装 MeiliSearch SDK，测试使用内存假实现。
     */
    interface MeiliIndexOperations {

        /** 以 JSON 数组方式批量写入/覆盖文档，返回 MeiliSearch 任务编号 */
        int addDocumentsJson(String json) throws Exception;

        /** 等待指定任务结束；任务成功返回 true，任务失败或等待超时返回 false */
        boolean waitForTask(int taskUid) throws Exception;

        /** 分页读取索引中的全部文档（只关心主键 id 与 ts_code） */
        List<DocumentRef> listDocuments() throws Exception;

        /** 按文档 ID 批量删除文档 */
        void deleteDocumentsByIds(List<String> ids) throws Exception;

        /** 删除索引并按指定主键重建 */
        boolean deleteIndexAndRecreateWithPrimaryKey(String primaryKey) throws Exception;

        /** 读取索引当前主键；索引不存在时返回 null */
        String getPrimaryKey() throws Exception;

        /** 索引中文档的最小引用信息 */
        record DocumentRef(String id, String tsCode) {
        }
    }

    /**
     * 生产实现：包装 MeiliSearch SDK。
     */
    static final class SdkMeiliIndexOperations implements MeiliIndexOperations {

        private static final int DOCUMENT_PAGE_SIZE = 1000;
        // 单批写入任务最长等待 60 秒：大批量导入时 MeiliSearch 需要时间建索引，超过则按该批失败处理
        private static final int TASK_WAIT_TIMEOUT_MS = 60_000;
        // 等待任务时的状态轮询间隔 200 毫秒
        private static final int TASK_WAIT_POLL_INTERVAL_MS = 200;

        private final Client meiliClient;
        private final String indexName;
        private final MeiliSearchIndexManager indexManager;

        SdkMeiliIndexOperations(Client meiliClient, String indexName) {
            this.meiliClient = meiliClient;
            this.indexName = indexName;
            this.indexManager = new MeiliSearchIndexManager(meiliClient, indexName, null, null, null);
        }

        @Override
        public int addDocumentsJson(String json) throws Exception {
            TaskInfo task = meiliClient.index(indexName).addDocuments(json);
            return task.getTaskUid();
        }

        @Override
        public boolean waitForTask(int taskUid) throws Exception {
            // 超时或查询异常直接抛出，由同步循环捕获并按该批失败处理
            meiliClient.index(indexName).waitForTask(
                    taskUid, TASK_WAIT_TIMEOUT_MS, TASK_WAIT_POLL_INTERVAL_MS);
            return meiliClient.getTask(taskUid).getStatus() == TaskStatus.SUCCEEDED;
        }

        @Override
        public List<DocumentRef> listDocuments() throws Exception {
            List<DocumentRef> documents = new ArrayList<>();
            int offset = 0;
            while (true) {
                DocumentsQuery query = new DocumentsQuery()
                        .setOffset(offset)
                        .setLimit(DOCUMENT_PAGE_SIZE)
                        .setFields(new String[]{"id", "ts_code"});
                String raw = meiliClient.index(indexName).getRawDocuments(query);
                if (raw == null || raw.isBlank()) {
                    break;
                }

                JsonNode root = OBJECT_MAPPER.readTree(raw);
                JsonNode results = root.get("results");
                if (results == null || !results.isArray() || results.size() == 0) {
                    break;
                }

                for (JsonNode doc : results) {
                    JsonNode idNode = doc.get("id");
                    JsonNode tsCodeNode = doc.get("ts_code");
                    String tsCode = tsCodeNode == null || tsCodeNode.isNull() ? null : tsCodeNode.asText();
                    // 旧格式文档没有 id 字段，当时文档 ID 就是 ts_code 的值，这里兜底使用它
                    String id = idNode == null || idNode.isNull() ? tsCode : idNode.asText();
                    documents.add(new DocumentRef(id, tsCode));
                }

                offset += results.size();
                int total = root.has("total") ? root.get("total").asInt(-1) : -1;
                if (total >= 0 && offset >= total) {
                    break;
                }
            }
            return documents;
        }

        @Override
        public void deleteDocumentsByIds(List<String> ids) throws Exception {
            if (ids == null || ids.isEmpty()) {
                return;
            }
            meiliClient.index(indexName).deleteDocuments(ids);
        }

        @Override
        public boolean deleteIndexAndRecreateWithPrimaryKey(String primaryKey) throws Exception {
            return indexManager.ensurePrimaryKey(primaryKey);
        }

        @Override
        public String getPrimaryKey() throws Exception {
            return indexManager.getPrimaryKey();
        }
    }

    /**
     * 数据获取函数式接口
     */
    @FunctionalInterface
    public interface FetchFunction<T> {
        List<T> fetch(int offset, int limit);
    }

    /**
     * 同步结果
     */
    public static class SyncResult {
        private final boolean success;
        private final int syncedCount;
        private final int batchCount;
        private final String message;
        private final String errorMessage;

        private SyncResult(boolean success, int syncedCount, int batchCount,
                          String message, String errorMessage) {
            this.success = success;
            this.syncedCount = syncedCount;
            this.batchCount = batchCount;
            this.message = message;
            this.errorMessage = errorMessage;
        }

        public static SyncResult success(int syncedCount, int batchCount) {
            return new SyncResult(true, syncedCount, batchCount,
                String.format("成功同步 %d 条文档（%d 批）", syncedCount, batchCount), null);
        }

        /** 写入成功但按安全规则跳过陈旧文档清理时使用，消息里明确说明跳过原因 */
        public static SyncResult successWithSkippedCleanup(int syncedCount, int batchCount) {
            return new SyncResult(true, syncedCount, batchCount,
                String.format("成功同步 %d 条文档（%d 批），已跳过陈旧文档清理（存在旧格式文档）",
                    syncedCount, batchCount), null);
        }

        public static SyncResult failed(String errorMessage) {
            return new SyncResult(false, 0, 0, "同步失败", errorMessage);
        }

        /** 部分批次已成功写入时使用：保留成功批次的真实计数，便于状态接口展示进度 */
        public static SyncResult failed(String errorMessage, int syncedCount, int batchCount) {
            return new SyncResult(false, syncedCount, batchCount, "同步失败", errorMessage);
        }

        public static SyncResult skipped(String reason) {
            return new SyncResult(true, 0, 0, "跳过: " + reason, null);
        }

        public boolean isSuccess() { return success; }
        public int getSyncedCount() { return syncedCount; }
        public int getBatchCount() { return batchCount; }
        public String getMessage() { return message; }
        public String getErrorMessage() { return errorMessage; }
    }
}

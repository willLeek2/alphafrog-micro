package world.willfrog.alphafrogmicro.common.component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全量同步顺序与失败保护测试，使用内存假实现代替真实 MeiliSearch。
 */
class MeiliSearchDataSyncServiceSyncTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    void fetchExceptionLeavesIndexUntouched() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                ops.events.add("fetch:" + offset);
                if (offset == 0) {
                    return List.of(document("stock", "000001.SZ"), document("stock", "000002.SZ"));
                }
                throw new IllegalStateException("数据库连接失败");
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 4);

            assertFalse(result.isSuccess(), "拉取抛异常时应返回失败");
            // 只发生了两批拉取，第二批抛异常；没有删除、重建或写入
            assertEquals(List.of("fetch:0", "fetch:2"), ops.events);
            assertTrue(ops.writtenJson.isEmpty(), "拉取失败时不能写入任何文档");
            assertTrue(ops.deletedIds.isEmpty(), "拉取失败时不能删除任何文档");
            assertNull(ops.rebuiltPrimaryKey, "拉取失败时不能重建索引");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void emptyFetchLeavesIndexUntouched() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        // 即使主键不匹配，拉取不完整也不能触发重建
        ops.primaryKey = "ts_code";
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                ops.events.add("fetch:" + offset);
                return List.of();
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 10);

            assertEquals(0, result.getSyncedCount());
            assertFalse(result.isSuccess(), "预估有数据但一条都没拉到，必须按拉取不完整处理");
            assertTrue(result.getErrorMessage().contains("拉取条数与预估不一致"),
                    "错误消息要说明实际条数与预估条数不一致");
            assertEquals(List.of("fetch:0"), ops.events);
            assertTrue(ops.writtenJson.isEmpty());
            assertTrue(ops.deletedIds.isEmpty());
            assertNull(ops.rebuiltPrimaryKey, "空结果时不能重建索引");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void emptyFetchWithUnknownTotalIsSkipped() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                ops.events.add("fetch:" + offset);
                return List.of();
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 0);

            assertEquals(0, result.getSyncedCount());
            assertTrue(result.isSuccess(), "总数未知（0）且没有数据时按跳过处理");
            assertEquals(List.of("fetch:0"), ops.events);
            assertTrue(ops.writtenJson.isEmpty());
            assertTrue(ops.deletedIds.isEmpty());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void incompleteFetchReturnsFailureWithoutTouchingIndex() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        ops.primaryKey = "ts_code";
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                ops.events.add("fetch:" + offset);
                if (offset == 0) {
                    return List.of(document("stock", "000001.SZ"), document("stock", "000002.SZ"));
                }
                // 短页/空页提前结束，实际只拉到 2 条，但预估有 5 条
                return List.of();
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 5);

            assertFalse(result.isSuccess(), "实际拉取条数与预估不一致时必须失败");
            assertTrue(result.getErrorMessage().contains("实际 2 条，预估 5 条"));
            assertEquals(List.of("fetch:0", "fetch:2"), ops.events);
            assertTrue(ops.writtenJson.isEmpty(), "拉取不完整不能写入");
            assertTrue(ops.deletedIds.isEmpty(), "拉取不完整不能删除");
            assertNull(ops.rebuiltPrimaryKey, "拉取不完整不能重建索引");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void conversionFailureReturnsFailureWithoutTouchingIndex() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        ops.primaryKey = "ts_code";
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                ops.events.add("fetch:" + offset);
                if (offset == 0) {
                    return List.of(document("stock", "000001.SZ"), document("stock", "000002.SZ"));
                }
                return List.of();
            };
            Function<Map<String, Object>, Map<String, Object>> converter = doc -> {
                if ("000002.SZ".equals(doc.get("ts_code"))) {
                    throw new IllegalStateException("字段格式错误");
                }
                return doc;
            };

            MeiliSearchDataSyncService.SyncResult result =
                    service.asyncFullSync(fetcher, converter, 2).get(10, TimeUnit.SECONDS);

            assertFalse(result.isSuccess(), "有任何文档转换失败时必须失败");
            assertTrue(result.getErrorMessage().contains("文档转换失败 1 条"));
            assertEquals(List.of("fetch:0", "fetch:2"), ops.events);
            assertTrue(ops.writtenJson.isEmpty(), "转换失败不能写入");
            assertTrue(ops.deletedIds.isEmpty(), "转换失败不能删除");
            assertNull(ops.rebuiltPrimaryKey, "转换失败不能重建索引");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void legacyDocumentsWithoutIdDoNotTriggerPrimaryKeyMigration() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        ops.primaryKey = "ts_code";
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher =
                    (offset, limit) -> List.of(legacyDocument("000001_SZ"));

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 1);

            assertTrue(result.isSuccess());
            assertTrue(result.getMessage().contains("跳过陈旧文档清理"),
                    "存在旧格式文档时成功消息要说明跳过了清理");
            assertNull(ops.rebuiltPrimaryKey, "旧格式文档（无 id）不能触发主键迁移");
            assertFalse(ops.events.contains("getPrimaryKey"));
            assertFalse(ops.events.contains("list"), "旧格式文档必须跳过陈旧文档清理");
            assertTrue(ops.deletedIds.isEmpty(), "旧格式文档不能删除任何文档");
            assertEquals(1, ops.writtenJson.size());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void successfulSyncWritesAllDocumentsAndDeletesStaleOnes() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        ops.existingDocuments = List.of(
                new MeiliSearchDataSyncService.MeiliIndexOperations.DocumentRef(
                        "stock_000001__DOT__SZ", "000001.SZ"),
                new MeiliSearchDataSyncService.MeiliIndexOperations.DocumentRef(
                        "stock_OLD__DOT__US", "OLD.US"),
                // 旧格式文档：没有 id 字段，文档 ID 就是编码后的旧 ts_code
                new MeiliSearchDataSyncService.MeiliIndexOperations.DocumentRef(
                        "000003_SZ", "000003_SZ"));

        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                if (offset == 0) {
                    return List.of(document("stock", "000001.SZ"), document("stock", "000002.SZ"));
                }
                if (offset == 2) {
                    return List.of(document("stock", "000003.SZ"));
                }
                return List.of();
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 3);

            assertTrue(result.isSuccess());
            assertEquals(3, result.getSyncedCount());
            assertEquals(2, result.getBatchCount());
            assertFalse(ops.events.stream().anyMatch(event -> event.startsWith("rebuild")),
                    "主键已匹配时不应重建索引");

            List<JsonNode> writtenDocs = new ArrayList<>();
            for (String json : ops.writtenJson) {
                OBJECT_MAPPER.readTree(json).forEach(writtenDocs::add);
            }
            assertEquals(3, writtenDocs.size(), "三篇文档应全部写入");
            Set<String> ids = writtenDocs.stream()
                    .map(doc -> doc.get("id").asText())
                    .collect(Collectors.toSet());
            assertEquals(Set.of(
                    "stock_000001__DOT__SZ",
                    "stock_000002__DOT__SZ",
                    "stock_000003__DOT__SZ"), ids);
            Set<String> tsCodes = writtenDocs.stream()
                    .map(doc -> doc.get("ts_code").asText())
                    .collect(Collectors.toSet());
            assertEquals(Set.of("000001.SZ", "000002.SZ", "000003.SZ"), tsCodes);

            // 陈旧文档：OLD.US 和旧格式的 000003_SZ 都要删除；000001.SZ 仍存在，不能删
            assertEquals(List.of("stock_OLD__DOT__US", "000003_SZ"), ops.deletedIds);

            // 每个成功批次都必须先提交写入，再等待任务结束
            List<String> writeAndWaitEvents = ops.events.stream()
                    .filter(event -> event.equals("write") || event.equals("wait"))
                    .collect(Collectors.toList());
            assertEquals(List.of("write", "wait", "write", "wait"), writeAndWaitEvents,
                    "每批写入后必须紧跟一次任务等待");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void writeTaskFailureSkipsStaleDeletionAndReturnsFailure() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        ops.existingDocuments = List.of(
                new MeiliSearchDataSyncService.MeiliIndexOperations.DocumentRef(
                        "stock_OLD__DOT__US", "OLD.US"));
        // 第一批任务（编号 1）成功，第二批任务（编号 2）失败
        ops.failedTaskUids.add(2);

        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                if (offset == 0) {
                    return List.of(document("stock", "000001.SZ"), document("stock", "000002.SZ"));
                }
                if (offset == 2) {
                    return List.of(document("stock", "000003.SZ"), document("stock", "000004.SZ"));
                }
                return List.of();
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 4);

            assertFalse(result.isSuccess(), "有写入任务失败时同步结果必须为失败");
            assertEquals(2, result.getSyncedCount(), "同步条数只统计任务成功的批次");
            assertEquals(1, result.getBatchCount(), "批次计数只统计任务成功的批次");
            assertTrue(result.getErrorMessage().contains("跳过陈旧文档清理"),
                    "错误消息必须说明已跳过陈旧文档清理");
            assertFalse(ops.events.contains("list"), "写入任务失败时不能读取索引做清理");
            assertFalse(ops.events.contains("delete"), "写入任务失败时不能删除任何文档");
            assertTrue(ops.deletedIds.isEmpty(), "写入任务失败时陈旧文档必须保持原样");
            // 失败批次已经提交过写入，只是任务执行失败；两批写入都应该被提交
            assertEquals(2, ops.writtenJson.size());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void batchContainingSpaceAndSlashIdsWritesSuccessfullyAfterEncoding() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("us_stocks", 3, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                if (offset == 0) {
                    return List.of(
                            usDocument("BRK-A.US"),
                            usDocument("ASRV 8-45 06-30-28.US"),
                            usDocument("BC/PA.US"));
                }
                return List.of();
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 3);

            assertTrue(result.isSuccess(), "编码后含空格和斜杠的批次应写入成功: " + result.getErrorMessage());
            assertEquals(3, result.getSyncedCount());
            assertEquals(1, result.getBatchCount());
            assertEquals(1, ops.writtenJson.size());

            List<String> ids = new ArrayList<>();
            OBJECT_MAPPER.readTree(ops.writtenJson.get(0)).forEach(doc -> ids.add(doc.get("id").asText()));
            assertEquals(List.of(
                    "BRK-A__DOT__US",
                    "ASRV__u0020__8-45__u0020__06-30-28__DOT__US",
                    "BC__u002f__PA__DOT__US"), ids);
            for (String id : ids) {
                assertTrue(MeiliSearchDataSyncService.isMeiliSafeDocumentId(id), "写入主键不合法: " + id);
            }
            assertTrue(ops.events.contains("list"), "整批成功后应执行陈旧文档清理");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void unencodedIllegalIdFailsTheWholeBatch() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("us_stocks", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                if (offset != 0) {
                    return List.of();
                }
                Map<String, Object> illegal = new LinkedHashMap<>();
                illegal.put("id", "BC/PA__DOT__US");
                illegal.put("ts_code", "BC/PA.US");
                return List.of(usDocument("BRK-A.US"), illegal);
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 2);

            assertFalse(result.isSuccess(), "一批里只要有一条主键不合法，整批必须失败");
            assertEquals(0, result.getSyncedCount());
            assertTrue(result.getErrorMessage().contains("跳过陈旧文档清理"));
            assertFalse(ops.events.contains("list"));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void rebuildsPrimaryKeyAfterFetchAndBeforeWrites() throws Exception {
        FakeIndexOperations ops = new FakeIndexOperations();
        ops.primaryKey = "ts_code";
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                ops.events.add("fetch:" + offset);
                return List.of(document("stock", "000001.SZ"));
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 1);

            assertTrue(result.isSuccess());
            assertEquals(MeiliSearchIndexManager.DEFAULT_PRIMARY_KEY, ops.rebuiltPrimaryKey);

            int fetchIndex = ops.events.indexOf("fetch:0");
            int getPrimaryKeyIndex = ops.events.indexOf("getPrimaryKey");
            int rebuildIndex = ops.events.indexOf("rebuild:id");
            int writeIndex = ops.events.indexOf("write");
            int waitIndex = ops.events.indexOf("wait");
            int listIndex = ops.events.indexOf("list");

            assertTrue(fetchIndex >= 0, "应先拉取数据");
            assertTrue(getPrimaryKeyIndex > fetchIndex, "拉取完成后才检查主键");
            assertTrue(rebuildIndex > getPrimaryKeyIndex, "主键不一致后才重建");
            assertTrue(writeIndex > rebuildIndex, "重建完成后才写入文档");
            assertTrue(waitIndex > writeIndex, "写入提交后要等待任务结束");
            assertTrue(listIndex > waitIndex, "任务成功结束后才清理陈旧文档");
        } finally {
            service.shutdown();
        }
    }

    private static MeiliSearchDataSyncService.SyncResult runSync(MeiliSearchDataSyncService service,
                                      MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher,
                                      int totalCount) throws Exception {
        Function<Map<String, Object>, Map<String, Object>> converter = Function.identity();
        return service.asyncFullSync(fetcher, converter, totalCount).get(10, TimeUnit.SECONDS);
    }

    private static Map<String, Object> document(String assetPrefix, String tsCode) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliId(assetPrefix, tsCode));
        doc.put("ts_code", tsCode);
        return doc;
    }

    private static Map<String, Object> usDocument(String tsCode) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", MeiliSearchDataSyncService.toMeiliDotId(tsCode));
        doc.put("ts_code", tsCode);
        return doc;
    }

    /**
     * 模拟四个旧服务的转换器：ts_code 已是编码后的旧 ID，没有 id 字段。
     */
    private static Map<String, Object> legacyDocument(String encodedTsCode) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("ts_code", encodedTsCode);
        return doc;
    }

    /**
     * 内存假实现，记录所有调用顺序。
     */
    private static final class FakeIndexOperations
            implements MeiliSearchDataSyncService.MeiliIndexOperations {

        private final List<String> events = new ArrayList<>();
        private final List<String> writtenJson = new ArrayList<>();
        private final List<String> deletedIds = new ArrayList<>();
        private List<DocumentRef> existingDocuments = new ArrayList<>();
        private String primaryKey = MeiliSearchIndexManager.DEFAULT_PRIMARY_KEY;
        private String rebuiltPrimaryKey;
        private int nextTaskUid = 1;
        /** 指定任务编号失败，用于模拟“部分批次成功、部分批次失败” */
        private final Set<Integer> failedTaskUids = new HashSet<>();

        @Override
        public int addDocumentsJson(String json) {
            events.add("write");
            writtenJson.add(json);
            int uid = nextTaskUid++;
            if (containsInvalidDocumentId(json)) {
                failedTaskUids.add(uid);
            }
            return uid;
        }

        private boolean containsInvalidDocumentId(String json) {
            try {
                JsonNode array = OBJECT_MAPPER.readTree(json);
                if (!array.isArray()) {
                    return true;
                }
                for (JsonNode doc : array) {
                    if (doc.hasNonNull("id")
                            && !MeiliSearchDataSyncService.isMeiliSafeDocumentId(doc.get("id").asText())) {
                        return true;
                    }
                }
                return false;
            } catch (Exception e) {
                return true;
            }
        }

        @Override
        public boolean waitForTask(int taskUid) {
            events.add("wait");
            return !failedTaskUids.contains(taskUid);
        }

        @Override
        public List<DocumentRef> listDocuments() {
            events.add("list");
            return existingDocuments;
        }

        @Override
        public void deleteDocumentsByIds(List<String> ids) {
            events.add("delete");
            deletedIds.addAll(ids);
        }

        @Override
        public boolean deleteIndexAndRecreateWithPrimaryKey(String primaryKey) {
            events.add("rebuild:" + primaryKey);
            this.rebuiltPrimaryKey = primaryKey;
            this.primaryKey = primaryKey;
            return true;
        }

        @Override
        public String getPrimaryKey() {
            events.add("getPrimaryKey");
            return primaryKey;
        }
    }
}

package world.willfrog.alphafrogmicro.common.component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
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
        // 即使主键不匹配，空结果也不能触发重建
        ops.primaryKey = "ts_code";
        MeiliSearchDataSyncService service = new MeiliSearchDataSyncService("test-index", 2, ops);
        try {
            MeiliSearchDataSyncService.FetchFunction<Map<String, Object>> fetcher = (offset, limit) -> {
                ops.events.add("fetch:" + offset);
                return List.of();
            };

            MeiliSearchDataSyncService.SyncResult result = runSync(service, fetcher, 10);

            assertEquals(0, result.getSyncedCount());
            assertTrue(result.isSuccess(), "空数据按跳过处理");
            assertEquals(List.of("fetch:0"), ops.events);
            assertTrue(ops.writtenJson.isEmpty());
            assertTrue(ops.deletedIds.isEmpty());
            assertNull(ops.rebuiltPrimaryKey, "空结果时不能重建索引");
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
            assertNull(ops.rebuiltPrimaryKey, "旧格式文档（无 id）不能触发主键迁移");
            assertFalse(ops.events.contains("getPrimaryKey"));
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
            int listIndex = ops.events.indexOf("list");

            assertTrue(fetchIndex >= 0, "应先拉取数据");
            assertTrue(getPrimaryKeyIndex > fetchIndex, "拉取完成后才检查主键");
            assertTrue(rebuildIndex > getPrimaryKeyIndex, "主键不一致后才重建");
            assertTrue(writeIndex > rebuildIndex, "重建完成后才写入文档");
            assertTrue(listIndex > writeIndex, "写入完成后再清理陈旧文档");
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

        @Override
        public void addDocumentsJson(String json) {
            events.add("write");
            writtenJson.add(json);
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

package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 第二阶段批次清单与导出工具对齐；三键不含 platform_objects，供删除本地文件后继续核对。 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PromptStage2BatchListTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String QUERY_MARKET_DB_ROUTE = "改用 queryMarketDb 查询行情库";

    @Test
    @Order(1)
    void writeCommittedBatchIfRequested() throws Exception {
        if (!Boolean.getBoolean("prompt.stage2.writeBatch")) {
            return;
        }
        Path batch = repositoryBatchFile();
        Path note = batch.resolveSibling("stage2-batch-member-count.md");
        PromptStage2BatchCatalog.writeTo(batch, note);
        assertTrue(Files.isRegularFile(batch));
    }

    @Test
    @Order(2)
    void committedBatch_shouldMatchExporterPlusHiddenKeys() throws Exception {
        MapDocument expected = MapDocument.loadExpected();
        String committed = readCommittedJson();
        assertEquals(expected.json(), committed, "仓库批次清单必须等于当前 classpath 基线导出再加两条隐藏说明");
        assertEquals(expected.memberCount(), expected.itemCount());
        assertTrue(expected.keys().contains(PromptStage2BatchCatalog.HIDDEN_DESCRIPTION_KEY));
        assertTrue(expected.keys().contains(PromptStage2BatchCatalog.HIDDEN_CAPABILITY_KEY));
        assertEquals(2, expected.hiddenKeyCount());
    }

    @Test
    @Order(3)
    void threeToolDescriptions_shouldOmitPlatformObjects() throws Exception {
        JsonNode items = JSON.readTree(readCommittedJson()).path("items");
        for (String fragment : PromptStage2BatchCatalog.PLATFORM_OBJECTS_KEYS) {
            String body = bodyOf(items, fragment);
            assertFalse(body.contains("platform_objects"), fragment + " 不得含 platform_objects");
        }
    }

    @Test
    @Order(4)
    void hiddenSearchStock_shouldMatchCommittedFileHashes() throws Exception {
        JsonNode items = JSON.readTree(readCommittedJson()).path("items");
        String description = bodyOf(items, PromptStage2BatchCatalog.HIDDEN_DESCRIPTION_KEY);
        String capability = bodyOf(items, PromptStage2BatchCatalog.HIDDEN_CAPABILITY_KEY);
        assertFalse(description.contains(QUERY_MARKET_DB_ROUTE));
        assertFalse(capability.contains(QUERY_MARKET_DB_ROUTE));
        assertEquals("f819f9891b2de887250d489253b645fb0fe84ae96bd08efab10634b9543b0407", sha256(description));
        assertEquals("d68189130f8b9a2f1cc961561aea785fb22986efeceb4f5f02eb2932feffcef7", sha256(capability));
        assertEquals(PromptBatchBodies.body(PromptStage2BatchCatalog.HIDDEN_DESCRIPTION_KEY), description);
        assertEquals(PromptBatchBodies.body(PromptStage2BatchCatalog.HIDDEN_CAPABILITY_KEY), capability);
    }

    private static String readCommittedJson() throws IOException {
        Path file = repositoryBatchFile();
        if (Files.isRegularFile(file)) {
            return Files.readString(file, StandardCharsets.UTF_8);
        }
        try (InputStream stream = PromptStage2BatchListTest.class.getClassLoader()
                .getResourceAsStream(PromptStage2BatchCatalog.RESOURCE_PATH)) {
            if (stream == null) {
                throw new AssertionError("缺少批次清单 " + PromptStage2BatchCatalog.RESOURCE_PATH);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Path repositoryBatchFile() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve("agentPlatformShared/src/test/resources")
                    .resolve(PromptStage2BatchCatalog.RESOURCE_PATH);
            if (Files.isRegularFile(candidate) || Files.isDirectory(current.resolve("agentPlatformShared"))) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录");
    }

    private static String bodyOf(JsonNode items, String fragment) {
        for (JsonNode item : items) {
            if (fragment.equals(item.path("key").asText())) {
                return item.path("request").path("initialVersion").path("body").asText();
            }
        }
        throw new AssertionError("批次清单没有 " + fragment);
    }

    private static String sha256(String body) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK 缺少 SHA-256", impossible);
        }
    }

    private record MapDocument(String json, int memberCount, int itemCount, Set<String> keys, int hiddenKeyCount) {
        static MapDocument loadExpected() {
            var document = PromptStage2BatchCatalog.document();
            @SuppressWarnings("unchecked")
            var items = (java.util.List<java.util.Map<String, Object>>) document.get("items");
            Set<String> keys = new LinkedHashSet<>();
            int hidden = 0;
            for (var item : items) {
                String key = String.valueOf(item.get("key"));
                keys.add(key);
                if (PromptStage2BatchCatalog.HIDDEN_DESCRIPTION_KEY.equals(key)
                        || PromptStage2BatchCatalog.HIDDEN_CAPABILITY_KEY.equals(key)) {
                    hidden++;
                }
            }
            return new MapDocument(PromptStage2BatchCatalog.toJson(document),
                    (Integer) document.get("memberCount"), items.size(), keys, hidden);
        }
    }
}

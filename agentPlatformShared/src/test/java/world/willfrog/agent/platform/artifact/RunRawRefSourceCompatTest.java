package world.willfrog.agent.platform.artifact;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * rawRef 存储的来源兼容自检。
 *
 * <p>注册与读取都不再携带提示词来源：新写入的索引条目 {@code sourceJson} 为空；升级前带
 * {@code sourceJson} 的旧索引仍能加载并把内容读出来，下一次写索引时该字段被清空。另用反射
 * 断言证明仓储与读结果的公开接口不再暴露来源入口或字段。</p>
 */
class RunRawRefSourceCompatTest {

    private static final String RUN_LEGACY = "run_legacy";
    private static final String USER = "user_1";
    private static final String LEGACY_REF = "raw_ref_001";

    @TempDir
    Path tempDir;

    private Path root;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        root = tempDir.resolve("raw-ref");
    }

    private RunRawRefLocalStore newStore() {
        return new RunRawRefLocalStore(root.toString(), 8_388_608L, 512, 536_870_912L);
    }

    @Test
    void newIndexEntriesDoNotCarrySourceJson() throws Exception {
        RunRawRefLocalStore store = newStore();

        String ref = store.register("run_new", USER, "展示名", "新内容", 3600, true);

        assertThat(store.read("run_new", USER, ref)).isEqualTo("新内容");
        JsonNode index = objectMapper.readTree(root.resolve(RunRawRefLocalStore.INDEX_FILE_NAME).toFile());
        assertThat(index).hasSize(1);
        JsonNode entry = index.get(0);
        assertThat(entry.path("ref").asText()).isEqualTo(ref);
        assertThat(entry.hasNonNull("sourceJson"))
                .as("新写入的索引条目不再保存提示词来源")
                .isFalse();
        assertThat(index.toString()).doesNotContain("promptSourceJson");
    }

    @Test
    void legacyIndexWithSourceJsonStillReadsAndIsRewrittenWithoutSource() throws Exception {
        writeLegacyIndexAndContent();

        RunRawRefLocalStore store = newStore();
        assertThat(store.read(RUN_LEGACY, USER, LEGACY_REF))
                .as("旧索引里的来源字段不影响内容读取")
                .isEqualTo("升级前写入的内容");

        String newRef = store.register("run_new", USER, "展示名", "新内容", 3600, true);

        JsonNode rewritten = objectMapper.readTree(root.resolve(RunRawRefLocalStore.INDEX_FILE_NAME).toFile());
        assertThat(rewritten).hasSize(2);
        for (JsonNode entry : rewritten) {
            assertThat(entry.hasNonNull("sourceJson"))
                    .as("重写索引后所有条目的来源字段都为空")
                    .isFalse();
        }

        RunRawRefLocalStore restarted = newStore();
        assertThat(restarted.read(RUN_LEGACY, USER, LEGACY_REF)).isEqualTo("升级前写入的内容");
        assertThat(restarted.read("run_new", USER, newRef)).isEqualTo("新内容");
        assertThat(restarted.belongsToRun(RUN_LEGACY, LEGACY_REF)).isTrue();
    }

    @Test
    void rawRefApisNoLongerExposePromptSourceEntryPoints() {
        assertThat(Arrays.stream(ToolOutputReadResult.class.getDeclaredFields()).map(Field::getName))
                .as("读结果不再有提示词来源字段")
                .doesNotContain("contentPrompt", "sourceJson", "promptText");
        assertThat(Arrays.stream(ToolOutputRefService.class.getMethods()).map(Method::getName))
                .doesNotContain("registerRawPrompt");
        assertThat(Arrays.stream(RunRawRefStore.class.getMethods()).map(Method::getName))
                .doesNotContain("registerPrompt", "readWithSources");
    }

    private void writeLegacyIndexAndContent() throws Exception {
        Path runDir = root.resolve(RUN_LEGACY);
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve(LEGACY_REF + ".txt"), "升级前写入的内容", StandardCharsets.UTF_8);

        ObjectNode entry = objectMapper.createObjectNode();
        entry.put("ref", LEGACY_REF);
        entry.put("runId", RUN_LEGACY);
        entry.put("userId", USER);
        entry.put("displayName", "旧条目");
        entry.put("path", tempDir.resolve("ignored-path.txt").toString());
        entry.put("bytes", "升级前写入的内容".getBytes(StandardCharsets.UTF_8).length);
        entry.put("createdAtMillis", System.currentTimeMillis());
        entry.put("ttlSeconds", 3600);
        entry.put("sourceJson", "{\"origin\":\"RUNTIME_DATA\",\"sources\":[]}");
        ArrayNode index = objectMapper.createArrayNode();
        index.add(entry);
        Files.writeString(root.resolve(RunRawRefLocalStore.INDEX_FILE_NAME), index.toString(),
                StandardCharsets.UTF_8);
    }
}

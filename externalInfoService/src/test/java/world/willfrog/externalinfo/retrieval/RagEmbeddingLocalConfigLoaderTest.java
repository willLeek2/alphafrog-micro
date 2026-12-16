package world.willfrog.externalinfo.retrieval;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagEmbeddingLocalConfigLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void load_shouldFailWhenNacosEnabledButMemoryConfigsMissing() {
        RagEmbeddingLocalConfigLoader loader = new RagEmbeddingLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "nacosEnabled", true);

        IllegalStateException ex = assertThrows(IllegalStateException.class, loader::load);
        assertTrue(ex.getMessage().contains("NacosMemoryConfigs"));
    }

    @Test
    void laneProcess_shouldReadIsolatedCacheAndIgnoreSharedPath() throws Exception {
        Path shared = tempDir.resolve("rag-embedding.local.json");
        Path isolated = shared.getParent().resolve("stage3-dag-0922.rag-embedding.local.json");
        Files.writeString(shared, "{\"model\":\"shared-model\",\"dimensions\":8}", StandardCharsets.UTF_8);
        Files.writeString(isolated, "{\"model\":\"lane-model\",\"dimensions\":16}", StandardCharsets.UTF_8);

        RagEmbeddingLocalConfigLoader loader = new RagEmbeddingLocalConfigLoader(new ObjectMapper());
        ReflectionTestUtils.setField(loader, "configFile", shared.toString());
        ReflectionTestUtils.setField(loader, "laneTrafficScopeId", "stage3-dag-0922");

        loader.applyNacosWrittenFile(shared.toString());
        assertTrue(loader.current().isEmpty(), "共用路径上的主环境缓存不得被泳道加载器当成覆盖");

        loader.applyNacosWrittenFile(isolated.toString());
        assertEquals("lane-model", loader.current().orElseThrow().getModel());
        assertEquals(16, loader.current().orElseThrow().getDimensions());
        loader.refresh();
        assertEquals("lane-model", loader.current().orElseThrow().getModel());
    }

    @Test
    void snakeCaseApplicationMapper_stillBindsCamelCaseBaseUrlAndApiKey() throws Exception {
        Path configFile = tempDir.resolve("rag-embedding.local.json");
        Files.writeString(configFile,
                "{\"baseUrl\":\"https://embed.example\",\"apiKey\":\"secret-key\",\"model\":\"text-embedding-3-small\"}",
                StandardCharsets.UTF_8);

        ObjectMapper snake = new ObjectMapper()
                .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE);
        RagEmbeddingLocalConfigLoader loader = new RagEmbeddingLocalConfigLoader(snake);
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());

        loader.load();

        assertEquals("https://embed.example", loader.current().orElseThrow().getBaseUrl());
        assertEquals("secret-key", loader.current().orElseThrow().getApiKey());
        assertEquals("text-embedding-3-small", loader.current().orElseThrow().getModel());
    }

    @Test
    void load_shouldTolerateUnknownKeysAndBindQdrantFields() throws Exception {
        Path configFile = tempDir.resolve("rag-embedding.local.json");
        // someFutureKey 是本类尚未声明的键：热配置里出现新键不能让整份配置解析失败
        Files.writeString(configFile,
                "{\"dimensions\":1024,\"qdrantHost\":\"10.9.9.10\",\"qdrantPort\":6334,"
                        + "\"qdrantHttpPort\":6333,\"qdrantCollection\":\"alphafrog_rag_beta\","
                        + "\"someFutureKey\":\"x\"}",
                StandardCharsets.UTF_8);

        // 调用方传入的 mapper 开着「遇到未知字段就报错」，加载器自己的副本必须把它关掉
        RagEmbeddingLocalConfigLoader loader = new RagEmbeddingLocalConfigLoader(new ObjectMapper()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true));
        ReflectionTestUtils.setField(loader, "configFile", configFile.toString());

        loader.load();

        RagEmbeddingProperties props = loader.current().orElseThrow();
        assertEquals(1024, props.getDimensions());
        assertEquals("10.9.9.10", props.getQdrantHost());
        assertEquals(6334, props.getQdrantPort());
        assertEquals(6333, props.getQdrantHttpPort());
        assertEquals("alphafrog_rag_beta", props.getQdrantCollection());
    }
}

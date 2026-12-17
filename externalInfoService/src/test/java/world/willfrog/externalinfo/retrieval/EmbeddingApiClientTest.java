package world.willfrog.externalinfo.retrieval;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 向量化响应体解析的单元测试。
 *
 * <p>背景：泳道 req12-v16 的问答试点里，检索偶尔报
 * 「向量化服务调用失败: class java.lang.Integer cannot be cast to class java.lang.Double」。
 * 原因是响应体按通用 Map 反序列化后，JSON 里不带小数点的分量（例如 0、-1）会变成 Integer，
 * 不同 OpenRouter 供应商对同一个 float32 向量的写法不同，有的把 0.0 写成 0。
 * 这里用 Jackson（与 RestClient 相同的反序列化方式）把 JSON 文本读成 Map，再交给 parseEmbedding。
 */
class EmbeddingApiClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void parseEmbedding_integerLiteralComponentsFromRealJsonShape() throws Exception {
        // 某些供应商返回的向量里混有不带小数点的分量
        Map<?, ?> response = MAPPER.readValue(
                "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[0,1,-2,0.5]}]}",
                Map.class);

        List<?> components = (List<?>) ((Map<?, ?>) ((List<?>) response.get("data")).get(0)).get("embedding");
        // 先固定住失败前提：Jackson 把 0、1、-2 读成 Integer 而不是 Double
        assertInstanceOf(Integer.class, components.get(0));
        assertInstanceOf(Integer.class, components.get(1));
        assertInstanceOf(Integer.class, components.get(2));
        assertInstanceOf(Double.class, components.get(3));

        List<Float> vector = EmbeddingApiClient.parseEmbedding(response);

        assertEquals(List.of(0.0f, 1.0f, -2.0f, 0.5f), vector);
    }

    @Test
    void parseEmbedding_doubleOnlyComponents() throws Exception {
        Map<?, ?> response = MAPPER.readValue(
                "{\"data\":[{\"embedding\":[0.1,0.2,-0.3]}]}", Map.class);

        assertEquals(List.of(0.1f, 0.2f, -0.3f), EmbeddingApiClient.parseEmbedding(response));
    }

    @Test
    void parseEmbedding_anyNumberSubclassIsAccepted() {
        Map<String, Object> response = Map.of("data", List.of(
                Map.of("embedding", Arrays.asList(1L, new BigDecimal("0.25"), 3, 0.75))));

        List<Float> vector = EmbeddingApiClient.parseEmbedding(response);

        assertEquals(List.of(1.0f, 0.25f, 3.0f, 0.75f), vector);
    }

    @Test
    void parseEmbedding_usesFirstItemOnly() {
        Map<String, Object> response = Map.of("data", List.of(
                Map.of("embedding", List.of(1)),
                Map.of("embedding", List.of(2))));

        assertEquals(List.of(1.0f), EmbeddingApiClient.parseEmbedding(response));
    }

    @Test
    void parseEmbedding_nullResponseThrows() {
        assertThrows(IllegalStateException.class, () -> EmbeddingApiClient.parseEmbedding(null));
    }

    @Test
    void parseEmbedding_missingDataThrows() {
        assertThrows(IllegalStateException.class,
                () -> EmbeddingApiClient.parseEmbedding(Map.of("object", "list")));
    }

    @Test
    void parseEmbedding_emptyDataThrows() {
        assertThrows(IllegalStateException.class,
                () -> EmbeddingApiClient.parseEmbedding(Map.of("data", List.of())));
    }

    @Test
    void parseEmbedding_dataNotListThrows() {
        assertThrows(IllegalStateException.class,
                () -> EmbeddingApiClient.parseEmbedding(Map.of("data", "x")));
    }

    @Test
    void parseEmbedding_missingEmbeddingThrows() {
        Map<String, Object> response = Map.of("data", List.of(Map.of("object", "embedding")));

        assertThrows(IllegalStateException.class, () -> EmbeddingApiClient.parseEmbedding(response));
    }

    @Test
    void parseEmbedding_emptyEmbeddingThrows() {
        Map<String, Object> response = Map.of("data", List.of(Map.of("embedding", List.of())));

        assertThrows(IllegalStateException.class, () -> EmbeddingApiClient.parseEmbedding(response));
    }

    @Test
    void parseEmbedding_nonNumericComponentThrows() {
        Map<String, Object> response = Map.of("data", List.of(Map.of("embedding", List.of(0.1, "x"))));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EmbeddingApiClient.parseEmbedding(response));
        assertTrue(ex.getMessage().contains("non-numeric"));
    }
}

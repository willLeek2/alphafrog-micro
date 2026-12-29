package world.willfrog.alphafrogmicro.domestic.fetch;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FetchCorporateActionTaskSupportTest {

    @Test
    @SuppressWarnings("unchecked")
    void consumerWhitelistIncludesDividendLimitAndNamechange() throws Exception {
        Field field = FetchTopicConsumer.class.getDeclaredField("SUPPORTED_TASK_SUBTYPES");
        field.setAccessible(true);
        Map<String, Set<Integer>> supported = (Map<String, Set<Integer>>) field.get(null);
        assertEquals(Set.of(1, 2, 3), supported.get("stock_dividend"));
        assertEquals(Set.of(1, 2), supported.get("stk_limit"));
        assertEquals(Set.of(1, 2), supported.get("stock_namechange"));
    }
}

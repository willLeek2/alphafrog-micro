package world.willfrog.agent.tools.finance;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验 {@link FinanceMethodResolverCatalog} 从 yaml 规格构造稳定顺序目录文本并暴露摘要。
 */
class FinanceMethodResolverCatalogTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final FinanceMethodSpecCatalog specCatalog = new FinanceMethodSpecCatalog(objectMapper);
    private final FinanceMethodResolverCatalog catalog = new FinanceMethodResolverCatalog(specCatalog);

    @Test
    void shouldLoadCatalogAndComputeDigest() {
        assertEquals(18, catalog.getEntries().size());
        assertNotNull(catalog.getCatalogDigest());
        assertTrue(catalog.getCatalogDigest().startsWith("sha256:"));
    }

    @Test
    void compactCatalogTextShouldBeStableAndContainMethods() {
        String text = catalog.getCompactCatalogText();
        assertTrue(text.contains("finance.growth.cagr"));
        assertTrue(text.contains("finance.risk.annualized_volatility"));
        assertTrue(text.contains("finance.risk.sharpe_ratio"));
        assertTrue(text.contains("复合年均增长率"));
        assertTrue(text.contains("alias") || text.contains("别名"));
        assertTrue(text.contains("最大回撤"));
    }

    @Test
    void compactCatalogTextContainsNoTemplateMarkers() {
        assertFalse(catalog.getCompactCatalogText().contains("{{catalog}}"));
    }

    @Test
    void entriesCarrySpecDigestMatchingSpecCatalog() {
        assertEquals(18, catalog.getEntries().size());
        for (FinanceMethodResolverCatalog.ResolverCatalogEntry entry : catalog.getEntries()) {
            assertNotNull(entry.specDigest());
            assertTrue(entry.specDigest().startsWith("sha256:"));
            FinanceMethodSpec spec = specCatalog.findByMethodId(entry.methodId()).orElseThrow();
            assertEquals(spec.getSpecDigest(), entry.specDigest());
        }
    }

    @Test
    void compactCatalogTextContainsSpecDigest() {
        String text = catalog.getCompactCatalogText();
        for (FinanceMethodResolverCatalog.ResolverCatalogEntry entry : catalog.getEntries()) {
            assertTrue(text.contains(entry.specDigest()),
                    "compact text must contain digest for " + entry.methodId());
        }
    }
}
